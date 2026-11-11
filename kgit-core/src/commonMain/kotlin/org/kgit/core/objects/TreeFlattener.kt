package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.storage.ObjectReader

/**
 * One non-tree entry produced by [TreeFlattener], addressed by its full path.
 *
 * [pathBytes] is the canonical raw path; [path] is a lenient UTF-8 decoding for
 * display. Tree names are arbitrary bytes in Git, so callers that need exact
 * paths (for example status `-z`) must use [pathBytes].
 */
data class TreeItem(
    val path: String,
    val mode: FileMode,
    val id: ObjectId,
    val pathBytes: ByteArray = path.encodeToByteArray()
) {
    init {
        require(pathBytes.isNotEmpty()) { "tree item path must not be empty" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is TreeItem &&
                path == other.path &&
                mode == other.mode &&
                id == other.id &&
                pathBytes.contentEquals(other.pathBytes)
            )

    override fun hashCode(): Int {
        var result = path.hashCode()
        result = 31 * result + mode.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + pathBytes.contentHashCode()
        return result
    }
}

/**
 * Recursively flattens a tree into its blob/gitlink entries.
 *
 * Tree objects are read through [ObjectReader], so the same code works for
 * loose objects in memory and for on-disk repositories. Malformed tree data and
 * object-type mismatches are reported as [CorruptObjectException]. A tree that
 * (directly or indirectly) refers to itself is rejected instead of recursing
 * forever, and [maxDepth] bounds hostile nesting below the root.
 *
 * The result is sorted by full path bytes. Git's tree-object ordering compares
 * directory names with a trailing `/`; that ordering is applied inside each
 * [Tree] object and is intentionally different from a flat path listing.
 */
class TreeFlattener(
    private val reader: ObjectReader,
    private val maxDepth: Int = DEFAULT_MAX_DEPTH
) {
    init {
        require(maxDepth >= 0) { "maxDepth must not be negative: $maxDepth" }
    }

    /** Alias for [flatten]. */
    fun walk(rootTree: ObjectId): List<TreeItem> = flatten(rootTree)

    /** Returns all blob and gitlink entries below [rootTree]. */
    fun flatten(rootTree: ObjectId): List<TreeItem> {
        val result = ArrayList<TreeItem>()
        val active = HashSet<ObjectId>()
        visit(rootTree, ByteArray(0), 0, result, active)
        result.sortWith(PATH_ORDER)
        return result
    }

    private fun visit(
        treeId: ObjectId,
        prefix: ByteArray,
        depth: Int,
        result: MutableList<TreeItem>,
        active: MutableSet<ObjectId>
    ) {
        if (depth > maxDepth) {
            throw CorruptObjectException(
                "tree nesting exceeds the maximum depth of $maxDepth at ${treeId.name()}"
            )
        }
        if (!active.add(treeId)) {
            throw CorruptObjectException(
                "tree cycle detected at ${treeId.name()} (path '${prefix.decodeToString()}')"
            )
        }
        try {
            val raw = reader.readRaw(treeId)
            if (raw.type != ObjectType.TREE) {
                throw CorruptObjectException(
                    "object ${treeId.name()} is a ${raw.type.label}, not a tree"
                )
            }
            val tree = try {
                Tree.parse(raw.data)
            } catch (exception: IllegalArgumentException) {
                throw CorruptObjectException(
                    "object ${treeId.name()} has a malformed tree payload: ${exception.message}",
                    exception
                )
            }
            for (entry in tree.entries) {
                val name = entry.nameBytes
                val separatorBytes = if (prefix.isEmpty()) 0 else 1
                val path = ByteArray(prefix.size + separatorBytes + name.size)
                prefix.copyInto(path, 0)
                if (separatorBytes == 1) path[prefix.size] = '/'.code.toByte()
                name.copyInto(path, prefix.size + separatorBytes)
                if (entry.mode.isTree) {
                    visit(entry.id, path, depth + 1, result, active)
                } else {
                    result.add(
                        TreeItem(
                            path = path.decodeToString(),
                            mode = entry.mode,
                            id = entry.id,
                            pathBytes = path.copyOf()
                        )
                    )
                }
            }
        } finally {
            active.remove(treeId)
        }
    }

    private companion object {
        const val DEFAULT_MAX_DEPTH: Int = 100

        val PATH_ORDER = Comparator<TreeItem> { left, right ->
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
    }
}
