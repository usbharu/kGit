package org.kgit.core.storage

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.Blob
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ObjectDatabaseTest {
    private val helloId = ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a")

    @Test
    fun insertsAndReadsEveryObjectType() {
        val database = ObjectDatabase(MemoryFileStore())

        val blobId = database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())
        assertEquals(helloId, blobId)
        val blob = database.read(blobId) as Blob
        assertContentEquals("hello\n".encodeToByteArray(), blob.data)
        assertEquals(ObjectType.BLOB, database.readRaw(blobId).type)

        val tree = Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "hello.txt", blobId)))
        val treeId = database.insert(tree)
        val readTree = database.read(treeId) as Tree
        assertEquals(tree.entries, readTree.entries)

        val commit = Commit(
            tree = treeId,
            parents = emptyList(),
            author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
            committer = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
            message = "initial\n"
        )
        val commitId = database.insert(commit)
        val readCommit = database.read(commitId) as Commit
        assertEquals(treeId, readCommit.tree)
        assertEquals(commit.message, readCommit.message)

        val tag = Tag(
            objectId = commitId,
            objectType = ObjectType.COMMIT,
            tagName = "v1.0.0",
            tagger = PersonIdent("Alice", "alice@example.com", 1_700_000_100, 540),
            message = "release\n"
        )
        val tagId = database.insert(tag)
        val readTag = database.read(tagId) as Tag
        assertEquals(commitId, readTag.objectId)
        assertEquals("v1.0.0", readTag.tagName)
    }

    @Test
    fun insertIsIdempotentAndDoesNotRewriteExistingObjects() {
        val store = MemoryFileStore()
        var now = 100L
        val database = ObjectDatabase(store)
        database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())
        val path = "objects/ce/013625030ba8dba906f756967f9e9ca394464a"
        val modified = store.lastModified(path)

        now = 200L
        val second = database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())
        assertEquals(helloId, second)
        assertEquals(modified, store.lastModified(path))
    }

    @Test
    fun missingObjectsThrowNoSuchObjectException() {
        val database = ObjectDatabase(MemoryFileStore())
        val missing = ObjectId.fromString("1111111111111111111111111111111111111111")
        assertFailsWith<NoSuchObjectException> { database.readRaw(missing) }
        assertFailsWith<NoSuchObjectException> { database.read(missing) }
        assertEquals(false, database.has(missing))
    }

    @Test
    fun corruptZlibStreamsAreRejected() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val id = ObjectId.fromString("2222222222222222222222222222222222222222")
        store.write("objects/22/${id.name().substring(2)}", byteArrayOf(1, 2, 3, 4))
        assertFailsWith<CorruptObjectException> { database.readRaw(id) }
    }

    @Test
    fun corruptSizeHeadersAreRejected() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val header = "blob 5\u0000".encodeToByteArray()
        val payload = "abc".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        store.write("objects/${id.name().substring(0, 2)}/${id.name().substring(2)}", Zlib.deflate(header + payload))

        assertFailsWith<CorruptObjectException> { database.readRaw(id) }
    }

    @Test
    fun hashMismatchesAreRejected() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val payload = "hello\n".encodeToByteArray()
        val header = "blob ${payload.size}\u0000".encodeToByteArray()
        val wrongId = ObjectId.fromString("3333333333333333333333333333333333333333")
        store.write(
            "objects/33/${wrongId.name().substring(2)}",
            Zlib.deflate(header + payload)
        )
        assertFailsWith<CorruptObjectException> { database.readRaw(wrongId) }
    }

    @Test
    fun unknownTypesAndMalformedHeadersAreRejected() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)

        fun writeMalformed(headerText: String, payload: ByteArray): ObjectId {
            val header = headerText.encodeToByteArray()
            val id = ObjectId(Sha1.digest(header, payload))
            store.write(
                "objects/${id.name().substring(0, 2)}/${id.name().substring(2)}",
                Zlib.deflate(header + payload)
            )
            return id
        }

        assertFailsWith<CorruptObjectException> {
            database.readRaw(writeMalformed("widget 3\u0000", "abc".encodeToByteArray()))
        }
        assertFailsWith<CorruptObjectException> {
            database.readRaw(writeMalformed("blob 03\u0000", "abc".encodeToByteArray()))
        }
        assertFailsWith<CorruptObjectException> {
            database.readRaw(writeMalformed("blob three\u0000", "abc".encodeToByteArray()))
        }
        assertFailsWith<CorruptObjectException> {
            database.readRaw(writeMalformed("blobx3\u0000", "abc".encodeToByteArray()))
        }
    }

    @Test
    fun rejectsDecompressionBombsAtTheConfiguredLimit() {
        val store = MemoryFileStore()
        val limit = 64 * 1024
        val database = ObjectDatabase(store, maxObjectSizeBytes = limit)
        val payload = ByteArray(limit * 4)
        val header = "blob ${payload.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        val compressed = Zlib.deflate(header + payload)
        store.write("objects/${id.name().substring(0, 2)}/${id.name().substring(2)}", compressed)
        assertTrue(compressed.size < payload.size / 10, "fixture should be highly compressible")

        assertFailsWith<CorruptObjectException> { database.readRaw(id) }
        // A database with enough room still reads the same bytes.
        val larger = ObjectDatabase(store, maxObjectSizeBytes = payload.size)
        assertContentEquals(payload, larger.readRaw(id).data)
    }

    @Test
    fun rejectsCompressedFilesAboveTheBoundedReadLimit() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store, maxObjectSizeBytes = 1)
        val id = ObjectId.fromString("4444444444444444444444444444444444444444")
        // maxObjectSizeBytes = 1 allows 1 + 64 KiB of compressed input. Write a
        // larger file that is not a valid zlib stream; the bounded read must
        // reject it before any attempt to inflate or allocate a full buffer.
        val oversized = ByteArray(200_000) { ((it * 31 + 7) and 0xFF).toByte() }
        store.write("objects/44/${id.name().substring(2)}", oversized)

        val failure = assertFailsWith<CorruptObjectException> { database.readRaw(id) }
        assertTrue("too large" in (failure.message ?: ""))
    }

    @Test
    fun rejectsDeclaredSizesAboveTheConfiguredLimit() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store, maxObjectSizeBytes = 16)
        val payload = "abc".encodeToByteArray()
        val header = "blob 100\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        store.write(
            "objects/${id.name().substring(0, 2)}/${id.name().substring(2)}",
            Zlib.deflate(header + payload)
        )

        assertFailsWith<CorruptObjectException> { database.readRaw(id) }
    }

    @Test
    fun rejectsTrailingBytesAfterTheZlibStream() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val payload = "hello\n".encodeToByteArray()
        val header = "blob ${payload.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        store.write(
            "objects/${id.name().substring(0, 2)}/${id.name().substring(2)}",
            Zlib.deflate(header + payload) + byteArrayOf(0x42)
        )

        assertFailsWith<CorruptObjectException> { database.readRaw(id) }
    }

    @Test
    fun maxObjectSizeMustBePositive() {
        assertFailsWith<IllegalArgumentException> {
            ObjectDatabase(MemoryFileStore(), maxObjectSizeBytes = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            ObjectDatabase(MemoryFileStore(), maxObjectSizeBytes = -1)
        }
    }

    @Test
    fun resolveAbbrevFindsUniqueAndAmbiguousMatches() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())

        assertEquals(listOf(helloId), database.resolveAbbrev("ce0136"))
        assertEquals(listOf(helloId), database.resolveAbbrev("CE0136"))
        assertEquals(listOf(helloId), database.resolveAbbrev(helloId.name()))
        assertTrue(database.resolveAbbrev("ffff").isEmpty())

        // Create two loose object files that share a six-character prefix. The
        // abbreviation resolver scans names, so payload validity is irrelevant.
        val first = "abcdef" + "0".repeat(34)
        val second = "abcdef" + "1" + "0".repeat(33)
        store.write("objects/ab/${first.substring(2)}", byteArrayOf(1))
        store.write("objects/ab/${second.substring(2)}", byteArrayOf(2))
        assertEquals(
            listOf(first, second).sorted(),
            database.resolveAbbrev("abcdef").map { it.name() }
        )
    }

    @Test
    fun resolveAbbrevRejectsInvalidPrefixes() {
        val database = ObjectDatabase(MemoryFileStore())
        assertFailsWith<IllegalArgumentException> { database.resolveAbbrev("abc") }
        assertFailsWith<IllegalArgumentException> { database.resolveAbbrev("gggg") }
        assertFailsWith<IllegalArgumentException> { database.resolveAbbrev("1".repeat(41)) }
    }
}
