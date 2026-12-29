package org.kgit.core.worktree

import org.kgit.core.fs.FileStore
import org.kgit.core.repo.Repository
import org.kgit.core.util.WildMatch

/** One path selected by [CleanService]. Directories have no trailing slash. */
data class CleanCandidate(
    val path: String,
    val directory: Boolean,
    val ignored: Boolean
)

/** Options for a single `clean` invocation. Pathspecs are repository-relative. */
data class CleanOptions(
    val dryRun: Boolean = false,
    val forceCount: Int = 0,
    val directories: Boolean = false,
    val includeIgnored: Boolean = false,
    val ignoredOnly: Boolean = false,
    val quiet: Boolean = false,
    val excludes: List<String> = emptyList(),
    val pathspecs: List<String> = listOf("."),
    /** True when no explicit pathspec was given (Git's implicit "."). */
    val defaultPathspec: Boolean = true,
    /** Directory that must never be removed as a whole (the invocation cwd). */
    val protectedDirectory: String? = null
)

data class CleanResult(
    val candidates: List<CleanCandidate>,
    val removed: List<String>,
    val warnings: List<String>,
    val refusedCurrentDirectory: Boolean
)

/**
 * Implements Git's `clean` traversal for the common `-d` / `-x` / `-X` / `-e`
 * combinations.
 *
 * A directory with no tracked entries is removed as a whole only when all of
 * its contents are eligible: ignored descendants make it ineligible unless
 * `-x` is active, in which case the ignored entries are removed too. Pathspecs
 * that select a file below such a directory descend into it instead.
 */
class CleanService(private val repository: Repository) {
    private val workTree: FileStore = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val ignoreRules = IgnoreRules(
        repository.gitDir,
        workTree,
        repository.config,
        repository.externalFileReader,
        repository.homeDirectory,
        repository.xdgConfigHome,
        ignoreCase = repository.ignoreCase
    )

    private data class Scan(
        val candidates: List<CleanCandidate>,
        val hasIgnored: Boolean,
        val hasExcluded: Boolean
    )

