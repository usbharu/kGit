package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder

/**
 * A Git tree object: a sorted list of [TreeEntry] values.
 *
 * Entries are sorted using Git's tree ordering rule: names are compared as raw
 * bytes, and a directory is compared as if its name had a trailing `/`. Duplicate
 * names are rejected because they make the object ambiguous.
 *
 * The constructor sorts entries defensively; [entries] is always canonical. Entry
 * names are stored as raw bytes because Git allows non-UTF-8 names; [TreeEntry.name]
 * is only a lenient display decoding.
 */
class Tree(entries: List<TreeEntry>) : GitObject {
    /** Canonically sorted entries. */
    val entries: List<TreeEntry>

    init {
        val sorted = entries.sortedWith(TREE_ENTRY_ORDER)
        // Names, not sort keys, must be unique. A file and a tree can share a
        // name (their sort keys differ by the trailing slash), so duplicates
        // are not necessarily adjacent after sorting.
        val seen = HashSet<String>(sorted.size)
        for (entry in sorted) {
            require(seen.add(rawNameKey(entry.immutableNameBytes))) {
                "duplicate tree entry name: ${entry.name}"
            }
        }
        this.entries = sorted
    }

    override val type: ObjectType
        get() = ObjectType.TREE

    override fun encode(): ByteArray {
        val builder = ByteArrayBuilder(entries.size * 32)
        for (entry in entries) {
            builder.writeAscii(entry.mode.toString())
            builder.writeByte(' '.code)
            builder.write(entry.immutableNameBytes)
            builder.writeByte(0)
            builder.write(entry.id.toByteArray())
        }
        return builder.toByteArray()
    }

    override fun toString(): String =
        "Tree(entries=${entries.size}, ${entries.joinToString { "${it.mode} ${it.name}" }})"

    companion object {
        /** Parses a raw tree payload, rejecting malformed and non-canonical data. */
        fun parse(payload: ByteArray): Tree {
            val entries = ArrayList<TreeEntry>()
            var position = 0
            while (position < payload.size) {
                val space = indexOf(payload, ' '.code.toByte(), position)
                if (space < 0) throw IllegalArgumentException("tree entry is missing its mode separator")
                val modeText = ascii(payload, position, space)
                val mode = FileMode.parse(modeText)

                val nameStart = space + 1
                val nul = indexOf(payload, 0.toByte(), nameStart)
                if (nul < 0) throw IllegalArgumentException("tree entry name is not NUL-terminated")
                if (nul == nameStart) throw IllegalArgumentException("tree entry name must not be empty")
                val nameBytes = payload.copyOfRange(nameStart, nul)

                val idStart = nul + 1
                if (idStart + ObjectId.RAW_BYTES > payload.size) {
                    throw IllegalArgumentException(
                        "truncated object id in tree entry '${nameBytes.decodeToString()}'"
                    )
                }
                val id = ObjectId.fromRaw(payload.copyOfRange(idStart, idStart + ObjectId.RAW_BYTES))
                entries.add(TreeEntry(mode, nameBytes, id))
                position = idStart + ObjectId.RAW_BYTES
            }

            var index = 1
            while (index < entries.size) {
                val order = TREE_ENTRY_ORDER.compare(entries[index - 1], entries[index])
                if (order >= 0) {
                    throw IllegalArgumentException(
                        "tree entries are not in canonical order: " +
                            "'${entries[index - 1].name}' before '${entries[index].name}'"
                    )
                }
                index++
            }
            return Tree(entries)
        }

        private fun indexOf(data: ByteArray, value: Byte, start: Int): Int {
            var index = start
            while (index < data.size) {
                if (data[index] == value) return index
                index++
            }
            return -1
        }

        private fun ascii(data: ByteArray, start: Int, end: Int): String {
            val chars = CharArray(end - start)
            var index = start
            var out = 0
            while (index < end) {
                val value = data[index].toInt() and 0xFF
                if (value >= 0x80) throw IllegalArgumentException("non-ASCII file mode in tree entry")
                chars[out++] = value.toChar()
                index++
            }
            return chars.concatToString()
        }

        /**
         * Lossless map from raw name bytes to a set key. `decodeToString()` is
         * unsuitable because distinct invalid UTF-8 byte sequences can decode
         * to the same replacement-character string.
         */
        private fun rawNameKey(bytes: ByteArray): String {
            val chars = CharArray(bytes.size)
            for (index in bytes.indices) {
                chars[index] = (bytes[index].toInt() and 0xFF).toChar()
            }
            return chars.concatToString()
        }
    }
}

/**
 * Git's canonical tree entry ordering. Directories are compared as `name + "/"`.
 * Comparisons are unsigned byte-wise over UTF-8.
 */
internal object TreeEntryOrder : Comparator<TreeEntry> {
    override fun compare(a: TreeEntry, b: TreeEntry): Int {
        val first = a.sortKey()
        val second = b.sortKey()
        val common = minOf(first.size, second.size)
        var index = 0
        while (index < common) {
            val left = first[index].toInt() and 0xFF
            val right = second[index].toInt() and 0xFF
            if (left != right) return left - right
            index++
        }
        return first.size - second.size
    }
}

internal val TREE_ENTRY_ORDER: Comparator<TreeEntry> = TreeEntryOrder
