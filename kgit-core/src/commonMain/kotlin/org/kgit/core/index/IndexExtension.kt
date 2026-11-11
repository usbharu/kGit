package org.kgit.core.index

/**
 * An optional section of a Git index file following the entries.
 *
 * Git uses a four-byte signature and the raw payload. kGit keeps the payload
 * opaque so round-tripping an index never loses data that a later Git command
 * may understand.
 *
 * Git's contract is that upper-case signatures (`A`-`Z`) are optional: readers
 * may ignore them, so unknown upper-case extensions are preserved
 * byte-for-byte (with `TREE`/`EOIE`/`IEOT`/`UNTR`/`FSMN` dropped when an index
 * is rewritten because Git regenerates them). Lower-case signatures are
 * mandatory; an unknown one must be rejected because ignoring it could change
 * index semantics. Split index (`link`) is the known mandatory extension that
 * kGit does not support and therefore rejects.
 *
 * @property signature the four-character extension signature.
 */
class IndexExtension(signature: String, data: ByteArray) {
    /** The four-character extension signature. */
    val signature: String

    private val payload: ByteArray

    init {
        require(signature.length == 4) {
            "index extension signature must be 4 characters, was ${signature.length}: '$signature'"
        }
        require(signature.all { it.code in 0x20..0x7E }) {
            "index extension signature must be printable ASCII: '$signature'"
        }
        this.signature = signature
        payload = data.copyOf()
    }

    /** Returns a defensive copy of the extension payload. */
    val data: ByteArray get() = payload.copyOf()

    /** Payload length in bytes. */
    val length: Int get() = payload.size

    internal fun dataUnsafe(): ByteArray = payload

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is IndexExtension &&
                signature == other.signature &&
                payload.contentEquals(other.payload))

    override fun hashCode(): Int = 31 * signature.hashCode() + payload.contentHashCode()

    override fun toString(): String = "IndexExtension($signature, $length bytes)"
}
