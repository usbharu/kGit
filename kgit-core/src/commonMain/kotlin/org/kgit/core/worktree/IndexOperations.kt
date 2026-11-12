package org.kgit.core.worktree

import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.repo.Repository

/**
 * Thrown when `rm` refuses to remove one or more paths because doing so would
 * discard staged or unstaged work without `-f`/`--cached`.
 *
 * The message is already formatted like Git's multi-line report and is printed
 * verbatim by the CLI; the command exits with status 1, not the generic 128.
 */
class RemoveRefusedException(message: String) : RuntimeException(message)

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
    private val ignoreRules = IgnoreRules(
        repository.gitDir,
        workTree,
        repository.config,
        repository.externalFileReader,
        repository.homeDirectory
    )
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
        val requested = pathspecs.map { Pathspec.normalize(it) }.distinct()
        if (requested.isEmpty() && !updateOnly && !all) {
            throw IllegalArgumentException("Nothing specified, nothing added.")
        }
        val implicitAll = requested.isEmpty()
        val specs = if (implicitAll) listOf(".") else requested
        val compiledSpecs = specs.map { Pathspec.compile(it) }
        // `all` is a superset of `update`; if both are supplied, new files are
        // included rather than silently ignored.
        val updateOnlyEffective = updateOnly && !all
        var affected = 0

        repository.indexFile.update { index ->
            rejectExplicitIgnoredPaths(specs, compiledSpecs, index, force)
            val trackedPaths = linkedSetOf<String>()
            for (entry in index.entries) trackedPaths.add(entry.path)
            val workFiles = workingTree.walk(specs, includeIgnored = force)
            val builder = DirCacheBuilder(index.version, index.extensions)
            val processed = HashSet<String>()
            val matchedSpecs = HashSet<String>()
            for ((position, spec) in specs.withIndex()) {
                val pathspec = compiledSpecs[position]
                val literal = pathspec.literalPath
                val indexMatch = index.entries.any { matchesPathspec(it.path, spec) }
                // `-u` only updates paths known to the index, so an untracked
                // path must not satisfy its pathspec.
                val matched = implicitAll || indexMatch ||
                    (!updateOnlyEffective && (
                        pathspec.matchesEverything ||
                            (literal.isNotEmpty() && workTree.exists(literal) &&
                                (!pathspec.directoryOnly || workTree.isDirectory(literal))) ||
                            workFiles.any { matchesPathspec(it.path, spec) }
                        ))
                if (matched) matchedSpecs.add(spec)
            }
            val unmatched = specs.firstOrNull { it !in matchedSpecs }
            if (unmatched != null) {
                throw IllegalArgumentException("pathspec '$unmatched' did not match any files")
            }

            // Preserve everything outside the pathspecs untouched.
            for (entry in index.entries) {
                if (!covered(entry.path, compiledSpecs)) builder.add(entry)
            }

            // Tracked paths are processed even when their names are ignored:
            // Git never applies ignore rules to files that are already tracked.
            for (path in trackedPaths) {
                if (!covered(path, compiledSpecs)) continue
                processed.add(path)
                val oldEntries = index.getEntries(path)
                // Git trusts the index for skip-worktree and assume-unchanged
                // paths. Updating them (or turning a missing one into a
                // deletion) would discard the reason the flag was set.
                if (oldEntries.any { it.assumeValid || it.skipWorktree }) {
                    for (entry in oldEntries) builder.add(entry)
                    continue
                }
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
                    if (!covered(file.path, compiledSpecs)) continue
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
     * Safety rules mirror Git 2.56. Let `A` mean the index differs from HEAD and
     * `B` mean the working-tree file differs from the index (a missing file is
     * not a modification):
     *
     * - without `--cached`, refuse when `A` or `B`;
     * - with `--cached`, refuse only when both `A` and `B` hold.
     *
     * Every offending path is reported before anything is modified.
     *
     * @param force ignore the safety checks.
     * @param recursive allow a literal directory pathspec to select its subtree.
     * @param onRemoved invoked once for each path removed from the index, in
     * index order (the CLI uses it for Git's `rm '<path>'` output).
     * @return the number of paths removed from the index.
     */
    fun remove(
        pathspecs: List<String>,
        cached: Boolean = false,
        force: Boolean = false,
        recursive: Boolean = false,
        onRemoved: (String) -> Unit = {}
    ): Int {
        val specs = pathspecs.map { Pathspec.normalize(it) }.distinct()
        if (specs.isEmpty()) {
            throw IllegalArgumentException("No pathspec was given. Which files should I remove?")
        }
        val compiledSpecs = specs.map { Pathspec.compile(it) }

        var removed = 0
        val removedPaths = linkedSetOf<String>()
        repository.indexFile.update { index ->
            val toRemove = linkedSetOf<String>()
            for ((position, spec) in specs.withIndex()) {
                val pathspec = compiledSpecs[position]
                val matches = index.entries.filter { pathspec.matches(it.path) }
                if (matches.isEmpty()) {
                    throw IllegalArgumentException("pathspec '$spec' did not match any files")
                }
                // Compare with the literal path spelling: a non-wildcard
                // pathspec removes a single file directly, while selecting
                // anything below it needs -r. Git also accepts both the raw
                // and unescaped spellings, so `back\slash.txt` names the
                // POSIX file containing a backslash.
                val directNames = setOf(pathspec.pattern, pathspec.literalPath)
                if (!recursive && !pathspec.hasWildcard &&
                    matches.any { it.path !in directNames }
                ) {
                    throw IllegalArgumentException("not removing '$spec' recursively without -r")
                }
                for (entry in matches) toRemove.add(entry.path)
            }

            // Report and remove in index order regardless of the order the
            // pathspecs were supplied, matching git's `rm 'path'` output.
            val ordered = toRemove.sortedWith(PATH_ORDER)
            // Git refuses to remove skip-worktree entries even with -f: they
            // are outside the sparse checkout and the user did not mean to
            // touch them.
            val sparse = ordered.filter { path ->
                index.getEntries(path).any { it.skipWorktree }
            }
            if (sparse.isNotEmpty()) throw RemoveRefusedException(sparseReport(sparse))
            if (!force) {
                checkRemovalSafety(index, ordered, cached)
            }

            val builder = DirCacheBuilder(index.version, index.extensions)
            for (entry in index.entries) {
                if (entry.path !in toRemove) builder.add(entry)
            }
            removed = ordered.size
            removedPaths.addAll(ordered)
            builder.build()
        }

        if (!cached) {
            for (path in removedPaths) {
                deleteWorkTreeFile(path)
            }
        }
        for (path in removedPaths) onRemoved(path)
        return removed
    }

    private fun checkRemovalSafety(
        index: DirCache,
        toRemove: Collection<String>,
        cached: Boolean
    ) {
        val headItems = headTreeItems()
        val staged = ArrayList<String>()
        val local = ArrayList<String>()
        val divergent = ArrayList<String>()

        for (path in toRemove) {
            val entry = index.getEntry(path, 0) ?: continue
            val head = headItems[path]
            val indexDiffersFromHead = head == null ||
                head.mode != entry.mode || head.id != entry.objectId
            val worktreeExists = workTree.exists(path)
            // assume-unchanged explicitly says local edits should be ignored.
            val worktreeDiffersFromIndex = worktreeExists && !entry.assumeValid &&
                !workingTree.isUpToDate(entry)

            when {
                indexDiffersFromHead && worktreeDiffersFromIndex -> divergent.add(path)
                // A staged change is only at risk when a working-tree file
                // would also be deleted. If the file is already gone, `rm`
                // simply records the deletion.
                indexDiffersFromHead && worktreeExists && !cached -> staged.add(path)
                worktreeDiffersFromIndex && !cached -> local.add(path)
            }
        }

        if (staged.isEmpty() && local.isEmpty() && divergent.isEmpty()) return

        val report = StringBuilder()
        appendRemovalGroup(
            report,
            divergent,
            singular = "has staged content different from both the",
            plural = "have staged content different from both the",
            headerSuffix = "\nfile and the HEAD:",
            hint = "(use -f to force removal)"
        )
        appendRemovalGroup(
            report,
            staged,
            singular = "has changes staged in the index:",
            plural = "have changes staged in the index:",
            headerSuffix = "",
            hint = "(use --cached to keep the file, or -f to force removal)"
        )
        appendRemovalGroup(
            report,
            local,
            singular = "has local modifications:",
            plural = "have local modifications:",
            headerSuffix = "",
            hint = "(use --cached to keep the file, or -f to force removal)"
        )
        throw RemoveRefusedException(report.toString().trimEnd('\n'))
    }

    private fun sparseReport(paths: List<String>): String = buildString {
        append("The following paths and/or pathspecs matched paths that exist\n")
        append("outside of your sparse-checkout definition, so will not be\n")
        append("updated in the index:\n")
        for (path in paths) append(path).append('\n')
        append("hint: If you intend to update such entries, try one of the following:\n")
        append("hint: * Use the --sparse option.\n")
        append("hint: * Disable or modify the sparsity rules.\n")
        append("hint: Disable this message with \"git config set advice.updateSparsePath false\"")
    }

    private fun appendRemovalGroup(
        report: StringBuilder,
        paths: List<String>,
        singular: String,
        plural: String,
        headerSuffix: String,
        hint: String
    ) {
        if (paths.isEmpty()) return
        report.append("error: the following ")
        report.append(if (paths.size == 1) "file " else "files ")
        report.append(if (paths.size == 1) singular else plural)
        report.append(headerSuffix)
        report.append('\n')
        for (path in paths) {
            report.append("    ").append(path).append('\n')
        }
        report.append(hint).append('\n')
    }

    private fun headTreeItems(): Map<String, org.kgit.core.objects.TreeItem> {
        val head = repository.headCommitId() ?: return emptyMap()
        val raw = repository.objectDatabase.readRaw(head)
        if (raw.type != ObjectType.COMMIT) return emptyMap()
        val commit = Commit.parse(raw.data)
        return TreeFlattener(repository.objectDatabase)
            .flatten(commit.tree)
            .associateBy { it.path }
    }

    private fun rejectExplicitIgnoredPaths(
        specs: List<String>,
        compiledSpecs: List<Pathspec>,
        index: DirCache,
        force: Boolean
    ) {
        if (force) return
        val ignored = ArrayList<String>()
        for ((position, spec) in specs.withIndex()) {
            val pathspec = compiledSpecs[position]
            // Wildcards select what Git's traversal offers; ignored matches are
            // simply absent, so only literal paths get the explicit warning.
            if (pathspec.hasWildcard || pathspec.matchesEverything) continue
            val literal = pathspec.literalPath
            if (!workTree.exists(literal)) continue
            if (pathspec.directoryOnly && !workTree.isDirectory(literal)) continue
            if (!ignoreRules.isIgnored(literal, workTree.isDirectory(literal))) continue
            if (index.entries.any { matchesPathspec(it.path, spec) }) continue
            ignored.add(literal)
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
            mode = indexMode(file.mode, old),
            // Re-staging content normally clears intent-to-add, but the
            // index-only flags are state the user set and must survive.
            assumeValid = old?.assumeValid ?: false,
            skipWorktree = old?.skipWorktree ?: false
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

    private fun covered(path: String, specs: List<Pathspec>): Boolean =
        Pathspec.matchesAny(path, specs)

    private fun matchesPathspec(path: String, spec: String): Boolean =
        Pathspec.compile(spec).matches(path)

    private companion object {
        val PATH_ORDER = Comparator<String> { left, right ->
            val a = left.encodeToByteArray()
            val b = right.encodeToByteArray()
            val common = minOf(a.size, b.size)
            var index = 0
            while (index < common) {
                val difference = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
                if (difference != 0) return@Comparator difference
                index++
            }
            a.size - b.size
        }
    }
}
