package org.kgit.core.index

import org.kgit.core.ObjectId
import org.kgit.core.objects.FileMode

/**
 * One entry in a Git index (dircache).
 *
 * Paths are stored as raw bytes because Git does not define their encoding.
 * [path] is a lenient UTF-8 decoding for display and convenience APIs; the raw
 * bytes remain the source of truth and are used for ordering and equality.
 *
 * @property objectId the blob or gitlink object id.
 * @property mode the Git file mode. Tree modes are not valid in an index.
 * @property stage the merge stage, 0 for a normal entry or 1..3 for conflicts.
 * @property ctimeSeconds inode change time seconds component.
 * @property ctimeNanos inode change time nanoseconds component.
 * @property mtimeSeconds modification time seconds component.
 * @property mtimeNanos modification time nanoseconds component.
 * @property dev device number.
 * @property ino inode number.
 * @property uid owner id.
 * @property gid group id.
 * @property size file size in bytes, stored as an unsigned 32-bit value.
 * @property assumeValid the `assume-valid` flag (skip stat/content checks).
 * @property skipWorktree the sparse-checkout `skip-worktree` flag (index v3).
 * @property intentToAdd the `git add -N` intent-to-add flag (index v3).
 */
class DirCacheEntry(
    pathBytes: ByteArray,
    val objectId: ObjectId,
    val mode: FileMode,
    val stage: Int = 0,
    val ctimeSeconds: Int = 0,
    val ctimeNanos: Int = 0,
    val mtimeSeconds: Int = 0,
    val mtimeNanos: Int = 0,
    val dev: Int = 0,
    val ino: Int = 0,
    val uid: Int = 0,
    val gid: Int = 0,
    val size: Long = 0L,
    val assumeValid: Boolean = false,
    val skipWorktree: Boolean = false,
    val intentToAdd: Boolean = false
) {
    private val rawPath: ByteArray = pathBytes.copyOf()

    init {
        validatePath(rawPath)
        require(stage in 0..3) { "index stage must be in 0..3, was $stage" }
        require(!mode.isTree) { "tree mode ${mode} is not valid in an index entry" }
        require(size in 0..MAX_SIZE) {
            "index entry size must fit in an unsigned 32-bit value, was $size"
        }
    }

    /** Creates an entry from a UTF-8 path. */
    constructor(
        path: String,
        objectId: ObjectId,
        mode: FileMode,
        stage: Int = 0,
        ctimeSeconds: Int = 0,
        ctimeNanos: Int = 0,
        mtimeSeconds: Int = 0,
        mtimeNanos: Int = 0,
        dev: Int = 0,
        ino: Int = 0,
        uid: Int = 0,
        gid: Int = 0,
        size: Long = 0L,
        assumeValid: Boolean = false,
        skipWorktree: Boolean = false,
        intentToAdd: Boolean = false
    ) : this(
        path.encodeToByteArray(),
        objectId,
        mode,
        stage,
        ctimeSeconds,
        ctimeNanos,
        mtimeSeconds,
        mtimeNanos,
        dev,
        ino,
        uid,
        gid,
        size,
        assumeValid,
        skipWorktree,
        intentToAdd
    )

    /** Returns a defensive copy of the raw path bytes. */
    val pathBytes: ByteArray get() = rawPath.copyOf()

    /** Lenient UTF-8 rendering of the path for display. */
    val path: String get() = rawPath.decodeToString()

    internal fun rawPathBytes(): ByteArray = rawPath

    /** Returns a copy with a new object id. */
    fun withObjectId(objectId: ObjectId): DirCacheEntry = copy(objectId = objectId)

    /**
     * Returns a copy with [mtimeMillis] converted to Git's seconds/nanoseconds
     * representation and the low 32 bits of [size].
     */
    fun withStat(mtimeMillis: Long, size: Long): DirCacheEntry {
        val seconds = floorDiv(mtimeMillis, 1_000L)
        val nanos = (mtimeMillis - seconds * 1_000L) * 1_000_000L
        return copy(
            mtimeSeconds = seconds.toInt(),
            mtimeNanos = nanos.toInt(),
            size = size
        )
    }

    /** Returns a copy with a new mode. */
    fun withMode(mode: FileMode): DirCacheEntry = copy(mode = mode)

    /**
     * Returns a copy with the index-only flags replaced.
     *
     * Every flag defaults to its current value, so callers can preserve one
     * flag while changing another.
     */
    fun withFlags(
        assumeValid: Boolean = this.assumeValid,
        skipWorktree: Boolean = this.skipWorktree,
        intentToAdd: Boolean = this.intentToAdd
    ): DirCacheEntry = copy(
        assumeValid = assumeValid,
        skipWorktree = skipWorktree,
        intentToAdd = intentToAdd
    )

    private fun copy(
        objectId: ObjectId = this.objectId,
        mode: FileMode = this.mode,
        mtimeSeconds: Int = this.mtimeSeconds,
        mtimeNanos: Int = this.mtimeNanos,
        size: Long = this.size,
        assumeValid: Boolean = this.assumeValid,
        skipWorktree: Boolean = this.skipWorktree,
        intentToAdd: Boolean = this.intentToAdd
    ): DirCacheEntry = DirCacheEntry(
        pathBytes = rawPath,
        objectId = objectId,
        mode = mode,
        stage = stage,
        ctimeSeconds = ctimeSeconds,
        ctimeNanos = ctimeNanos,
        mtimeSeconds = mtimeSeconds,
        mtimeNanos = mtimeNanos,
        dev = dev,
        ino = ino,
        uid = uid,
        gid = gid,
        size = size,
        assumeValid = assumeValid,
        skipWorktree = skipWorktree,
        intentToAdd = intentToAdd
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DirCacheEntry) return false
        return stage == other.stage &&
            ctimeSeconds == other.ctimeSeconds &&
            ctimeNanos == other.ctimeNanos &&
            mtimeSeconds == other.mtimeSeconds &&
            mtimeNanos == other.mtimeNanos &&
            dev == other.dev &&
            ino == other.ino &&
            uid == other.uid &&
            gid == other.gid &&
            size == other.size &&
            assumeValid == other.assumeValid &&
            skipWorktree == other.skipWorktree &&
            intentToAdd == other.intentToAdd &&
            mode == other.mode &&
            objectId == other.objectId &&
            rawPath.contentEquals(other.rawPath)
    }

    override fun hashCode(): Int {
        var result = rawPath.contentHashCode()
        result = 31 * result + objectId.hashCode()
        result = 31 * result + mode.hashCode()
        result = 31 * result + stage
        result = 31 * result + ctimeSeconds
        result = 31 * result + ctimeNanos
        result = 31 * result + mtimeSeconds
        result = 31 * result + mtimeNanos
        result = 31 * result + dev
        result = 31 * result + ino
        result = 31 * result + uid
        result = 31 * result + gid
        result = 31 * result + size.hashCode()
        result = 31 * result + assumeValid.hashCode()
        result = 31 * result + skipWorktree.hashCode()
        result = 31 * result + intentToAdd.hashCode()
        return result
    }

    override fun toString(): String =
        "${mode.toString().padStart(6, '0')} ${objectId.name()} $stage\t$path"

    companion object {
        /** Largest value representable by the index's 32-bit size field. */
        const val MAX_SIZE: Long = 0xFFFF_FFFFL

        private fun floorDiv(value: Long, divisor: Long): Long {
            val quotient = value / divisor
            return if (value < 0 && quotient * divisor != value) quotient - 1 else quotient
        }

        private fun validatePath(path: ByteArray) {
            require(path.isNotEmpty()) { "index path must not be empty" }
            require(path.none { it == 0.toByte() }) { "index path must not contain NUL" }
            require(path[0] != '/'.code.toByte()) { "index path must not be absolute" }

            var start = 0
            var index = 0
            while (index <= path.size) {
                if (index == path.size || path[index] == '/'.code.toByte()) {
                    val length = index - start
                    require(length > 0) {
                        "index path must not contain empty components: " +
                            path.decodeToString()
                    }
                    if (length == 1 && path[start] == '.'.code.toByte()) {
                        throw IllegalArgumentException(
                            "index path must not contain a '.' component: ${path.decodeToString()}"
                        )
                    }
                    if (length == 2 &&
                        path[start] == '.'.code.toByte() &&
                        path[start + 1] == '.'.code.toByte()
                    ) {
                        throw IllegalArgumentException(
                            "index path must not contain a '..' component: ${path.decodeToString()}"
                        )
                    }
                    start = index + 1
                }
                index++
            }
        }
    }
}
