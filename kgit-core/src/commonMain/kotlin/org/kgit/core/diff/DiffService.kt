package org.kgit.core.diff

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.objects.TreeItem
import org.kgit.core.repo.Repository
import org.kgit.core.storage.ObjectReader
import org.kgit.core.worktree.GitAttributes
import org.kgit.core.worktree.Pathspec
import org.kgit.core.worktree.SubmoduleSupport
import org.kgit.core.worktree.UntrackedFilesMode

/** The kind of change represented by a [DiffEntry]. */
enum class DiffStatus(val letter: Char) {
    ADDED('A'),
    MODIFIED('M'),
    DELETED('D'),
    TYPE_CHANGED('T'),
    RENAMED('R'),
    UNMERGED('U')
}

/**
 * One path-level difference between two trees, or between a tree/index and the
 * working tree.
 *
 * [pathBytes] is the raw repository-relative path. Data is populated for text
 * and binary blobs so the formatter can work without touching the repository;
 * gitlink entries have no blob data. [oldId] and [newId] may be null on the
 * missing side of an add or delete.
 */
class DiffEntry(
    val pathBytes: ByteArray,
    val status: DiffStatus,
    val oldMode: FileMode?,
    val newMode: FileMode?,
    val oldId: ObjectId?,
    val newId: ObjectId?,
    val oldData: ByteArray?,
    val newData: ByteArray?,
    val binary: Boolean,
    /** Old path for a rename; `null` for every other status. */
    val oldPathBytes: ByteArray? = null,
    /** Git's similarity score for a rename (100 for an exact rename). */
    val similarity: Int? = null,
    /** True for a conflicted index path that has no stage-0 entry. */
    val unmerged: Boolean = false,
    /** Stage 2 (ours) blob when [unmerged]; used for combined diff output. */
    val stage2Id: ObjectId? = null,
    /** Stage 3 (theirs) blob when [unmerged]. */
    val stage3Id: ObjectId? = null,
    val stage2Mode: FileMode? = null,
    val stage3Mode: FileMode? = null,
    val stage2Data: ByteArray? = null,
    val stage3Data: ByteArray? = null,
    /** True when the worktree contains both sides and a combined diff is possible. */
    val combined: Boolean = false,
    /**
     * True when [newData]/[newId] came from the working tree rather than a
     * tree or index entry. `--stat` uses this to keep Git's `Bin N -> M bytes`
     * display for a work-tree mode-only change, while a tree/index mode-only
     * change prints just `Bin`.
     */
    val newFromWorktree: Boolean = false
) {
    val path: String get() = pathBytes.decodeToString()

    /** Old path for a rename, or `null`. */
    val oldPath: String? get() = oldPathBytes?.decodeToString()

    /** Alias used by formatters and tests that distinguish raw from display paths. */
    val displayPath: String get() = path

    override fun toString(): String =
        "DiffEntry(${status.letter}, ${path}, $oldMode -> $newMode)"
}

/**
 * Computes diff entries for tree-to-tree, HEAD-to-index, index-to-worktree and
 * commit-to-worktree comparisons.
 *
 * Untracked worktree paths are never included. For `commitToWorktree` the index
 * determines which worktree paths are tracked, matching Git: a path removed
 * from the index is treated as deleted even if an untracked file with the same
 * name exists.
 */
