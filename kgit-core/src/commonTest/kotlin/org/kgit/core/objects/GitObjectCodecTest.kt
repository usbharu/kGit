package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class GitObjectCodecTest {
    @Test
    fun knownBlobHashes() {
        val hello = "hello\n".encodeToByteArray()
        assertEquals(
            "ce013625030ba8dba906f756967f9e9ca394464a",
            runUnderTest { GitObjectCodec.hashObject(ObjectType.BLOB, hello).name() }
        )
        assertEquals(
            "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391",
            runUnderTest { GitObjectCodec.hashObject(ObjectType.BLOB, ByteArray(0)).name() }
        )
        val blob = Blob(hello)
        assertEquals(
            "ce013625030ba8dba906f756967f9e9ca394464a",
            runUnderTest { GitObjectCodec.hashObject(blob).name() }
        )
    }

    @Test
    fun blobIsDefensivelyCopied() {
        val input = byteArrayOf(1, 2, 3)
        val blob = runUnderTest { Blob(input) }
        input[0] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), blob.data)

        val output = runUnderTest { blob.data }
        output[1] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), blob.data)
        assertContentEquals(byteArrayOf(1, 2, 3), runUnderTest { blob.encode() })
        assertEquals(3, runUnderTest { blob.size })
    }

    @Test
    fun decodesEachObjectType() {
        val blobPayload = "content".encodeToByteArray()
        assertIs<Blob>(runUnderTest { GitObjectCodec.decode(ObjectType.BLOB, blobPayload) })

        val tree = Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "file", ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a"))))
        val treePayload = tree.encode()
        assertIs<Tree>(runUnderTest { GitObjectCodec.decode(ObjectType.TREE, treePayload) })

        val ident = PersonIdent("A", "a@example.com", 1, 0)
        val commit = Commit(ObjectId.ZERO, emptyList(), ident, ident, "message")
        val commitPayload = commit.encode()
        assertIs<Commit>(runUnderTest { GitObjectCodec.decode(ObjectType.COMMIT, commitPayload) })

        val tag = Tag(ObjectId.ZERO, ObjectType.COMMIT, "v1", ident, "message")
        val tagPayload = tag.encode()
        assertIs<Tag>(runUnderTest { GitObjectCodec.decode(ObjectType.TAG, tagPayload) })
    }

    @Test
    fun encodeIsThePayload() {
        val blob = Blob("abc".encodeToByteArray())
        assertContentEquals(blob.encode(), runUnderTest { GitObjectCodec.encode(blob) })
    }

    @Test
    fun readObjectVerifiesTheId() {
        val payload = "hello\n".encodeToByteArray()
        val id = ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a")
        val objectRead = assertIs<Blob>(runUnderTest { GitObjectCodec.readObject(id, ObjectType.BLOB, payload) })
        assertContentEquals(payload, objectRead.data)

        assertFailsWith<IllegalArgumentException> {
            runUnderTest { GitObjectCodec.readObject(ObjectId.ZERO, ObjectType.BLOB, payload) }
        }
    }

    @Test
    fun decodingStrictlyRejectsMalformedTreeAndCommit() {
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { GitObjectCodec.decode(ObjectType.TREE, "not a tree".encodeToByteArray()) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { GitObjectCodec.decode(ObjectType.COMMIT, "tree nope\n\n".encodeToByteArray()) }
        }
    }

    @Test
    fun emptyBlobPayloadIsAllowed() {
        val decoded = assertIs<Blob>(runUnderTest { GitObjectCodec.decode(ObjectType.BLOB, ByteArray(0)) })
        assertTrue(decoded.data.isEmpty())
    }
}
