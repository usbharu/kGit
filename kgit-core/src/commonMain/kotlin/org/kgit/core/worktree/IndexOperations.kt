package org.kgit.core.worktree

import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.repo.Repository

/**
 * High-level `add` and `rm` operations that keep the index, object database and
 * working tree consistent.
 *
 * All index changes are published through [Repository.indexFile], so the
 * `index.lock` protocol is respected and concurrent writers are never
 * overwritten.
 */
class IndexOperations(private val repository: Repository) {
    private val workTree = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val ignoreRules = IgnoreRules(repository.gitDir, workTree)
    private val workingTree = WorkingTree(workTree, ignoreRules)
    private val fileModeTrusted: Boolean =
        repository.config.getBoolean("core", null, "filemode") ?: true

    /**
     * Stages files and deletions.
     *
     * @param updateOnly only update paths already in the index (`-u`).
     * @param all include deletions everywhere in the pathspec (`-A`).
     * @param force include ignored paths.
     * @return the number of paths whose index state changed.
     */
    fun add(
        pathspecs: List<String>,
        updateOnly: Boolean = false,
        all: Boolean = false,
        force: Boolean = false
    ): Int {
        val requested = pathspecs.map { FileStorePaths.normalize(it) }.distinct()
        if (requested.isEmpty() && !updateOnly && !all) {
            throw IllegalArgumentException("Nothing specified, nothing added.")
        }
        val specs = if (requested.isEmpty()) listOf("") else requested
        // `all` is a superset of `update`; if both are supplied, new files are
        // included rather than silently ignored.
        val updateOnlyEffective = updateOnly && !all
        var affected = 0

        repository.indexFile.update { index ->
            rejectExplicitIgnoredPaths(specs, index, force)
            val trackedPaths = linkedSetOf<String>()
            for (entry in index.entries) trackedPaths.add(entry.path)
            val workFiles = workingTree.walk(specs, includeIgnored = force)
            val builder = DirCacheBuilder(index.version, index.extensions)
            val processed = HashSet<String>()
            val matchedSpecs = HashSet<String>()
            for (spec in specs) {
                if (spec.isEmpty() ||
                    workTree.exists(spec) ||
                    index.entries.any { matchesPathspec(it.path, spec) }
                ) {
                    matchedSpecs.add(spec)
                }
            }
            val unmatched = specs.firstOrNull { it !in matchedSpecs }
            if (unmatched != null) {
                throw IllegalArgumentException("pathspec '$unmatched' did not match any files")
            }

            // Preserve everything outside the pathspecs untouched.
            for (entry in index.entries) {
                if (!covered(entry.path, specs)) builder.add(entry)
            }

            // Tracked paths are processed even when their names are ignored:
            // Git never applies ignore rules to files that are already tracked.
            for (path in trackedPaths) {
                if (!covered(path, specs)) continue
                processed.add(path)
                val oldEntries = index.getEntries(path)
                val file = trackedWorkTreeFile(path)
                if (file == null) {
                    if (oldEntries.isNotEmpty()) {
                        builder.remove(path)
                        affected++
                    }
                    continue
                }
                val entry = entryFor(file, index.getEntry(path, 0))
                builder.add(entry)
                if (oldEntries.size != 1 || oldEntries[0] != entry) affected++
            }

            if (!updateOnlyEffective) {
                for (file in workFiles) {
                    if (file.path in processed) continue
                    if (!covered(file.path, specs)) continue
                    val entry = entryFor(file, index.getEntry(file.path, 0))
                    builder.add(entry)
                    affected++
                }
            }

            builder.build()
        }
        return affected
    }