class DiffService internal constructor(
    private val repository: Repository,
    private val minimumScore: Int,
    renames: Boolean?,
    private val objects: ObjectReader
) {
    constructor(
        repository: Repository,
        minimumScore: Int = 50,
        renames: Boolean? = null
    ) : this(repository, minimumScore, renames, repository.objectDatabase)

    private val renamesEnabled: Boolean = renames
        ?: (repository.config.getString("diff", key = "renames")?.lowercase() != "false")
    private val workTree = repository.workTree
    private val attributes = workTree?.let {
        GitAttributes(
            it,
            repository.config,
            repository.isWindows,
            gitDir = repository.gitDir
        )
    }

    /** Compares two flattened trees; `null` denotes the empty tree. */
    fun treeToTree(
        oldTree: ObjectId?,
        newTree: ObjectId?,
        pathspecs: List<Pathspec> = emptyList()
    ): List<DiffEntry> {
        val oldItems = flatten(oldTree)
        val newItems = flatten(newTree)
        val result = ArrayList<DiffEntry>()
        for (key in unionKeys(oldItems, newItems)) {
            val old = oldItems[key]
            val new = newItems[key]
            if (old != null && new != null && old.mode == new.mode && old.id == new.id) continue
            val path = old?.path ?: new!!.path
            if (!matches(path, pathspecs)) continue
            val pathBytes = old?.pathBytes ?: new!!.pathBytes
            val oldData = old?.let { entryData(it) }
            val newData = new?.let { entryData(it) }
            addEntry(
                result,
                pathBytes,
                old?.mode,
                old?.id,
                oldData,
                new?.mode,
                new?.id,
                newData
            )
        }
        if (renamesEnabled) pairRenames(result)
        return sortEntries(result)
    }

    /** Compares the HEAD tree with stage-0 index entries (`diff --cached`). */
    fun headToIndex(pathspecs: List<Pathspec> = emptyList()): List<DiffEntry> =
        commitToIndex(repository.headCommitId(), pathspecs)

    /** Compares [commit]'s tree (or the empty tree when null) with the index. */
    fun commitToIndex(
        commit: ObjectId?,
        pathspecs: List<Pathspec> = emptyList()
    ): List<DiffEntry> {
        val oldItems = if (commit == null) emptyMap() else flatten(commitTree(commit))
        val index = repository.indexFile.read()
        val indexItems = LinkedHashMap<PathKey, org.kgit.core.index.DirCacheEntry>()
        val ignoredPaths = HashSet<PathKey>()
        val conflictStages = LinkedHashMap<PathKey, MutableList<org.kgit.core.index.DirCacheEntry>>()
        for (entry in index.entries) {
            if (entry.stage != 0) {
                conflictStages.getOrPut(PathKey(entry.pathBytes)) { ArrayList() }.add(entry)
                continue
            }
            if (entry.intentToAdd) {
                ignoredPaths.add(PathKey(entry.pathBytes))
                continue
            }
            indexItems[PathKey(entry.pathBytes)] = entry
        }

        val result = ArrayList<DiffEntry>()
        for (key in unionKeys(oldItems, indexItems)) {
            if (key in ignoredPaths || key in conflictStages) continue
            val old = oldItems[key]
            val new = indexItems[key]
            if (old != null && new != null && old.mode == new.mode && old.id == new.objectId) {
                continue
            }
            val path = old?.path ?: new!!.path
            if (!matches(path, pathspecs)) continue
            val pathBytes = old?.pathBytes ?: new!!.pathBytes
            val oldData = old?.let { entryData(it) }
            val newData = new?.let { entryData(it.mode, it.objectId) }
            addEntry(
                result,
                pathBytes,
                old?.mode,
                old?.id,
                oldData,
                new?.mode,
                new?.objectId,
                newData
            )
        }
        for ((key, entries) in conflictStages) {
            val display = entries.first().path
            if (!matches(display, pathspecs)) continue
            result.add(unmergedEntry(key.bytes, display, entries, combined = false))
        }
        if (renamesEnabled) pairRenames(result)
        return sortEntries(result)
    }

    /** Compares stage-0 index entries with tracked working-tree content. */
    fun indexToWorktree(pathspecs: List<Pathspec> = emptyList()): List<DiffEntry> {
        val index = repository.indexFile.read()
        val fileModeTrusted = repository.config.getBoolean("core", null, "filemode") ?: true
        val result = ArrayList<DiffEntry>()
        var headItems: Map<PathKey, TreeItem>? = null
        val conflictStages = LinkedHashMap<PathKey, MutableList<org.kgit.core.index.DirCacheEntry>>()

        for (entry in index.entries) {
            if (entry.stage != 0) {
                conflictStages.getOrPut(PathKey(entry.pathBytes)) { ArrayList() }.add(entry)
                continue
            }
            // Both flags tell Git to trust the index instead of the working
            // tree, so an unstaged edit on such a path is not a diff.
            if (entry.skipWorktree || entry.assumeValid) continue
            if (!matches(entry.path, pathspecs)) continue

            val intentItem = if (entry.intentToAdd) {
                val items = headItems ?: run {
                    val head = repository.headCommitId()
                    val loaded = if (head == null) emptyMap() else flatten(commitTree(head))
                    headItems = loaded
                    loaded
                }
                items[PathKey(entry.pathBytes)]
            } else {
                null
            }
            val oldMode = if (entry.intentToAdd) intentItem?.mode else entry.mode
            val oldId = if (entry.intentToAdd) intentItem?.id else entry.objectId
            val current = readWorktree(
                entry.path,
                oldMode ?: entry.mode,
                fileModeTrusted,
                oldId
            )
            val sameIdentity = current != null && current.mode == oldMode && current.id == oldId
            // Identical mode and blob id already prove the content is
            // unchanged for ordinary files; avoid loading the old blob.
            if (sameIdentity && !oldMode.isGitlink) {
                continue
            }
            val oldData = if (entry.intentToAdd) {
                intentItem?.let { entryData(it) }
            } else {
                entryData(entry.mode, entry.objectId)
            }
            // A gitlink's identity is its HEAD commit, so a dirty submodule
            // still needs its pseudo-blob compared.
            if (sameIdentity && oldData != null && current.data.contentEquals(oldData)) {
                continue
            }
            if (current == null) {
                if (oldMode != null) {
                    addEntry(
                        result,
                        entry.pathBytes,
                        oldMode,
                        oldId,
                        oldData,
                        null,
                        null,
                        null
                    )
                }
                continue
            }
            addEntry(
                result,
                entry.pathBytes,
                oldMode,
                oldId,
                oldData,
                current.mode,
                current.id,
                current.data,
                newFromWorktree = true
            )
        }
        for ((key, entries) in conflictStages) {
            val display = entries.first().path
            if (!matches(display, pathspecs)) continue
            result.add(
                unmergedWorktreeEntry(
                    key.bytes,
                    display,
                    entries,
                    fileModeTrusted
                )
            )
        }
        return sortEntries(result)
    }

    /**
     * Compares [commit] with the working tree. The index is used only to decide
     * which paths are tracked; file content always comes from the worktree.
     */
    fun commitToWorktree(
        commit: ObjectId,
        pathspecs: List<Pathspec> = emptyList()
    ): List<DiffEntry> {
        val oldItems = flatten(commitTree(commit))
        val index = repository.indexFile.read()
        val indexItems = LinkedHashMap<PathKey, org.kgit.core.index.DirCacheEntry>()
        val conflictStages =
            LinkedHashMap<PathKey, MutableList<org.kgit.core.index.DirCacheEntry>>()
        for (entry in index.entries) {
            if (entry.stage == 0) {
                indexItems[PathKey(entry.pathBytes)] = entry
            } else {
                conflictStages.getOrPut(PathKey(entry.pathBytes)) { ArrayList() }.add(entry)
            }
        }
        val fileModeTrusted = repository.config.getBoolean("core", null, "filemode") ?: true

        val result = ArrayList<DiffEntry>()
        val keys = LinkedHashSet<PathKey>()
        keys.addAll(oldItems.keys)
        keys.addAll(indexItems.keys)
        keys.addAll(conflictStages.keys)
        for (key in keys) {
            val old = oldItems[key]
            val indexEntry = indexItems[key]
            val stages = conflictStages[key]
            val path = old?.path ?: indexEntry?.path ?: stages!!.first().path
            if (!matches(path, pathspecs)) continue
            val pathBytes = old?.pathBytes
                ?: indexEntry?.pathBytes
                ?: stages!!.first().pathBytes

            // A skip-worktree or assume-unchanged entry hides working-tree
            // edits, but a staged change is still a difference from HEAD.
            if (indexEntry != null && (indexEntry.skipWorktree || indexEntry.assumeValid)) {
                if (old == null || old.mode != indexEntry.mode ||
                    old.id != indexEntry.objectId
                ) {
                    addEntry(
                        result,
                        pathBytes,
                        old?.mode,
                        old?.id,
                        old?.let { entryData(it) },
                        indexEntry.mode,
                        indexEntry.objectId,
                        entryData(indexEntry.mode, indexEntry.objectId)
                    )
                }
                continue
            }

            val worktreeMode = old?.mode
                ?: indexEntry?.mode
                ?: stages!!.first().mode
            val fallbackId = old?.id
                ?: indexEntry?.objectId
                ?: stages!!.first().objectId
            // An unmerged path has no stage 0; the worktree still holds the
            // (possibly marker-filled) result and must be compared with HEAD.
            // A path removed from the index without a conflict is a deletion
            // even when an untracked file with the same name remains.
            val current = if (indexEntry != null || stages != null) {
                readWorktree(path, worktreeMode, fileModeTrusted, fallbackId)
            } else {
                null
            }
            if (old != null && current != null &&
                old.mode == current.mode && old.id == current.id
            ) {
                if (!old.mode.isGitlink) continue
                // A dirty submodule keeps its HEAD id but changes its
                // pseudo-blob, so compare the data for gitlinks only.
                val oldGitlinkData = entryData(old)
                if (current.data.contentEquals(oldGitlinkData)) continue
                addEntry(
                    result,
                    pathBytes,
                    old.mode,
                    old.id,
                    oldGitlinkData,
                    current.mode,
                    current.id,
                    current.data,
                    newFromWorktree = true
                )
                continue
            }
            if (old == null && current == null) continue
            addEntry(
                result,
                pathBytes,
                old?.mode,
                old?.id,
                old?.let { entryData(it) },
                current?.mode,
                current?.id,
                current?.data,
                newFromWorktree = current != null
            )
        }
        if (renamesEnabled) pairRenames(result)
        return sortEntries(result)
    }

    /** Compares [commit] with its first parent; a root commit compares to empty. */
    fun commitToParent(
        commit: ObjectId,
        pathspecs: List<Pathspec> = emptyList()
    ): List<DiffEntry> {
        val parsed = readCommit(commit)
        val parentTree = parsed.parents.firstOrNull()?.let { commitTree(it) }
        return treeToTree(parentTree, parsed.tree, pathspecs)
    }

    /** Compares the trees of two commits. */
    fun commitToCommit(
        oldCommit: ObjectId,
        newCommit: ObjectId,
        pathspecs: List<Pathspec> = emptyList()
    ): List<DiffEntry> = treeToTree(commitTree(oldCommit), commitTree(newCommit), pathspecs)

    private fun unmergedEntry(
        pathBytes: ByteArray,
        path: String,
        entries: List<org.kgit.core.index.DirCacheEntry>,
        combined: Boolean
    ): DiffEntry {
        val stage2 = entries.firstOrNull { it.stage == 2 }
        val stage3 = entries.firstOrNull { it.stage == 3 }
        return DiffEntry(
            pathBytes = pathBytes.copyOf(),
            status = DiffStatus.UNMERGED,
            oldMode = stage2?.mode ?: stage3?.mode,
            newMode = null,
            oldId = stage2?.objectId,
            newId = null,
            oldData = null,
            newData = null,
            binary = false,
            unmerged = true,
            stage2Id = stage2?.objectId,
            stage3Id = stage3?.objectId,
            stage2Mode = stage2?.mode,
            stage3Mode = stage3?.mode,
            combined = combined
        )
    }

    private fun unmergedWorktreeEntry(
        pathBytes: ByteArray,
        path: String,
        entries: List<org.kgit.core.index.DirCacheEntry>,
        fileModeTrusted: Boolean
    ): DiffEntry {
        val fallback = unmergedEntry(pathBytes, path, entries, combined = false)
        val stage2 = entries.firstOrNull { it.stage == 2 } ?: return fallback
        val stage3 = entries.firstOrNull { it.stage == 3 } ?: return fallback
        if (stage2.mode.isGitlink || stage3.mode.isGitlink) return fallback
        val worktree = readWorktree(
            path,
            stage2.mode,
            fileModeTrusted,
            stage2.objectId
        ) ?: return fallback
        if (containsNul(worktree.data) || !hasConflictMarker(worktree.data)) return fallback
        val stage2Data = readBlob(stage2.objectId)
        val stage3Data = readBlob(stage3.objectId)
        if (containsNul(stage2Data) || containsNul(stage3Data)) return fallback
        return DiffEntry(
            pathBytes = pathBytes.copyOf(),
            status = DiffStatus.UNMERGED,
            oldMode = stage2.mode,
            newMode = worktree.mode,
            oldId = stage2.objectId,
            newId = null,
            oldData = stage2Data,
            newData = worktree.data,
            binary = false,
            unmerged = true,
            stage2Id = stage2.objectId,
            stage3Id = stage3.objectId,
            stage2Mode = stage2.mode,
            stage3Mode = stage3.mode,
            stage2Data = stage2Data,
            stage3Data = stage3Data,
            combined = true
        )
    }

    private fun hasConflictMarker(data: ByteArray): Boolean {
        for (line in RawLine.split(data)) {
            val content = line.content
            if (content.size >= 8 &&
                content[0] == '<'.code.toByte() &&
                content[1] == '<'.code.toByte() &&
                content[2] == '<'.code.toByte() &&
                content[3] == '<'.code.toByte() &&
                content[4] == '<'.code.toByte() &&
                content[5] == '<'.code.toByte() &&
                content[6] == '<'.code.toByte()
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Pairs deletions with additions. Exact blob matches are 100%-similarity
     * renames; remaining regular files are compared with Git's chunk-based
     * similarity estimator and paired when the score reaches [minimumScore].
     */
    private fun pairRenames(entries: MutableList<DiffEntry>) {
        val paired = HashSet<DiffEntry>()
        val deletions = entries.filter {
            it.status == DiffStatus.DELETED && !it.unmerged && it.oldMode?.isGitlink != true
        }
        val additions = entries.filter {
            it.status == DiffStatus.ADDED && !it.unmerged && it.newMode?.isGitlink != true
        }

        fun record(deletion: DiffEntry, addition: DiffEntry, score: Int) {
            paired.add(addition)
            paired.add(deletion)
            entries.add(
                DiffEntry(
                    pathBytes = addition.pathBytes,
                    status = DiffStatus.RENAMED,
                    oldMode = deletion.oldMode,
                    newMode = addition.newMode,
                    oldId = deletion.oldId,
                    newId = addition.newId,
                    oldData = deletion.oldData,
                    newData = addition.newData,
                    binary = deletion.binary || addition.binary,
                    oldPathBytes = deletion.pathBytes,
                    similarity = score,
                    newFromWorktree = deletion.newFromWorktree || addition.newFromWorktree
                )
            )
        }

        for (deletion in deletions) {
            val oldId = deletion.oldId ?: continue
            val oldMode = deletion.oldMode ?: continue
            val addition = additions.firstOrNull { candidate ->
                candidate !in paired &&
                    candidate.newId == oldId &&
                    candidate.newMode != null &&
                    kind(candidate.newMode) == kind(oldMode)
            } ?: continue
            record(deletion, addition, 100)
        }

        val remainingDeletions = deletions.filter {
            it !in paired && kind(it.oldMode!!) == 0 &&
                it.oldData != null && it.oldData.isNotEmpty()
        }
        val remainingAdditions = additions.filter {
            it !in paired && kind(it.newMode!!) == 0 &&
                it.newData != null && it.newData.isNotEmpty()
        }
        for (addition in remainingAdditions) {
            var best: DiffEntry? = null
            var bestScore = -1
            var bestNameScore = -1
            for (deletion in remainingDeletions) {
                if (deletion in paired) continue
                val score = Similarity.score(
                    deletion.oldData!!,
                    addition.newData!!,
                    minimumScore
                )
                if (score < minimumScore) continue
                val nameScore = if (basenameSame(deletion.path, addition.path)) 1 else 0
                if (score > bestScore || (score == bestScore && nameScore > bestNameScore)) {
                    best = deletion
                    bestScore = score
                    bestNameScore = nameScore
                }
            }
            if (best != null) record(best, addition, bestScore)
        }
        if (paired.isNotEmpty()) entries.removeAll(paired)
    }

    private fun basenameSame(left: String, right: String): Boolean {
        val leftBase = left.substringAfterLast('/')
        val rightBase = right.substringAfterLast('/')
        return leftBase == rightBase
    }

    private fun addEntry(
        target: MutableList<DiffEntry>,
        pathBytes: ByteArray,
        oldMode: FileMode?,
        oldId: ObjectId?,
        oldData: ByteArray?,
        newMode: FileMode?,
        newId: ObjectId?,
        newData: ByteArray?,
        newFromWorktree: Boolean = false
    ) {
        if (oldMode == null && newMode == null) return
        val dataDiffers = oldData != null && newData != null &&
            !oldData.contentEquals(newData)
        val status = when {
            oldMode == null -> DiffStatus.ADDED
            newMode == null -> DiffStatus.DELETED
            kind(oldMode) != kind(newMode) -> DiffStatus.TYPE_CHANGED
            oldId != newId || oldMode != newMode || dataDiffers -> DiffStatus.MODIFIED
            else -> return
        }
        val forcedBinary = attributes
            ?.isDiffDisabled(pathBytes.decodeToString()) == true
        val binary = forcedBinary ||
            (oldData != null && containsNul(oldData)) ||
            (newData != null && containsNul(newData)) ||
            (oldData == null && oldMode?.isGitlink == true) ||
            (newData == null && newMode?.isGitlink == true)
        target.add(
            DiffEntry(
                pathBytes = pathBytes.copyOf(),
                status = status,
                oldMode = oldMode,
                newMode = newMode,
                oldId = oldId,
                newId = newId,
                oldData = oldData?.copyOf(),
                newData = newData?.copyOf(),
                binary = binary,
                newFromWorktree = newFromWorktree
            )
        )
    }

    private fun flatten(tree: ObjectId?): Map<PathKey, TreeItem> {
        if (tree == null) return emptyMap()
        val result = LinkedHashMap<PathKey, TreeItem>()
        for (item in TreeFlattener(objects).flatten(tree)) {
            result[PathKey(item.pathBytes)] = item
        }
        return result
    }

    private fun entryData(item: TreeItem): ByteArray = entryData(item.mode, item.id)

    private fun entryData(mode: FileMode, id: ObjectId): ByteArray =
        if (mode.isGitlink) gitlinkText(id) else readBlob(id)

    /**
     * Git renders a gitlink as a one-line pseudo-blob, not as an object read
     * from this repository. That keeps `--stat` textual and matches Git's
     * `Subproject commit ...` output.
     */
    private fun gitlinkText(id: ObjectId): ByteArray =
        "Subproject commit ${id.name()}\n".encodeToByteArray()

    private fun readBlob(id: ObjectId): ByteArray {
        val raw = objects.readRaw(id)
        if (raw.type != ObjectType.BLOB) {
            throw IllegalStateException(
                "object ${id.name()} is a ${raw.type.label}, not a blob"
            )
        }
        return raw.data
    }

    private fun readWorktree(
        path: String,
        oldMode: FileMode,
        fileModeTrusted: Boolean,
        fallbackGitlinkId: ObjectId? = null
    ): WorkTreeContent? {
        val store = workTree
            ?: throw IllegalStateException("this operation must be run in a work tree")
        if (!store.exists(path)) return null
        if (oldMode.isGitlink && store.isDirectory(path)) {
            // A submodule's content is its checked-out HEAD, not a blob in
            // this repository's object database. An unreadable HEAD is left
            // as the index id rather than reported as a deletion.
            val head = submoduleHead(path) ?: fallbackGitlinkId ?: return null
            // `git diff` only marks a submodule `-dirty` for tracked changes;
            // untracked files inside the submodule affect status, not diff.
            if (SubmoduleSupport.isDirty(store, path, UntrackedFilesMode.NO)) {
                val dirtyText = "Subproject commit ${head.name()}-dirty\n".encodeToByteArray()
                return WorkTreeContent(FileMode.GITLINK, dirtyText, head)
            }
            return WorkTreeContent(FileMode.GITLINK, gitlinkText(head), head)
        }
        if (store.isDirectory(path)) return null
        val symbolicLink = store.isSymbolicLink(path)
        if (!symbolicLink && !store.isRegularFile(path)) {
            // Git reports tracked FIFOs, sockets and device nodes as hashing
            // failures instead of blocking on them or treating them as text.
            throw IllegalStateException(
                "error: $path: unsupported file type\n" +
                    "fatal: cannot hash $path"
            )
        }
        val raw = try {
            if (symbolicLink) {
                store.readSymbolicLinkBytes(path)
            } else {
                store.read(path)
            }
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        // Git compares and renders the cleaned (LF) form of a text file, so a
        // CRLF checkout with no content change is not a diff.
        val data = if (symbolicLink) raw else attributes?.clean(path, raw) ?: raw
        var mode = when {
            symbolicLink -> FileMode.SYMLINK
            store.isExecutable(path) -> FileMode.EXECUTABLE_FILE
            else -> FileMode.REGULAR_FILE
        }
        if (!fileModeTrusted && !symbolicLink &&
            (oldMode.isRegularFile || oldMode.isExecutableFile)
        ) {
            mode = oldMode
        }
        val id = GitObjectCodec.hashObject(ObjectType.BLOB, data)
        return WorkTreeContent(mode, data, id)
    }

    /** Resolves the commit checked out in the submodule at [path], if any. */
    private fun submoduleHead(path: String): ObjectId? {
        val store = workTree ?: return null
        val dotGit = "$path/.git"
        val gitDir = when {
            store.isDirectory(dotGit) -> dotGit
            store.isFile(dotGit) -> {
                val headText = readTextOrNull(dotGit) ?: return null
                val line = headText.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                    ?: return null
                if (!line.startsWith("gitdir:")) return null
                val value = line.substringAfter("gitdir:").trim()
                if (value.isEmpty()) return null
                resolveRelativePath(path, value) ?: return null
            }
            else -> return null
        }
        return readGitDirHead(gitDir)
    }

    private fun readGitDirHead(gitDir: String): ObjectId? {
        val headText = readTextOrNull(joinPath(gitDir, "HEAD")) ?: return null
        val line = headText.lineSequence().firstOrNull()?.trim().orEmpty()
        if (line.isEmpty()) return null
        if (!line.startsWith("ref:")) return ObjectId.fromHexOrNull(line)
        val ref = line.substringAfter("ref:").trim()
        if (ref.isEmpty()) return null
        readTextOrNull(joinPath(gitDir, ref))?.let { refText ->
            refText.lineSequence().firstOrNull()?.trim()?.let { value ->
                ObjectId.fromHexOrNull(value)?.let { return it }
            }
        }
        val packed = readTextOrNull(joinPath(gitDir, "packed-refs")) ?: return null
        for (packedLine in packed.lineSequence()) {
            val trimmed = packedLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("^")) {
                continue
            }
            val space = trimmed.indexOf(' ')
            if (space <= 0) continue
            if (trimmed.substring(space + 1).trim() == ref) {
                ObjectId.fromHexOrNull(trimmed.substring(0, space))?.let { return it }
            }
        }
        return null
    }

    private fun readTextOrNull(path: String): String? =
        try {
            workTree?.read(path)?.decodeToString()
        } catch (_: NoSuchFileException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun joinPath(parent: String, child: String): String =
        if (parent.isEmpty()) child else "$parent/$child"

    /** Resolves a gitdir file's relative target inside the worktree store. */
    private fun resolveRelativePath(base: String, target: String): String? {
        val unified = target.replace('\\', '/')
        if (unified.startsWith("/")) return null
        val parts = ArrayList<String>()
        for (component in base.replace('\\', '/').split('/')) {
            if (component.isNotEmpty()) parts.add(component)
        }
        for (component in unified.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.size - 1)
                }
                else -> parts.add(component)
            }
        }
        return parts.joinToString("/")
    }

    private fun commitTree(commit: ObjectId): ObjectId = readCommit(commit).tree

    private fun readCommit(id: ObjectId): Commit {
        val raw = objects.readRaw(id)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalArgumentException(
                "object ${id.name()} is a ${raw.type.label}, not a commit"
            )
        }
        return Commit.parse(raw.data)
    }

    private fun matches(path: String, pathspecs: List<Pathspec>): Boolean =
        pathspecs.isEmpty() || pathspecs.any { it.matches(path) }

    private fun sortEntries(entries: MutableList<DiffEntry>): List<DiffEntry> {
        entries.sortWith(ENTRY_ORDER)
        return entries
    }

    private fun unionKeys(
        first: Map<PathKey, *>,
        second: Map<PathKey, *>
    ): Set<PathKey> {
        val result = LinkedHashSet<PathKey>()
        result.addAll(first.keys)
        result.addAll(second.keys)
        return result
    }

    private fun kind(mode: FileMode): Int = when {
        mode.isSymlink -> 1
        mode.isGitlink -> 2
        else -> 0
    }

    private data class WorkTreeContent(
        val mode: FileMode,
        val data: ByteArray,
        val id: ObjectId
    )

    /** Content-equality wrapper for raw path bytes. */
    private class PathKey(bytes: ByteArray) {
        val bytes: ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            other is PathKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    private companion object {
        val ENTRY_ORDER = Comparator<DiffEntry> { left, right ->
            compareUnsigned(left.pathBytes, right.pathBytes)
        }

        fun compareUnsigned(left: ByteArray, right: ByteArray): Int {
            val common = minOf(left.size, right.size)
            var index = 0
            while (index < common) {
                val a = left[index].toInt() and 0xFF
                val b = right[index].toInt() and 0xFF
                if (a != b) return a - b
                index++
            }
            return left.size - right.size
        }

        fun containsNul(data: ByteArray): Boolean {
            val limit = minOf(data.size, 8000)
            for (index in 0 until limit) {
                if (data[index] == 0.toByte()) return true
            }
            return false
        }
    }
}
