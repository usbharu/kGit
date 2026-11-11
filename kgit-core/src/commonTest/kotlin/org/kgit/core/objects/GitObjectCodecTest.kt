package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GitObjectCodecTest {
    @Test
    fun knownBlobHashes() {
        val hello = "hello\n".encodeToByteArray()
        assertEquals(
            "ce013625030ba8dba906f756967f9e9ca394464a",
            GitObjectCodec.hashObject(ObjectType.BLOB, hello).name()
        )
        assertEquals(
            "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391",
            GitObjectCodec.hashObject(ObjectType.BLOB, ByteArray(0)).name()
        )
        assertEquals(
            "ce013625030ba8dba906f756967f9e9ca394464a",
            GitObjectCodec.hashObject(Blob(hello)).name()
        )
    }

    @Test
    fun blobIsDefensivelyCopied() {
        val input = byteArrayOf(1, 2, 3)
        val blob = Blob(input)
        input[0] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), blob.data)

        val output = blob.data
        output[1] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), blob.data)
        assertContentEquals(byteArrayOf(1, 2, 3), blob.encode())
        assertEquals(3, blob.size)
    }

    @Test
    fun decodesEachObjectType() {
        val blobPayload = "content".encodeToByteArray()
        assertIs<Blob>(GitObjectCodec.decode(ObjectType.BLOB, blobPayload))

        val tree = Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "file", ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a"))))
        assertIs<Tree>(GitObjectCodec.decode(ObjectType.TREE, tree.encode()))

        val ident = PersonIdent("A", "a@example.com", 1, 0)
        val commit = Commit(ObjectId.ZERO, emptyList(), ident, ident, "message")
        assertIs<Commit>(GitObjectCodec.decode(ObjectType.COMMIT, commit.encode()))

        val tag = Tag(ObjectId.ZERO, ObjectType.COMMIT, "v1", ident, "message")
        assertIs<Tag>(GitObjectCodec.decode(ObjectType.TAG, tag.encode()))
    }

    @Test
    fun encodeIsThePayload() {
        val blob = Blob("abc".encodeToByteArray())
        assertContentEquals(blob.encode(), GitObjectCodec.encode(blob))
    }

    @Test
    fun readObjectVerifiesTheId() {
        val payload = "hello\n".encodeToByteArray()
        val id = ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a")
        val objectRead = assertIs<Blob>(GitObjectCodec.readObject(id, ObjectType.BLOB, payload))
        assertContentEquals(payload, objectRead.data)

        assertFailsWith<IllegalArgumentException> {
            GitObjectCodec.readObject(ObjectId.ZERO, ObjectType.BLOB, payload)
        }
    }

    @Test
    fun decodingStrictlyRejectsMalformedTreeAndCommit() {
        assertFailsWith<IllegalArgumentException> {
            GitObjectCodec.decode(ObjectType.TREE, "not a tree".encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            GitObjectCodec.decode(ObjectType.COMMIT, "tree nope\n\n".encodeToByteArray())
        }
    }

    @Test
    fun emptyBlobPayloadIsAllowed() {
        val decoded = assertIs<Blob>(GitObjectCodec.decode(ObjectType.BLOB, ByteArray(0)))
        assertTrue(decoded.data.isEmpty())
    }
}
