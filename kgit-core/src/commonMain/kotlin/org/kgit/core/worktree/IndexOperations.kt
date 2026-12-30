package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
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
/**
 * Result of staging paths.
 *
 * [sparseSkipped] lists `skip-worktree` entries that an explicit pathspec
 * selected but that were left untouched because sparse updates were not
 * allowed. [warnings] contains the same user-facing sparse advice Git prints;
 * callers that need exit-code compatibility should treat a non-empty
 * [sparseSkipped] as a refusal (`--sparse` overrides it).
 */
data class AddResult(
    val changed: Int,
    val sparseSkipped: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
) {
    val refused: Boolean get() = sparseSkipped.isNotEmpty()
}

class IndexOperations(private val repository: Repository) {
    private val workTree = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val ignoreCase: Boolean = repository.ignoreCase
    private val ignoreRules = IgnoreRules(
        repository.gitDir,
        workTree,
        repository.config,
        repository.externalFileReader,
        repository.homeDirectory,
        repository.xdgConfigHome,
        ignoreCase = repository.ignoreCase
    )
    private val attributes = GitAttributes(
        workTree,
        repository.config,
        repository.isWindows,
        gitDir = repository.gitDir
    )
    private val fileModeTrusted: Boolean =
        repository.config.getBoolean("core", null, "filemode") ?: true
    private val workingTree = WorkingTree(
        workTree,
        ignoreRules,
        ignoreCase = repository.ignoreCase,
        attributes = attributes,
        fileModeTrusted = fileModeTrusted
    )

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
        force: Boolean = false,
        sparse: Boolean = false
    ): Int = addWithResult(
        pathspecs = pathspecs,
        updateOnly = updateOnly,
        all = all,
        force = force,
        sparse = sparse
    ).changed

    /**
     * Stages paths and returns sparse-checkout refusal information along with
     * the number of changed entries.
     *
     * Without [sparse], an explicit literal pathspec that selects a
     * `skip-worktree` entry leaves that entry untouched and reports it in
     * [AddResult.sparseSkipped], matching Git's sparse warning. Wildcard and
     * whole-tree pathspecs silently skip flagged entries. With [sparse], the
     * selected entry is restaged while its flag is preserved.
     */
    fun addWithResult(
        pathspecs: List<String>,
        updateOnly: Boolean = false,
        all: Boolean = false,
        force: Boolean = false,
        sparse: Boolean = false
    ): AddResult {
        // The caller may have changed the worktree since the previous call on
        // this instance; drop any case-insensitive path resolution cache.
        workingTree.invalidatePathIndex()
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
        // Explicit pathspecs that only touch ignored paths are reported by the
        // CLI, but Git still lets them satisfy the "pathspec matched" check so
        // tracked files under the same pathspec are staged.
        val ignoredSpecs = if (force || updateOnlyEffective) {
            emptySet()
        } else {
            specs.filter { ignoredExplicitPaths(listOf(it)).isNotEmpty() }.toSet()
        }
        var affected = 0
        val sparseSkipped = LinkedHashSet<String>()

        repository.indexFile.update { index ->
            if (ignoreCase) {
                val collisions = index.entries
                    .filter { it.stage == 0 }
                    .groupBy { foldPath(it.path) }
                    .filterValues { it.size > 1 }
                if (collisions.isNotEmpty()) {
                    val touched = collisions.values.flatten().any { entry ->
                        covered(entry.path, compiledSpecs)
                    }
                    if (touched) {
                        val paths = collisions.values.flatten().map { it.path }.distinct()
                        throw IllegalStateException(
                            "file name collision in index: ${paths.joinToString(", ")}"
                        )
                    }
                }
            }
            val trackedPaths = linkedSetOf<String>()
            for (entry in index.entries) trackedPaths.add(entry.path)
            val indexGitlinks = index.entries
                .filter { it.mode.isGitlink }
                .mapTo(LinkedHashSet()) { it.path }
            val walked = workingTree.walk(specs, includeIgnored = force)
            // An untracked directory that contains `.git` is an embedded
            // repository: Git records it as a gitlink instead of adding its
            // contents as ordinary blobs. Once a directory is tracked, Git
            // keeps traversing it like any other directory.
            val embeddedRepositories = detectEmbeddedRepositories(
                walked,
                compiledSpecs,
                index,
                indexGitlinks,
                force
            )
            val gitlinkPrefixes: Set<String> = indexGitlinks + embeddedRepositories.keys
            // Never descend into a gitlink. Its contents belong to another
            // repository and must not become blob entries in this index.
            val workFiles = if (gitlinkPrefixes.isEmpty()) {
                walked
            } else {
                walked.filterNot { file ->
                    gitlinkPrefixes.any { foldPath(file.path).startsWith("${foldPath(it)}/") }
                }
            }
            val builder = DirCacheBuilder(index.version, index.extensions)
            val processed = HashSet<String>()
            val matchedSpecs = HashSet<String>()
            for ((position, spec) in specs.withIndex()) {
                val pathspec = compiledSpecs[position]
                val literal = pathspec.literalPath
                // A literal path selects an index entry whose spelling differs
                // only by case when core.ignorecase is set. Wildcards still use
                // Git's case-sensitive pathspec matching.
                // Index matching stays case-sensitive, like Git's pathspec
                // matching. core.ignorecase only makes the filesystem lookup of
                // new worktree files case-insensitive.
                val indexMatch = index.entries.any { matchesPathspec(it.path, spec) }
                // Git accepts `add` of an untracked FIFO/socket as a no-op,
                // even though the worktree walk skips those entries. A regular
                // file or directory must be selected by the pathspec itself;
                // merely existing under an unescaped spelling is not enough
                // (for example `d\*/` must not match the directory `d*`).
                // `git add <existing-directory>` is a successful no-op when the
                // directory contains no addable files. The literal directory
                // itself satisfies the pathspec even though the worktree walk
                // produces no file record for it.
                val existingDirectory = !updateOnlyEffective &&
                    listOf(pathspec.rawPattern).distinct().any { candidate ->
                        candidate.isNotEmpty() && workTree.isDirectory(candidate)
                    }
                val exactSpecial = if (!updateOnlyEffective && !pathspec.directoryOnly) {
                    listOf(pathspec.rawPattern, literal).distinct().any { candidate ->
                        candidate.isNotEmpty() &&
                            workTree.exists(candidate) &&
                            !workTree.isDirectory(candidate) &&
                            !workTree.isRegularFile(candidate) &&
                            !workTree.isSymbolicLink(candidate)
                    }
                } else {
                    false
                }
                // `-u` only updates paths known to the index, so an untracked
                // path must not satisfy its pathspec.
                val ignoreCaseLiteralMatch = ignoreCase &&
                    !pathspec.hasWildcard &&
                    pathspec.rawPattern == literal &&
                    listOf(pathspec.rawPattern, literal).distinct().any { candidate ->
                        val folded = foldPath(candidate)
                        if (folded.isEmpty()) {
                            false
                        } else {
                            fun selects(path: String): Boolean {
                                val foldedPath = foldPath(path)
                                return if (pathspec.directoryOnly) {
                                    foldedPath.startsWith("$folded/")
                                } else {
                                    foldedPath == folded || foldedPath.startsWith("$folded/")
                                }
                            }
                            workFiles.any { selects(it.path) } ||
                                index.entries.any { selects(it.path) }
                        }
                    }
                val matched = implicitAll || indexMatch ||
                    (!updateOnlyEffective && (
                        pathspec.matchesEverything ||
                            workFiles.any { matchesPathspec(it.path, spec) } ||
                            ignoreCaseLiteralMatch ||
                            exactSpecial ||
                            existingDirectory ||
                            spec in ignoredSpecs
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
            val processedFolded = HashSet<String>()
            for (path in trackedPaths) {
                if (!covered(path, compiledSpecs)) continue
                // Entries below a directory now represented by a gitlink are
                // replaced (or removed by `-u`) when the gitlink is handled.
                if (gitlinkPrefixes.any { path != it && foldPath(path).startsWith("${foldPath(it)}/") }) continue
                processed.add(path)
                processedFolded.add(foldPath(path))
                val oldEntries = index.getEntries(path)
                val hasSkipWorktree = oldEntries.any { it.skipWorktree }
                if (hasSkipWorktree && !sparse &&
                    isExplicitSparseSelection(path, implicitAll, compiledSpecs)
                ) {
                    sparseSkipped.add(path)
                }
                // Git trusts the index for skip-worktree and assume-unchanged
                // paths. Updating them (or turning a missing one into a
                // deletion) would discard the reason the flag was set, unless
                // `--sparse` explicitly asks to restage a skip-worktree path.
                if (oldEntries.any { it.assumeValid || (it.skipWorktree && !sparse) }) {
                    for (entry in oldEntries) builder.add(entry)
                    continue
                }
                // A gitlink stays a gitlink while its working-tree directory
                // exists. Git never stages the checked-out submodule contents
                // as blobs in the superproject.
                if (oldEntries.any { it.mode.isGitlink } && workTree.isDirectory(path)) {
                    for (entry in oldEntries) builder.add(entry)
                    continue
                }
                val file = trackedWorkTreeFile(path)
                if (file == null) {
                    val existing = workingTree.resolvePath(path)
                    if (existing != null && !workTree.isSymbolicLink(existing) &&
                        !workTree.isDirectory(existing) && oldEntries.isNotEmpty()
                    ) {
                        // Git refuses to add a FIFO, socket or device node; a
                        // missing path, by contrast, becomes a staged removal.
                        throw IllegalStateException(
                            "error: $path: can only add regular files, " +
                                "symbolic links or git-directories\nfatal: updating files failed"
                        )
                    }
                    if (oldEntries.isNotEmpty()) {
                        builder.remove(path)
                        affected++
                    }
                    continue
                }
                val entry = entryFor(file, index.getEntry(path, 0), path)
                builder.add(entry)
                if (oldEntries.size != 1 || oldEntries[0] != entry) affected++
            }

            if (!updateOnlyEffective) {
                for (file in workFiles) {
                    if (file.path in processed) continue
                    val folded = foldPath(file.path)
                    if (folded in processedFolded) continue
                    if (!coveredUntracked(file.path, compiledSpecs)) continue
                    // core.ignorecase: the worktree may spell an existing index
                    // entry differently (`file.txt` vs `File.txt`). Update that
                    // entry in place and keep its spelling instead of adding a
                    // second, duplicate path.
                    val existing = if (ignoreCase) indexEntryByFold(index, file.path) else null
                    if (existing != null) {
                        // Git only restages the tracked spelling when the
                        // pathspec matches that spelling. `add file.txt` is a
                        // no-op when the index entry is `File.txt`; `add .` or
                        // `add File.txt` updates it.
                        if (!compiledSpecs.any {
                                it.matchesEverything || it.matches(existing.path)
                            }
                        ) {
                            processed.add(file.path)
                            processedFolded.add(folded)
                            continue
                        }
                        if (existing.skipWorktree && !sparse &&
                            isExplicitSparseSelection(existing.path, implicitAll, compiledSpecs)
                        ) {
                            sparseSkipped.add(existing.path)
                        }
                        if (existing.assumeValid || (existing.skipWorktree && !sparse)) {
                            builder.add(existing)
                            processed.add(existing.path)
                            processedFolded.add(folded)
                            continue
                        }
                        val entry = entryFor(file, existing, existing.path)
                        builder.add(entry)
                        if (existing != entry) affected++
                        processed.add(existing.path)
                        processedFolded.add(folded)
                        continue
                    }
                    val displayPath = preserveIndexDirectorySpelling(
                        indexSpelling(file.path, compiledSpecs),
                        index
                    )
                    val entry = entryFor(file, index.getEntry(displayPath, 0), displayPath)
                    builder.add(entry)
                    affected++
                }
                for ((path, head) in embeddedRepositories) {
                    if (path in processed) continue
                    if (!embeddedRepositorySelected(path, walked, compiledSpecs)) continue
                    if (head == null) {
                        throw IllegalArgumentException(
                            "'$path/' does not have a commit checked out: " +
                                "unable to index the embedded repository"
                        )
                    }
                    builder.add(
                        DirCacheEntry(
                            path = path,
                            objectId = head,
                            mode = FileMode.GITLINK
                        )
                    )
                    processed.add(path)
                    affected++
                }
            }

            builder.build()
        }
        val warnings = if (sparseSkipped.isEmpty()) {
            emptyList()
        } else {
            listOf(sparseReport(sparseSkipped.toList()))
        }
        return AddResult(
            changed = affected,
            sparseSkipped = sparseSkipped.toList(),
            warnings = warnings
        )
    }

    /**
     * True when explicit (non-wildcard, non-whole-tree) pathspec matching
     * selects [path]. Git reports the sparse advice only in this shape:
     * `add .`, `add -u`, and `add '*.txt'` silently leave flagged entries
     * alone.
     */
    private fun isExplicitSparseSelection(
        path: String,
        implicitAll: Boolean,
        specs: List<Pathspec>
    ): Boolean {
        if (implicitAll) return false
        return specs.any { spec ->
            !spec.matchesEverything && !spec.hasWildcard &&
                Pathspec.matchesAny(path, listOf(spec))
        }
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
        workingTree.invalidatePathIndex()
        val specs = pathspecs.map { Pathspec.normalize(it) }.distinct()
        if (specs.isEmpty()) {
            throw IllegalArgumentException("No pathspec was given. Which files should I remove?")
        }
        val compiledSpecs = specs.map { Pathspec.compile(it) }

        var removed = 0
        val removedPaths = linkedSetOf<String>()
        repository.indexFile.updateTransaction { index, publish ->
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

            val gitlinks = ordered
                .filterTo(HashSet()) { index.getEntry(it, 0)?.mode?.isGitlink == true }
            val builder = DirCacheBuilder(index.version, index.extensions)
            for (entry in index.entries) {
                if (entry.path !in toRemove) builder.add(entry)
            }
            val newIndex = builder.build()

            // Removing files is part of the same transaction as the index
            // update: publish only after every path was deleted. If a deletion
            // fails, restore what was already removed and leave the index
            // untouched, matching Git.
            val snapshots = if (cached) emptyMap() else {
                WorktreeTransactions.capture(workTree, ordered, repository.isWindows)
            }
            val deleted = ArrayList<String>()
            try {
                if (!cached) {
                    for (path in ordered) {
                        if (!workTree.exists(path)) {
                            WorktreeFiles.deleteEmptyParents(workTree, path)
                            continue
                        }
                        if (path in gitlinks) {
                            // Remember recursive removals before starting so a
                            // partially deleted directory can be rolled back.
                            deleted.add(path)
                            deleteWorkTreePath(path, recursive = true)
                        } else {
                            deleteWorkTreePath(path, recursive = false)
                            deleted.add(path)
                        }
                    }
                }
                publish(newIndex)
            } catch (failure: Throwable) {
                // Restore only paths this attempt actually removed. Touching
                // untouched files would fail (for example in a write-protected
                // directory) and hide the original error.
                val restoreSnapshots = snapshots.filterKeys { snapshotPath ->
                    deleted.any {
                        it == snapshotPath ||
                            it.startsWith("$snapshotPath/") ||
                            snapshotPath.startsWith("$it/")
                    }
                }
                val rollbackErrors = WorktreeTransactions.rollback(
                    workTree,
                    restoreSnapshots,
                    deleted
                )
                val message = buildString {
                    append("unable to remove paths")
                    failure.message?.let { append(": ").append(it) }
                    if (rollbackErrors.isNotEmpty()) {
                        append("; rollback also failed: ")
                        append(rollbackErrors.joinToString("; "))
                    }
                }
                throw IllegalStateException(message, failure)
            }
            removed = ordered.size
            removedPaths.addAll(ordered)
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
                !worktreeMatches(entry)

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

    /**
     * Returns the explicit pathspecs that select ignored paths, using Git's
     * `add` warning rules. The CLI prints these after the index update: Git
     * still stages tracked files selected by the same pathspec and exits 1.
     */
    fun ignoredExplicitPaths(pathspecs: List<String>, force: Boolean = false): List<String> {
        if (force) return emptyList()
        val specs = pathspecs.map { Pathspec.normalize(it) }.distinct()
        val compiledSpecs = specs.map { Pathspec.compile(it) }
        val ignored = ArrayList<String>()
        for ((position, spec) in specs.withIndex()) {
            val pathspec = compiledSpecs[position]
            if (pathspec.matchesEverything) continue
            val body = pathspec.rawPattern
            var wildcardAt = -1
            var cursor = 0
            while (cursor < body.length) {
                if (body[cursor] == '\\') {
                    cursor += 2
                    continue
                }
                if (body[cursor] == '*' || body[cursor] == '?' || body[cursor] == '[') {
                    wildcardAt = cursor
                    break
                }
                cursor++
            }
            if (wildcardAt < 0 && !workTree.exists(body)) continue
            val literalPrefix = if (wildcardAt >= 0) body.substring(0, wildcardAt) else body
            val components = literalPrefix.split('/').filter { it.isNotEmpty() }
            if (components.isEmpty()) continue
            var current = ""
            var ignoredPath: String? = null
            for ((componentIndex, component) in components.withIndex()) {
                current = if (current.isEmpty()) component else "$current/$component"
                if (!workTree.exists(current)) break
                val last = componentIndex == components.lastIndex && wildcardAt < 0
                val directory = if (last) workTree.isDirectory(current) else true
                if (ignoreRules.isIgnored(current, directory)) {
                    ignoredPath = current
                    break
                }
            }
            if (ignoredPath != null) ignored.add(ignoredPath)
        }
        return ignored.distinct()
    }

    private fun trackedWorkTreeFile(path: String): WorkTreeFile? {
        // Resolve the on-disk spelling; on a case-insensitive filesystem the
        // index path is usually valid as-is, while MemoryFileStore needs the
        // actual `file.txt` spelling to read the entry.
        val actual = workingTree.resolvePath(path) ?: return null
        if (workTree.isSymbolicLink(actual)) {
            val target = try {
                workTree.readSymbolicLink(actual)
            } catch (_: NoSuchFileException) {
                return null
            }
            return WorkTreeFile(
                path = actual,
                mode = FileMode.SYMLINK,
                size = target.encodeToByteArray().size.toLong(),
                lastModifiedMillis = workTree.lastModified(actual)
            )
        }
        if (!workTree.isFile(actual)) return null
        return WorkTreeFile(
            path = actual,
            mode = if (workTree.isExecutable(actual)) {
                FileMode.EXECUTABLE_FILE
            } else {
                FileMode.REGULAR_FILE
            },
            size = workTree.size(actual),
            lastModifiedMillis = workTree.lastModified(actual)
        )
    }

    /**
     * Git records an explicitly named path using the pathspec's spelling. On a
     * case-insensitive filesystem `add dir/` therefore indexes `dir/file`
     * even when the directory is on disk as `Dir`. A plain `.` or a wildcard
     * keeps the on-disk spelling.
     */
    private fun indexSpelling(path: String, specs: List<Pathspec>): String {
        if (!ignoreCase) return path
        for (spec in specs) {
            if (spec.matchesEverything || spec.hasWildcard) continue
            if (spec.rawPattern != spec.literalPath) continue
            val literal = spec.literalPath
            if (literal.isEmpty()) continue
            val foldedPath = foldPath(path)
            val foldedLiteral = foldPath(literal)
            val literalComponents = literal.split('/').filter { it.isNotEmpty() }
            val pathComponents = path.split('/')
            if (spec.directoryOnly || foldedPath.startsWith("$foldedLiteral/")) {
                if (!foldedPath.startsWith("$foldedLiteral/")) continue
                val rest = pathComponents.drop(literalComponents.size)
                return (literalComponents + rest).joinToString("/")
            }
            if (foldedPath == foldedLiteral) return literal
        }
        return path
    }

    /**
     * Reuses the spelling of an existing index directory for a new entry.
     * With `core.ignorecase`, Git keeps `Dir/new` when `Dir/old` is already
     * tracked, even if the command line said `dir/new`.
     */
    private fun preserveIndexDirectorySpelling(path: String, index: DirCache): String {
        if (!ignoreCase) return path
        val spellings = HashMap<String, String>()
        for (entry in index.entries) {
            var prefix = ""
            val components = entry.path.split('/')
            for (component in components.dropLast(1)) {
                prefix = if (prefix.isEmpty()) component else "$prefix/$component"
                val key = foldPath(prefix)
                if (!spellings.containsKey(key)) spellings[key] = prefix
            }
        }
        if (spellings.isEmpty()) return path
        val components = path.split('/')
        val result = ArrayList<String>(components.size)
        var prefix = ""
        for ((indexPosition, component) in components.withIndex()) {
            val candidate = if (prefix.isEmpty()) component else "$prefix/$component"
            if (indexPosition < components.lastIndex) {
                val existing = spellings[foldPath(candidate)]
                result.add(
                    if (existing != null) existing.substringAfterLast('/') else component
                )
                prefix = if (prefix.isEmpty()) component else "$prefix/$component"
            } else {
                result.add(component)
            }
        }
        return result.joinToString("/")
    }

    private fun entryFor(
        file: WorkTreeFile,
        old: DirCacheEntry?,
        path: String = file.path
    ): DirCacheEntry {
        val raw = workingTree.readContent(file)
        // Only regular files go through the clean filter; symlink targets are
        // stored verbatim as blob content.
        val content = if (file.mode.isSymlink) raw else attributes.clean(path, raw)
        val objectId = repository.objectDatabase.insert(ObjectType.BLOB, content)
        return DirCacheEntry(
            path = path,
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

    /**
     * Compares the working-tree entry with an index entry by content and mode.
     *
     * With `core.filemode=false` the executable bit is not meaningful, so an
     * otherwise identical file must not look modified just because it was
     * chmod'ed.
     */
    private fun worktreeMatches(entry: DirCacheEntry): Boolean {
        val path = workingTree.resolvePath(entry.path) ?: return false
        if (entry.mode.isGitlink) return workTree.isDirectory(path)
        if (workTree.isDirectory(path)) return false
        val symbolicLink = workTree.isSymbolicLink(path)
        if (entry.mode.isSymlink != symbolicLink) return false
        if (!symbolicLink && fileModeTrusted &&
            entry.mode.isExecutableFile != workTree.isExecutable(path)
        ) {
            return false
        }
        if (symbolicLink) return workingTree.contentEquals(entry)
        return cleanedContentMatches(entry)
    }

    /**
     * Hashes the working-tree file after the clean filter so a CRLF checkout is
     * considered identical to its LF index entry.
     */
    private fun cleanedContentMatches(entry: DirCacheEntry): Boolean {
        val path = workingTree.resolvePath(entry.path) ?: return false
        val content = try {
            workTree.read(path)
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: Exception) {
            return false
        }
        val cleaned = attributes.clean(entry.path, content)
        return GitObjectCodec.hashObject(ObjectType.BLOB, cleaned) == entry.objectId
    }

    /**
     * Deletes one path from the working tree as part of `rm`.
     *
     * A gitlink is removed recursively: `git rm sub` deletes the submodule's
     * working-tree directory, not just the index entry. A non-gitlink path that
     * has become a non-empty directory is refused so no untracked file is
     * deleted silently; the caller then leaves the index unchanged.
     */
    private fun deleteWorkTreePath(path: String, recursive: Boolean) {
        if (workTree.isDirectory(path)) {
            if (recursive) {
                workTree.deleteRecursively(path)
            } else if (workTree.list(path).isEmpty()) {
                workTree.delete(path)
            } else {
                throw IllegalStateException(
                    "unable to remove '$path': directory is not empty"
                )
            }
        } else {
            workTree.delete(path)
        }
        WorktreeFiles.deleteEmptyParents(workTree, path)
    }

    /**
     * Finds untracked embedded repositories below the pathspecs and resolves
     * their checked-out commit.
     *
     * A directory is an embedded repository when it contains `.git` and no part
     * of it is tracked yet; Git records such a directory as a gitlink and warns
     * that it did not add its contents. A tracked directory keeps normal
     * traversal semantics even if it happens to contain `.git`.
     *
     * The returned value is `null` when the nested repository's HEAD cannot be
     * resolved (for example, an unborn branch or an unreadable gitfile). The
     * caller refuses to index it rather than adding its files as blobs.
     */
    private fun detectEmbeddedRepositories(
        workFiles: List<WorkTreeFile>,
        compiledSpecs: List<Pathspec>,
        index: DirCache,
        indexGitlinks: Set<String>,
        force: Boolean
    ): Map<String, ObjectId?> {
        val candidates = LinkedHashSet<String>()

        fun trackedUnder(path: String): Boolean {
            val folded = foldPath(path)
            return index.entries.any {
                val tracked = foldPath(it.path)
                tracked == folded || tracked.startsWith("$folded/")
            }
        }

        fun insideIndexGitlink(path: String): Boolean {
            val folded = foldPath(path)
            return indexGitlinks.any {
                val gitlink = foldPath(it)
                folded == gitlink || folded.startsWith("$gitlink/")
            }
        }

        fun consider(path: String): Boolean {
            if (path.isEmpty() || insideIndexGitlink(path)) return false
            if (!workTree.exists("$path/.git")) return false
            if (trackedUnder(path)) return false
            candidates.add(path)
            return true
        }

        // Directories already known from the file walk: the nearest ancestor
        // with a `.git` entry is the repository root.
        for (file in workFiles) {
            var directory = FileStorePaths.parent(file.path)
            while (directory.isNotEmpty() && !insideIndexGitlink(directory)) {
                if (consider(directory)) break
                directory = FileStorePaths.parent(directory)
            }
        }

        // A nested repository may be empty, so directory traversal is also
        // needed to find repositories that contain no files besides `.git`.
        val roots = LinkedHashSet<String>()
        for (spec in compiledSpecs) {
            when {
                spec.matchesEverything || spec.hasWildcard -> roots.add("")
                else -> {
                    val literal = spec.literalPath
                    val directory = if (ignoreCase && literal.isNotEmpty()) {
                        workingTree.resolvePath(literal)
                    } else {
                        literal
                    }
                    if (directory != null && directory.isNotEmpty() &&
                        !insideIndexGitlink(directory) && workTree.isDirectory(directory)
                    ) {
                        roots.add(directory)
                    }
                }
            }
        }
        val visited = HashSet<String>()

        fun scan(directory: String) {
            if (!visited.add(directory)) return
            if (consider(directory)) return
            val children = try {
                workTree.list(directory)
            } catch (_: NoSuchFileException) {
                return
            } catch (_: Exception) {
                // An unreadable directory is skipped, matching git's warning
                // behavior. Recursing into it would abort the whole add.
                return
            }
            for (info in children) {
                if (info.name == DOT_GIT || !info.isDirectory) continue
                val path = if (directory.isEmpty()) info.name else "$directory/${info.name}"
                if (insideIndexGitlink(path)) continue
                if (!force && ignoreRules.isIgnored(path, isDirectory = true)) continue
                scan(path)
            }
        }
        for (root in roots) scan(root)

        return candidates.associateWith { embeddedRepositoryHead(it) }
    }

    private fun embeddedRepositorySelected(
        path: String,
        workFiles: List<WorkTreeFile>,
        specs: List<Pathspec>
    ): Boolean {
        val foldedPath = foldPath(path)
        if (specs.any {
                it.matchesEverything || it.matches(path) ||
                    foldPath(it.literalPath) == foldedPath
            }
        ) {
            return true
        }
        return workFiles.any {
            foldPath(it.path).startsWith("$foldedPath/") &&
                Pathspec.matchesAny(it.path, specs)
        }
    }

    /**
     * Reads the commit checked out in the nested repository at [path], or
     * `null` when it is unborn or its `.git` pointer escapes the working tree.
     */
    private fun embeddedRepositoryHead(path: String): ObjectId? {
        val dotGit = "$path/.git"
        val gitDir = when {
            workTree.isDirectory(dotGit) -> dotGit
            workTree.isFile(dotGit) -> {
                val text = readTextOrNull(dotGit) ?: return null
                val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                    ?: return null
                if (!line.startsWith("gitdir:")) return null
                resolveWithinWorkTree(
                    path,
                    line.substring("gitdir:".length).trim()
                ) ?: return null
            }
            else -> return null
        }
        val head = readTextOrNull("$gitDir/HEAD") ?: return null
        val line = head.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: return null
        if (!line.startsWith("ref:")) return ObjectId.fromHexOrNull(line)
        return readNestedReference(
            gitDir,
            line.substring("ref:".length).trim(),
            depth = 0
        )
    }

    private fun readNestedReference(
        gitDir: String,
        ref: String,
        depth: Int
    ): ObjectId? {
        if (depth > MAX_NESTED_REF_DEPTH || ref.isEmpty()) return null
        if (ref.startsWith("/") || ref.split('/').any {
                it.isEmpty() || it == "." || it == ".."
            }
        ) {
            return null
        }
        val text = readTextOrNull("$gitDir/$ref")
        if (text != null) {
            val value = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                ?: return null
            if (value.startsWith("ref:")) {
                return readNestedReference(
                    gitDir,
                    value.substring("ref:".length).trim(),
                    depth + 1
                )
            }
            return ObjectId.fromHexOrNull(value)
        }
        val packed = readTextOrNull("$gitDir/packed-refs") ?: return null
        for (rawLine in packed.lineSequence()) {
            val packedLine = rawLine.trim()
            if (packedLine.isEmpty() || packedLine.startsWith("#") ||
                packedLine.startsWith("^")
            ) {
                continue
            }
            val space = packedLine.indexOf(' ')
            if (space <= 0) continue
            if (packedLine.substring(space + 1).trim() != ref) continue
            ObjectId.fromHexOrNull(packedLine.substring(0, space))?.let { return it }
        }
        return null
    }

    /** Resolves a gitfile target without leaving the working-tree store. */
    private fun resolveWithinWorkTree(base: String, target: String): String? {
        val unified = target.replace('\\', '/')
        if (unified.startsWith("/")) return null
        if (unified.length >= 2 && unified[1] == ':' && unified[0].isLetter()) return null
        val parts = ArrayList<String>()
        for (component in base.replace('\\', '/').split('/')) {
            if (component.isNotEmpty()) parts.add(component)
        }
        for (component in unified.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts.add(component)
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString("/")
    }

    private fun readTextOrNull(path: String): String? = try {
        workTree.read(path).decodeToString()
    } catch (_: NoSuchFileException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun foldPath(path: String): String =
        if (ignoreCase) path.lowercase() else path

    /** Finds the stage-0 entry whose path matches [path] under `core.ignorecase`. */
    private fun indexEntryByFold(index: DirCache, path: String): DirCacheEntry? {
        val folded = foldPath(path)
        return index.entries.firstOrNull { it.stage == 0 && foldPath(it.path) == folded }
    }

    private fun covered(path: String, specs: List<Pathspec>): Boolean =
        Pathspec.matchesAny(path, specs)

    /**
     * Matches an untracked worktree path. Git's pathspec matching is
     * case-sensitive, but the filesystem lookup that discovers a new file is
     * case-insensitive. Existing index entries are handled separately so an
     * explicit `add file.txt` does not silently restage `File.txt`.
     */
    private fun coveredUntracked(path: String, specs: List<Pathspec>): Boolean {
        if (Pathspec.matchesAny(path, specs)) return true
        if (!ignoreCase) return false
        return specs.any { spec ->
            if (spec.hasWildcard || spec.rawPattern != spec.literalPath) return@any false
            val literal = spec.literalPath
            if (literal.isEmpty()) return@any false
            val foldedPath = foldPath(path)
            val foldedLiteral = foldPath(literal)
            if (spec.directoryOnly) {
                foldedPath.startsWith("$foldedLiteral/")
            } else {
                foldedPath == foldedLiteral || foldedPath.startsWith("$foldedLiteral/")
            }
        }
    }

    private fun matchesPathspec(path: String, spec: String): Boolean =
        Pathspec.compile(spec).matches(path)

    private companion object {
        const val DOT_GIT = ".git"
        const val MAX_NESTED_REF_DEPTH = 8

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
