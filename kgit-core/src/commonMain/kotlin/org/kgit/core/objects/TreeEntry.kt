package org.kgit.core.objects

import org.kgit.core.ObjectId

/**
 * One entry in a Git tree object.
 *
 * Git stores entry names as arbitrary bytes, not necessarily valid UTF-8, so the
 * canonical representation is [nameBytes]. [name] is a lenient UTF-8 decoding for
 * display and convenience only; re-encoding [name] must never be used to recover
 * the original object bytes.
 *
 * Instances are immutable snapshots: constructor input and [nameBytes] are both
 * copied, so mutating either array cannot change validation, ordering, equality
 * or serialization.
 *
 * @property mode the entry's file mode.
 * @property nameBytes the raw entry name bytes, as a defensive copy. It must be
 * non-empty and must not contain `/` or NUL. Git itself also accepts `.`, `..`
 * and `.git` as raw tree entry names; they are not rejected here because tree
 * objects are a storage format, not a path validation layer.
 * @property id the object id of the referenced blob, tree or commit.
 */
class TreeEntry(
    val mode: FileMode,
    nameBytes: ByteArray,
    val id: ObjectId
) {
    /** Immutable backing array; never exposed outside this module. */
    private val nameStorage: ByteArray = nameBytes.copyOf()

    /** Returns a defensive copy of the raw entry name. */
    val nameBytes: ByteArray get() = nameStorage.copyOf()

    /** Same-module accessor for ordering, serialization and equality hot paths. */
    internal val immutableNameBytes: ByteArray get() = nameStorage

    /** Lenient UTF-8 decoding of [nameBytes] for display. */
    val name: String get() = nameStorage.decodeToString()

    init {
        require(nameStorage.isNotEmpty()) { "tree entry name must not be empty" }
        require(nameStorage.none { it == '/'.code.toByte() }) {
            "tree entry name must not contain '/': ${nameStorage.decodeToString()}"
        }
        require(nameStorage.none { it == 0.toByte() }) {
            "tree entry name must not contain NUL: ${nameStorage.decodeToString()}"
        }
    }

    /** Creates an entry from a UTF-8 [name]. */
    constructor(mode: FileMode, name: String, id: ObjectId) :
        this(mode, name.encodeToByteArray(), id)

    internal fun sortKey(): ByteArray {
        if (!mode.isTree) return nameStorage
        return nameStorage + byteArrayOf('/'.code.toByte())
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is TreeEntry &&
                mode == other.mode &&
                id == other.id &&
                nameStorage.contentEquals(other.nameStorage)
            )

    override fun hashCode(): Int {
        var result = mode.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + nameStorage.contentHashCode()
        return result
    }

    override fun toString(): String = "TreeEntry(mode=$mode, name=$name, id=$id)"
}
