package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.Sha1

/** Encoding, decoding and hashing of Git objects. */
object GitObjectCodec {
    /** Returns the object payload for [obj]. */
    fun encode(obj: GitObject): ByteArray = obj.encode()

    /**
     * Decodes a raw object payload.
     *
     * @throws IllegalArgumentException if the payload is malformed or does not match
     * the declared [type].
     */
    fun decode(type: ObjectType, payload: ByteArray): GitObject = when (type) {
        ObjectType.BLOB -> Blob(payload)
        ObjectType.TREE -> Tree.parse(payload)
        ObjectType.COMMIT -> Commit.parse(payload)
        ObjectType.TAG -> Tag.parse(payload)
    }

    /**
     * Computes the object id of a payload using Git's loose-object header:
     * `<type> <size>\0<payload>`.
     */
    fun hashObject(type: ObjectType, payload: ByteArray): ObjectId {
        val header = "${type.label} ${payload.size}\u0000".encodeToByteArray()
        return ObjectId(Sha1.digest(header, payload))
    }

    /** Computes the object id of [obj] from its encoded payload. */
    fun hashObject(obj: GitObject): ObjectId = hashObject(obj.type, obj.encode())

    /**
     * Decodes [payload] and verifies that it hashes to [id].
     *
     * @throws IllegalArgumentException if the decoded object's id does not match.
     */
    fun readObject(id: ObjectId, type: ObjectType, payload: ByteArray): GitObject {
        val obj = decode(type, payload)
        val actual = hashObject(type, payload)
        require(actual == id) {
            "object id mismatch: expected $id, computed $actual"
        }
        return obj
    }
}
