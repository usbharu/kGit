package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.storage.ObjectInserter
import org.kgit.core.storage.ObjectReader

/** Thrown when `write-tree`/commit encounters unresolved index stages. */
class UnmergedIndexException(paths: List<String>) : IllegalStateException(
    buildString {
        append("cannot write tree with unmerged entries:")
        for (path in paths) {
            append("\n  ")
            append(path)
        }
    }
) {
    val paths: List<String> = paths.toList()
}

/**
 * Builds Git tree objects from a [DirCache].
 *
 * Only stage 0 entries are accepted; any conflict stage is reported with the
 * affected paths. Nested trees are written bottom-up through [inserter], and
 * the root id is returned. An empty index produces Git's well-known empty tree
 * (`4b825dc642cb6eb9a060e54bf8d69288fbee4904`), which is also inserted so a
 * subsequent commit object can be validated normally.
 */
class TreeBuilder(
    private val inserter: ObjectInserter,
    private val reader: ObjectReader? = inserter as? ObjectReader
) {
    /** Writes the tree for [index] and returns the root tree id. */
    fun writeTree(index: DirCache): ObjectId {
        val unmerged = index.entries
            .filter { it.stage != 0 }
            .map { it.path }
            .distinct()
        if (unmerged.isNotEmpty()) throw UnmergedIndexException(unmerged)

        if (index.entries.isEmpty()) {
            inserter.insert(Tree(emptyList()))
            return EMPTY_TREE_ID
        }

        val root = Node()
        for (entry in index.entries) {
            // `git add -N` records intent-to-add entries that must not appear
            // in the tree; Git treats them as "not staged" until content is
            // actually added.
            if (entry.intentToAdd) continue
            addEntry(root, entry)
        }
        return writeNode(root)
    }

    private fun addEntry(root: Node, entry: DirCacheEntry) {
        if (entry.mode.isTree) {
            throw IllegalArgumentException(
                "tree mode ${entry.mode} is not valid for index path '${entry.path}'"
            )
        }
        if (!entry.mode.isGitlink) {
            val objectReader = reader
            if (objectReader != null) {
                val raw = objectReader.readRaw(entry.objectId)
                if (raw.type != ObjectType.BLOB) {
                    throw IllegalArgumentException(
                        "object ${entry.objectId.name()} for '${entry.path}' is a " +
                            "${raw.type.label}, not a blob"
                    )
                }
            }
        }
        val components = splitPath(entry.pathBytes)
        var node = root
        var index = 0
        while (index < components.size - 1) {
            val component = ByteKey(components[index])
            if (node.files.containsKey(component)) {
                throw IllegalStateException(
                    "index contains both a file and a directory at '${entry.path}'"
                )
            }
            node = node.directories.getOrPut(component) { Node() }
            index++
        }
        val name = ByteKey(components.last())
        if (node.files.containsKey(name) || node.directories.containsKey(name)) {
            throw IllegalStateException(
                "index contains conflicting entries at path '${entry.path}'"
            )
        }
        node.files[name] = entry
    }

    private fun writeNode(node: Node): ObjectId {
        val entries = ArrayList<TreeEntry>(node.files.size + node.directories.size)
        for ((name, entry) in node.files) {
            entries.add(TreeEntry(entry.mode, name.bytes, entry.objectId))
        }
        for ((name, child) in node.directories) {
            entries.add(TreeEntry(FileMode.TREE, name.bytes, writeNode(child)))
        }
        return inserter.insert(Tree(entries))
    }

    private fun splitPath(path: ByteArray): List<ByteArray> {
        if (path.isEmpty()) throw IllegalArgumentException("index path must not be empty")
        val result = ArrayList<ByteArray>()
        var start = 0
        var index = 0
        while (index <= path.size) {
            if (index == path.size || path[index] == '/'.code.toByte()) {
                if (index == start) {
                    throw IllegalArgumentException(
                        "index path contains an empty component: ${path.decodeToString()}"
                    )
                }
                result.add(path.copyOfRange(start, index))
                start = index + 1
            }
            index++
        }
        return result
    }

    private class Node {
        val files = LinkedHashMap<ByteKey, DirCacheEntry>()
        val directories = LinkedHashMap<ByteKey, Node>()
    }

    /** Byte-array map key with content equality. */
    private class ByteKey(val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is ByteKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    companion object {
        /** Git's canonical empty tree id. */
        val EMPTY_TREE_ID: ObjectId =
            ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904")

        /** Alias for [EMPTY_TREE_ID]. */
        val EMPTY_TREE: ObjectId get() = EMPTY_TREE_ID
    }
}
