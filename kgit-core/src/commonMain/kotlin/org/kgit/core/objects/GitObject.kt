package org.kgit.core.objects

import org.kgit.core.ObjectType

/**
 * A parsed Git object. [encode] returns the object payload (the bytes after the
 * `<type> <size>\0` header used by the object database).
 */
sealed interface GitObject {
    /** The object's type. */
    val type: ObjectType

    /** Encodes the object payload. */
    fun encode(): ByteArray
}
