package org.kgit.core.objects

import org.kgit.core.ObjectType

/**
 * A Git blob: an uninterpreted byte sequence.
 *
 * The constructor and [data] both copy the underlying array so that instances stay
 * immutable.
 */
class Blob(data: ByteArray) : GitObject {
    private val content: ByteArray = data.copyOf()

    /** Number of bytes in the blob. */
    val size: Int get() = content.size

    /** Returns a defensive copy of the blob contents. */
    val data: ByteArray get() = content.copyOf()

    override val type: ObjectType
        get() = ObjectType.BLOB

    override fun encode(): ByteArray = content.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is Blob && content.contentEquals(other.content))

    override fun hashCode(): Int = content.contentHashCode()

    override fun toString(): String = "Blob(${content.size} bytes)"
}