    /**
     * Removes paths from the index and, unless [cached], from the working tree.
     *
     * Without [force], a tracked file whose worktree content differs from the
     * index is not removed.
     *
     * @return the number of paths removed from the index.
     */
    fun remove(
        pathspecs: List<String>,
        cached: Boolean = false,
        force: Boolean = false,
        recursive: Boolean = false
    ): Int {
        val specs = pathspecs.map { FileStorePaths.normalize(it) }.distinct()
        if (specs.isEmpty()) {
            throw IllegalArgumentException("No pathspec was given. Which files should I remove?")
        }

        var removed = 0
        val removedPaths = linkedSetOf<String>()
        repository.indexFile.update { index ->
            val toRemove = linkedSetOf<String>()
            for (spec in specs) {
                val matches = index.entries.filter { matchesPathspec(it.path, spec) }
                if (matches.isEmpty()) {
                    throw IllegalArgumentException("pathspec '$spec' did not match any files")
                }
                if (!recursive && matches.any { it.path != spec }) {
                    throw IllegalArgumentException("not removing '$spec' recursively without -r")
                }
                for (entry in matches) toRemove.add(entry.path)
            }

            if (!force && !cached) {
                for (path in toRemove) {
                    val entry = index.getEntry(path, 0) ?: continue
                    if (!workTree.exists(path) || workTree.isDirectory(path)) continue
                    if (!workingTree.contentEquals(entry)) {
                        throw IllegalArgumentException(
                            "'$path' has local changes; use -f to remove it"
                        )
                    }
                }
            }

            val builder = DirCacheBuilder(index.version, index.extensions)
            for (entry in index.entries) {
                if (entry.path !in toRemove) builder.add(entry)
            }
            removed = toRemove.size
            removedPaths.addAll(toRemove)
            builder.build()
        }

        if (!cached) {
            for (path in removedPaths) {
                deleteWorkTreeFile(path)
            }
        }
        return removed
    }

    private fun rejectExplicitIgnoredPaths(
        specs: List<String>,
        index: DirCache,
        force: Boolean
    ) {
        if (force) return
        val ignored = ArrayList<String>()
        for (spec in specs) {
            if (spec.isEmpty() || !workTree.exists(spec)) continue
            if (!ignoreRules.isIgnored(spec, workTree.isDirectory(spec))) continue
            if (index.entries.any { matchesPathspec(it.path, spec) }) continue
            ignored.add(spec)
        }
        if (ignored.isNotEmpty()) {
            throw IllegalArgumentException(
                "The following paths are ignored by one of your .gitignore files:\n" +
                    ignored.joinToString("\n") { "  $it" } +
                    "\nUse -f if you really want to add them."
            )
        }
    }

    private fun trackedWorkTreeFile(path: String): WorkTreeFile? {
        if (workTree.isSymbolicLink(path)) {
            val target = try {
                workTree.readSymbolicLink(path)
            } catch (_: NoSuchFileException) {
                return null
            }
            return WorkTreeFile(
                path = path,
                mode = FileMode.SYMLINK,
                size = target.encodeToByteArray().size.toLong(),
                lastModifiedMillis = workTree.lastModified(path)
            )
        }
        if (!workTree.isFile(path)) return null
        return WorkTreeFile(
            path = path,
            mode = if (workTree.isExecutable(path)) {
                FileMode.EXECUTABLE_FILE
            } else {
                FileMode.REGULAR_FILE
            },
            size = workTree.size(path),
            lastModifiedMillis = workTree.lastModified(path)
        )
    }

    private fun entryFor(file: WorkTreeFile, old: DirCacheEntry?): DirCacheEntry {
        val content = workingTree.readContent(file)
        val objectId = repository.objectDatabase.insert(ObjectType.BLOB, content)
        return DirCacheEntry(
            path = file.path,
            objectId = objectId,
            mode = indexMode(file.mode, old)
        ).withStat(file.lastModifiedMillis, file.size)
    }

    private fun indexMode(workTreeMode: FileMode, old: DirCacheEntry?): FileMode {
        if (workTreeMode.isSymlink) return FileMode.SYMLINK
        if (fileModeTrusted) {
            return if (workTreeMode.isExecutableFile) {
                FileMode.EXECUTABLE_FILE
            } else {
                FileMode.REGULAR_FILE
            }
        }
        return when {
            old?.mode?.isExecutableFile == true -> FileMode.EXECUTABLE_FILE
            else -> FileMode.REGULAR_FILE
        }
    }

    private fun deleteWorkTreeFile(path: String) {
        try {
            if (workTree.isSymbolicLink(path) || workTree.isFile(path)) {
                workTree.delete(path)
            }
        } catch (_: NoSuchFileException) {
            // Already gone.
        }

        var directory = FileStorePaths.parent(path)
        while (directory.isNotEmpty()) {
            val empty = try {
                workTree.isDirectory(directory) && workTree.list(directory).isEmpty()
            } catch (_: NoSuchFileException) {
                false
            }
            if (!empty) return
            try {
                workTree.delete(directory)
            } catch (_: Exception) {
                return
            }
            directory = FileStorePaths.parent(directory)
        }
    }

    private fun covered(path: String, specs: List<String>): Boolean =
        specs.any { matchesPathspec(path, it) }

    private fun matchesPathspec(path: String, spec: String): Boolean =
        spec.isEmpty() || path == spec || path.startsWith("$spec/")
}
