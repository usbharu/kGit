package org.kgit.core.storage

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.GitObject

/**
 * A raw, still-encoded Git object: its id, type, and payload (the bytes after
 * the `<type> <size>\0` header).
 */
class RawObject(val id: ObjectId, val type: ObjectType, data: ByteArray) {
    /** Defensive copy of the object payload. */
    val data: ByteArray = data.copyOf()
}

/** Read access to a Git object database. */
interface ObjectReader {
    /** Returns true when [id] is present. */
    fun has(id: ObjectId): Boolean

    /** Reads and decodes [id]. */
    fun read(id: ObjectId): GitObject

    /** Reads [id] without decoding its payload. */
    fun readRaw(id: ObjectId): RawObject

    /**
     * Returns every object id whose hexadecimal name starts with [prefix].
     * The result is sorted and contains no duplicates.
     */
    fun resolveAbbrev(prefix: String): List<ObjectId>
}

/** Write access to a Git object database. */
interface ObjectInserter {
    /** Inserts [obj], returning its id. Inserting the same object twice is a no-op. */
    fun insert(obj: GitObject): ObjectId

    /** Inserts a payload of [type], returning its id. */
    fun insert(type: ObjectType, data: ByteArray): ObjectId

    /** Flushes pending writes. The loose object backend writes immediately. */
    fun flush()
}
