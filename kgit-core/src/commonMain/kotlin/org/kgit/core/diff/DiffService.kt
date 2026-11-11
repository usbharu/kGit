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
import org.kgit.core.worktree.Pathspec

/** The kind of change represented by a [DiffEntry]. */
enum class DiffStatus(val letter: Char) {
    ADDED('A'),
    MODIFIED('M'),
    DELETED('D'),
    TYPE_CHANGED('T'),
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
    val combined: Boolean = false
) {
    val path: String get() = pathBytes.decodeToString()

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
class DiffService(private val repository: Repository) {
    private val objects = repository.objectDatabase
    private val workTree = repository.workTree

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
            val oldData = old?.let { blobData(it) }
            val newData = new?.let { blobData(it) }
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
            val oldData = old?.let { blobData(it) }
            val newData = new?.let {
                if (it.mode.isGitlink) null else readBlob(it.objectId)
            }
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
            if (entry.skipWorktree) continue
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
                fileModeTrusted
            )
            val currentId = current?.let {
                GitObjectCodec.hashObject(ObjectType.BLOB, it.data)
            }
            if (current != null && current.mode == oldMode && currentId == oldId) {
                continue
            }
            val oldData = if (entry.intentToAdd) {
                intentItem?.let { blobData(it) }
            } else {
                if (entry.mode.isGitlink) null else readBlob(entry.objectId)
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
                currentId,
                current.data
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
        val tree = commitTree(commit)
        val oldItems = flatten(tree)
        val index = repository.indexFile.read()
        val indexItems = LinkedHashMap<PathKey, org.kgit.core.index.DirCacheEntry>()
        for (entry in index.entries) {
            if (entry.stage != 0) continue
            indexItems[PathKey(entry.pathBytes)] = entry
        }
        val fileModeTrusted = repository.config.getBoolean("core", null, "filemode") ?: true

        val result = ArrayList<DiffEntry>()
        for (key in unionKeys(oldItems, indexItems)) {
            val old = oldItems[key]
            val indexEntry = indexItems[key]
            val path = old?.path ?: indexEntry!!.path
            if (!matches(path, pathspecs)) continue
            val pathBytes = old?.pathBytes ?: indexEntry!!.pathBytes
            val current = indexEntry?.let {
                readWorktree(it.path, old?.mode ?: it.mode, fileModeTrusted)
            }
            val currentId = current?.let {
                GitObjectCodec.hashObject(ObjectType.BLOB, it.data)
            }
            if (old != null && current != null &&
                old.mode == current.mode && old.id == currentId
            ) {
                continue
            }
            val oldData = old?.let { blobData(it) }
            addEntry(
                result,
                pathBytes,
                old?.mode,
                old?.id,
                oldData,
                current?.mode,
                currentId,
                current?.data
            )
        }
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
        val worktree = readWorktree(path, stage2.mode, fileModeTrusted) ?: return fallback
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

    private fun addEntry(
        target: MutableList<DiffEntry>,
        pathBytes: ByteArray,
        oldMode: FileMode?,
        oldId: ObjectId?,
        oldData: ByteArray?,
        newMode: FileMode?,
        newId: ObjectId?,
        newData: ByteArray?
    ) {
        if (oldMode == null && newMode == null) return
        val status = when {
            oldMode == null -> DiffStatus.ADDED
            newMode == null -> DiffStatus.DELETED
            kind(oldMode) != kind(newMode) -> DiffStatus.TYPE_CHANGED
            oldId != newId || oldMode != newMode -> DiffStatus.MODIFIED
            else -> return
        }
        val binary = (oldData != null && containsNul(oldData)) ||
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
                binary = binary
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

    private fun blobData(item: TreeItem): ByteArray? {
        if (item.mode.isGitlink) return null
        val raw = objects.readRaw(item.id)
        if (raw.type != ObjectType.BLOB) {
            throw IllegalStateException(
                "tree entry ${item.path} points at ${item.id.name()}, " +
                    "which is a ${raw.type.label}, not a blob"
            )
        }
        return raw.data
    }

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
        fileModeTrusted: Boolean
    ): WorkTreeContent? {
        val store = workTree
            ?: throw IllegalStateException("this operation must be run in a work tree")
        if (!store.exists(path) || store.isDirectory(path)) return null
        val symbolicLink = store.isSymbolicLink(path)
        val data = try {
            if (symbolicLink) {
                store.readSymbolicLink(path).encodeToByteArray()
            } else {
                store.read(path)
            }
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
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
        return WorkTreeContent(mode, data)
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

    private data class WorkTreeContent(val mode: FileMode, val data: ByteArray)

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