    fun execute(options: CleanOptions): CleanResult {
        val specs = options.pathspecs.map { Pathspec.compile(Pathspec.normalize(it)) }
        val tracked = repository.indexFile.read().entries.mapTo(HashSet()) { it.path }
        val candidates = ArrayList<CleanCandidate>()
        var refused = false

        fun selected(path: String): Boolean = specs.any { it.matches(path) }

        // A directory-only pathspec (`dir/`) selects the directory's contents
        // but not the directory path itself, so directory aggregation and the
        // protected-cwd check have to accept the literal directory too.
        fun selectedDirectory(path: String): Boolean = specs.any {
            it.matches(path) || (it.directoryOnly && it.rawPattern == path)
        }

        fun explicitlySelected(path: String): Boolean = specs.any {
            !it.matchesEverything &&
                (it.matches(path) || (it.directoryOnly && it.rawPattern == path))
        }

        fun excludedByExtra(path: String, isDirectory: Boolean): Boolean {
            var excluded = false
            for (raw in options.excludes) {
                var pattern = raw
                val negated = pattern.startsWith("!")
                if (negated) pattern = pattern.drop(1)
                pattern = pattern.removePrefix("/")
                if (pattern.endsWith("/")) pattern = pattern.dropLast(1)
                if (pattern.isEmpty()) continue
                val matched = if ('/' in pattern) {
                    WildMatch.matches(pattern, path, pathname = true) ||
                        path == pattern ||
                        path.startsWith("$pattern/") ||
                        (isDirectory && "$path/".startsWith("$pattern/"))
                } else {
                    path.split('/').any { WildMatch.matches(pattern, it) }
                }
                if (matched) excluded = !negated
            }
            return excluded
        }

        fun ignoredByRules(path: String, isDirectory: Boolean): Boolean =
            ignoreRules.isIgnored(path, isDirectory)

        fun scanDirectory(directory: String): Scan {
            val entries = try {
                workTree.list(directory)
            } catch (_: Exception) {
                return Scan(emptyList(), false, false)
            }
            val result = ArrayList<CleanCandidate>()
            var hasIgnored = false
            var hasExcluded = false
            for (info in entries.sortedBy { it.name }) {
                if (directory.isEmpty() && info.name == ".git") continue
                val path = if (directory.isEmpty()) info.name else "$directory/${info.name}"
                if (path in tracked) continue
                if (info.isSymbolicLink || info.isRegularFile) {
                    if (excludedByExtra(path, isDirectory = false)) {
                        hasIgnored = true
                        hasExcluded = true
                        continue
                    }
                    val ignoredEntry = ignoredByRules(path, isDirectory = false)
                    if (ignoredEntry) {
                        hasIgnored = true
                        if ((options.includeIgnored || options.ignoredOnly) &&
                            selected(path)
                        ) {
                            result.add(CleanCandidate(path, directory = false, ignored = true))
                        }
                    } else if (!options.ignoredOnly && selected(path)) {
                        result.add(CleanCandidate(path, directory = false, ignored = false))
                    }
                    continue
                }
                if (!info.isDirectory) continue

                if (path == options.protectedDirectory) {
                    // The invocation directory itself can never be removed.
                    // Descend only when a directory-oriented pathspec (or -d)
                    // actually asks Git to consider it; a bare `clean -n`
                    // from inside an untracked directory stays silent.
                    if (!selectedDirectory(path) ||
                        !(options.directories ||
                            (explicitlySelected(path) && !options.defaultPathspec))
                    ) {
                        continue
                    }
                    refused = true
                    val sub = scanDirectory(path)
                    hasIgnored = hasIgnored || sub.hasIgnored
                    hasExcluded = hasExcluded || sub.hasExcluded
                    result.addAll(
                        if (options.ignoredOnly) {
                            sub.candidates.filter { it.ignored }
                        } else {
                            sub.candidates
                        }
                    )
                    continue
                }

                val nestedRepository = workTree.exists("$path/.git")
                val trackedInside = tracked.any { it.startsWith("$path/") }
                if (trackedInside && !nestedRepository) {
                    val sub = scanDirectory(path)
                    hasIgnored = hasIgnored || sub.hasIgnored
                    hasExcluded = hasExcluded || sub.hasExcluded
                    result.addAll(sub.candidates)
                    continue
                }

                if (excludedByExtra(path, isDirectory = true)) {
                    hasIgnored = true
                    hasExcluded = true
                    continue
                }
                val ignoredDirectory = ignoredByRules(path, isDirectory = true)
                if (ignoredDirectory) hasIgnored = true
                val directorySelected = selectedDirectory(path)
                val explicitDirectory = explicitlySelected(path) &&
                    !(options.defaultPathspec && !options.directories)
                val canAggregateDirectory = directorySelected &&
                    (options.directories || explicitDirectory)

                if (nestedRepository) {
                    if (options.forceCount >= 2 && canAggregateDirectory &&
                        !(options.ignoredOnly && !ignoredDirectory)
                    ) {
                        result.add(CleanCandidate(path, directory = true, ignoredDirectory))
                    }
                    continue
                }

                if (ignoredDirectory) {
                    if ((options.includeIgnored || options.ignoredOnly) &&
                        canAggregateDirectory
                    ) {
                        result.add(CleanCandidate(path, directory = true, ignored = true))
                    }
                    continue
                }

                val sub = scanDirectory(path)
                hasIgnored = hasIgnored || sub.hasIgnored
                hasExcluded = hasExcluded || sub.hasExcluded
                if (options.ignoredOnly) {
                    result.addAll(sub.candidates.filter { it.ignored })
                    continue
                }
                val aggregate = canAggregateDirectory && !sub.hasExcluded &&
                    (options.includeIgnored || !sub.hasIgnored)
                if (aggregate) {
                    result.add(CleanCandidate(path, directory = true, ignored = false))
                } else {
                    val explicitDescendant = sub.candidates.any { candidate ->
                        specs.any { !it.matchesEverything && it.matches(candidate.path) }
                    }
                    if (options.directories || !options.defaultPathspec) {
                        result.addAll(sub.candidates)
                    } else if (explicitDescendant) {
                        result.addAll(
                            sub.candidates.filter { candidate ->
                                specs.any {
                                    !it.matchesEverything && it.matches(candidate.path)
                                }
                            }
                        )
                    }
                }
            }
            return Scan(
                result.sortedWith(
                    compareBy<CleanCandidate> { it.path }.thenBy { it.directory }
                ),
                hasIgnored,
                hasExcluded
            )
        }

        candidates.addAll(scanDirectory("").candidates)

        val removed = ArrayList<String>()
        val warnings = ArrayList<String>()
        if (!options.dryRun) {
            for (candidate in candidates) {
                try {
                    if (candidate.directory) {
                        workTree.deleteRecursively(candidate.path)
                    } else {
                        workTree.delete(candidate.path)
                    }
                    removed.add(candidate.path)
                } catch (failure: Throwable) {
                    warnings.add(
                        "warning: failed to remove ${candidate.path}: " +
                            (failure.message ?: failure::class.simpleName ?: "error")
                    )
                }
            }
        }
        return CleanResult(
            candidates = candidates,
            removed = removed,
            warnings = warnings,
            refusedCurrentDirectory = refused
        )
    }
}
