package org.kgit.core.storage

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.ObjectTooLargeException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.objects.Blob
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.pack.PackBuilder
import org.kgit.core.pack.PackTestData
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib

@MutationTest
class ObjectDatabaseTest {
    private val helloId = ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a")

    @Test
    fun insertRejectsPayloadsAboveTheLimitBeforeWriting() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store, maxObjectSizeBytes = 8)
        val oversized = "123456789".encodeToByteArray()
        val header = "blob ${oversized.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, oversized))

        val failure = assertFailsWith<ObjectTooLargeException> {
            runUnderTest { database.insert(ObjectType.BLOB, oversized) }
        }
        assertTrue("9 bytes" in (failure.message ?: ""))
        assertFalse(
            store.exists("objects/${id.name().substring(0, 2)}/${id.name().substring(2)}"),
            "an oversized insert must not create a loose object"
        )

        val atLimit = "12345678".encodeToByteArray()
        val atLimitId = runUnderTest { database.insert(ObjectType.BLOB, atLimit) }
        assertContentEquals(atLimit, runUnderTest { database.readRaw(atLimitId).data })
    }

    @Test
    fun insertsAndReadsEveryObjectType() {
        val database = ObjectDatabase(MemoryFileStore())

        val blobId = runUnderTest { database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray()) }
        assertEquals(helloId, blobId)
        val blob = runUnderTest { database.read(blobId) } as Blob
        assertContentEquals("hello\n".encodeToByteArray(), blob.data)
        assertEquals(ObjectType.BLOB, runUnderTest { database.readRaw(blobId).type })

        val tree = Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "hello.txt", blobId)))
        val treeId = runUnderTest { database.insert(tree) }
        val readTree = runUnderTest { database.read(treeId) } as Tree
        assertEquals(tree.entries, readTree.entries)

        val commit = Commit(
            tree = treeId,
            parents = emptyList(),
            author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
            committer = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
            message = "initial\n"
        )
        val commitId = runUnderTest { database.insert(commit) }
        val readCommit = runUnderTest { database.read(commitId) } as Commit
        assertEquals(treeId, readCommit.tree)
        assertEquals(commit.message, readCommit.message)

        val tag = Tag(
            objectId = commitId,
            objectType = ObjectType.COMMIT,
            tagName = "v1.0.0",
            tagger = PersonIdent("Alice", "alice@example.com", 1_700_000_100, 540),
            message = "release\n"
        )
        val tagId = runUnderTest { database.insert(tag) }
        val readTag = runUnderTest { database.read(tagId) } as Tag
        assertEquals(commitId, readTag.objectId)
        assertEquals("v1.0.0", readTag.tagName)
    }

    @Test
    fun insertIsIdempotentAndDoesNotRewriteExistingObjects() {
        val store = MemoryFileStore()
        var now = 100L
        val database = ObjectDatabase(store)
        runUnderTest { database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray()) }
        val path = "objects/ce/013625030ba8dba906f756967f9e9ca394464a"
        val modified = store.lastModified(path)

        now = 200L
        val second = runUnderTest { database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray()) }
        assertEquals(helloId, second)
        assertEquals(modified, store.lastModified(path))
    }

    @Test
    fun missingObjectsThrowNoSuchObjectException() {
        val database = ObjectDatabase(MemoryFileStore())
        val missing = ObjectId.fromString("1111111111111111111111111111111111111111")
        assertFailsWith<NoSuchObjectException> { runUnderTest { database.readRaw(missing) } }
        assertFailsWith<NoSuchObjectException> { runUnderTest { database.read(missing) } }
        assertEquals(false, runUnderTest { database.has(missing) })
    }

    @Test
    fun corruptZlibStreamsWithoutAPackedCopyReportTheLooseFailure() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val id = ObjectId.fromString("2222222222222222222222222222222222222222")
        store.write("objects/22/${id.name().substring(2)}", byteArrayOf(1, 2, 3, 4))
        val failure = assertFailsWith<CorruptObjectException> { runUnderTest { database.readRaw(id) } }
        assertTrue("zlib" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun insertReplacesACorruptLooseObject() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val payload = "repair this object\n".encodeToByteArray()
        val id = runUnderTest { database.insert(ObjectType.BLOB, payload) }
        val path = "objects/${id.name().substring(0, 2)}/${id.name().substring(2)}"
        store.write(path, byteArrayOf(1, 2, 3, 4))
        assertFailsWith<CorruptObjectException> { runUnderTest { database.readRaw(id) } }

        assertEquals(id, runUnderTest { database.insert(ObjectType.BLOB, payload) })
        assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
    }

    @Test
    fun insertReplacesACorruptLooseObjectEvenWhenAPackedCopyExists() {
        val store = MemoryFileStore()
        val payload = "packed but damaged loose\n".encodeToByteArray()
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build().writeTo(store)
        store.write("objects/${id.name().substring(0, 2)}/${id.name().substring(2)}", byteArrayOf(1, 2, 3))
        val database = ObjectDatabase(store)
        assertFailsWith<CorruptObjectException> { runUnderTest { database.readRawStrict(id) } }

        assertEquals(id, runUnderTest { database.insert(ObjectType.BLOB, payload) })

        assertContentEquals(payload, runUnderTest { database.readRawStrict(id).data })
    }

    @Test
    fun corruptSizeHeadersAreRejected() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val header = "blob 5\u0000".encodeToByteArray()
        val payload = "abc".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        store.write("objects/${id.name().substring(0, 2)}/${id.name().substring(2)}", Zlib.deflate(header + payload))

        assertFailsWith<CorruptObjectException> { runUnderTest { database.readRaw(id) } }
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
        assertFailsWith<CorruptObjectException> { runUnderTest { database.readRaw(wrongId) } }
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
            runUnderTest { database.readRaw(writeMalformed("widget 3\u0000", "abc".encodeToByteArray())) }
        }
        assertFailsWith<CorruptObjectException> {
            runUnderTest { database.readRaw(writeMalformed("blob 03\u0000", "abc".encodeToByteArray())) }
        }
        assertFailsWith<CorruptObjectException> {
            runUnderTest { database.readRaw(writeMalformed("blob three\u0000", "abc".encodeToByteArray())) }
        }
        assertFailsWith<CorruptObjectException> {
            runUnderTest { database.readRaw(writeMalformed("blobx3\u0000", "abc".encodeToByteArray())) }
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

        val failure = assertFailsWith<CorruptObjectException> {
            runUnderTest { database.readRaw(id) }
        }
        assertTrue(
            "invalid or oversized zlib stream" in (failure.message ?: ""),
            "the bounded inflate must reject the stream before the declared-size check: ${failure.message}"
        )
        // A database with enough room still reads the same bytes.
        val larger = ObjectDatabase(store, maxObjectSizeBytes = payload.size)
        assertContentEquals(payload, runUnderTest { larger.readRaw(id).data })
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

        val failure = assertFailsWith<CorruptObjectException> { runUnderTest { database.readRaw(id) } }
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

        assertFailsWith<CorruptObjectException> { runUnderTest { database.readRaw(id) } }
    }

    @Test
    fun ignoresTrailingBytesForOrdinaryReadsAndRejectsThemForStrictReads() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        val payload = "hello\n".encodeToByteArray()
        val header = "blob ${payload.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        store.write(
            "objects/${id.name().substring(0, 2)}/${id.name().substring(2)}",
            Zlib.deflate(header + payload) + byteArrayOf(0x42, 0x43)
        )

        // Git's object reader stops at the end of the zlib stream and ignores
        // bytes that follow it; fsck reports them as garbage.
        assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
        val failure = assertFailsWith<CorruptObjectException> { runUnderTest { database.readRawStrict(id) } }
        assertTrue("trailing byte" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun maxObjectSizeMustBePositive() {
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectDatabase(MemoryFileStore(), maxObjectSizeBytes = 0) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectDatabase(MemoryFileStore(), maxObjectSizeBytes = -1) }
        }
    }

    @Test
    fun resolveAbbrevFindsUniqueAndAmbiguousMatches() {
        val store = MemoryFileStore()
        val database = ObjectDatabase(store)
        runUnderTest { database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray()) }

        assertEquals(listOf(helloId), runUnderTest { database.resolveAbbrev("ce0136") })
        assertEquals(listOf(helloId), runUnderTest { database.resolveAbbrev("CE0136") })
        assertEquals(listOf(helloId), runUnderTest { database.resolveAbbrev(helloId.name()) })
        assertTrue(runUnderTest { database.resolveAbbrev("ffff") }.isEmpty())

        // Create two loose object files that share a six-character prefix. The
        // abbreviation resolver scans names, so payload validity is irrelevant.
        val first = "abcdef" + "0".repeat(34)
        val second = "abcdef" + "1" + "0".repeat(33)
        store.write("objects/ab/${first.substring(2)}", byteArrayOf(1))
        store.write("objects/ab/${second.substring(2)}", byteArrayOf(2))
        assertEquals(
            listOf(first, second).sorted(),
            runUnderTest { database.resolveAbbrev("abcdef") }.map { it.name() }
        )
    }

    @Test
    fun resolveAbbrevRejectsInvalidPrefixes() {
        val database = ObjectDatabase(MemoryFileStore())
        assertFailsWith<IllegalArgumentException> { runUnderTest { database.resolveAbbrev("abc") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { database.resolveAbbrev("gggg") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { database.resolveAbbrev("1".repeat(41)) } }
    }

    @Test
    fun readsBaseAndDeltaObjectsFromPacks() {
        val store = MemoryFileStore()
        val basePayload = "packed base contents\n".encodeToByteArray()
        val baseId = PackTestData.objectId(ObjectType.BLOB, basePayload)
        val ofsPayload = "packed base contents with more\n".encodeToByteArray()
        val refPayload = "a different packed content\n".encodeToByteArray()
        val builder = PackBuilder()
        val baseOffset = builder.addBase(ObjectType.BLOB, basePayload)
        builder.addOfsDelta(baseOffset, ofsPayload)
        builder.addRefDelta(baseId, refPayload)
        builder.build().writeTo(store)

        val database = ObjectDatabase(store)
        assertTrue(runUnderTest { database.has(baseId) })
        assertTrue(runUnderTest { database.has(PackTestData.objectId(ObjectType.BLOB, ofsPayload)) })
        assertTrue(runUnderTest { database.has(PackTestData.objectId(ObjectType.BLOB, refPayload)) })

        assertContentEquals(basePayload, runUnderTest { database.readRaw(baseId).data })
        assertContentEquals(
            ofsPayload,
            runUnderTest { database.readRaw(PackTestData.objectId(ObjectType.BLOB, ofsPayload)).data }
        )
        assertContentEquals(
            refPayload,
            runUnderTest { database.readRaw(PackTestData.objectId(ObjectType.BLOB, refPayload)).data }
        )
        assertContentEquals(basePayload, (runUnderTest { database.read(baseId) } as Blob).data)

        assertEquals(
            listOf(baseId),
            runUnderTest { database.resolveAbbrev(baseId.name().substring(0, 7)) }
        )
        assertEquals(listOf(baseId), runUnderTest { database.resolveAbbrev(baseId.name()) })
    }

    @Test
    fun corruptLooseObjectsFallBackToValidPackedCopies() {
        val store = MemoryFileStore()
        val payload = "same object\n".encodeToByteArray()
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build().writeTo(store)
        // Git reads the valid packed copy even though the loose file at the same
        // id is damaged. The strict path still reports the loose corruption.
        store.write("objects/${id.name().substring(0, 2)}/${id.name().substring(2)}", byteArrayOf(1, 2, 3))

        val database = ObjectDatabase(store)
        assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
        assertFailsWith<CorruptObjectException> { runUnderTest { database.readRawStrict(id) } }
    }

    @Test
    fun refDeltaBasesCanBeLooseObjects() {
        val store = MemoryFileStore()
        val loosePayload = "loose base for a packed delta\n".encodeToByteArray()
        val looseId = PackTestData.objectId(ObjectType.BLOB, loosePayload)
        val resultPayload = "the delta result\n".encodeToByteArray()
        val resultId = PackTestData.objectId(ObjectType.BLOB, resultPayload)
        PackBuilder().apply {
            addRefDeltaById(looseId, ObjectType.BLOB, loosePayload.size, resultPayload)
        }.build().writeTo(store)

        val database = ObjectDatabase(store)
        // Write the base as a loose object through the normal insert path.
        assertEquals(looseId, runUnderTest { database.insert(ObjectType.BLOB, loosePayload) })
        assertContentEquals(resultPayload, runUnderTest { database.readRaw(resultId).data })
    }

    @Test
    fun packsAppearingAfterConstructionAreDiscoveredOnDemand() {
        val store = MemoryFileStore()
        val firstPayload = "first\n".encodeToByteArray()
        val secondPayload = "second\n".encodeToByteArray()
        val firstId = PackTestData.objectId(ObjectType.BLOB, firstPayload)
        val secondId = PackTestData.objectId(ObjectType.BLOB, secondPayload)
        PackBuilder().apply { addBase(ObjectType.BLOB, firstPayload) }.build().writeTo(store, "pack-a")

        val database = ObjectDatabase(store)
        assertContentEquals(firstPayload, runUnderTest { database.readRaw(firstId).data })
        assertFailsWith<NoSuchObjectException> { runUnderTest { database.readRaw(secondId) } }

        PackBuilder().apply { addBase(ObjectType.BLOB, secondPayload) }.build().writeTo(store, "pack-b")
        assertContentEquals(secondPayload, runUnderTest { database.readRaw(secondId).data })
        assertEquals(2, runUnderTest { database.packRegistry.packCount() })
    }

    @Test
    fun insertWritesLooseObjectsWhenAPackIndexIsUnreadable() {
        val store = MemoryFileStore()
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "damaged pack payload\n".encodeToByteArray())
        }.build()
        store.write("objects/pack/pack-damaged.pack", fixture.pack)
        store.write(
            "objects/pack/pack-damaged.idx",
            fixture.index.copyOfRange(0, fixture.index.size - 8)
        )

        val database = ObjectDatabase(store)
        val payload = "written despite the damaged pack\n".encodeToByteArray()
        val id = runUnderTest { database.insert(ObjectType.BLOB, payload) }

        val name = id.name()
        assertTrue(
            store.isFile("objects/${name.substring(0, 2)}/${name.substring(2)}"),
            "insert did not write a loose copy"
        )
        assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
    }

    @Test
    fun packedObjectsRespectTheConfiguredSizeLimit() {
        val store = MemoryFileStore()
        val payload = ByteArray(100) { it.toByte() }
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build().writeTo(store)

        val database = ObjectDatabase(store, maxObjectSizeBytes = 32)
        assertFailsWith<org.kgit.core.errors.CorruptPackException> { runUnderTest { database.readRaw(id) } }
        val larger = ObjectDatabase(store, maxObjectSizeBytes = payload.size)
        assertContentEquals(payload, runUnderTest { larger.readRaw(id).data })
    }

    @Test
    fun resolvesUncAlternateObjectDirectoriesWithoutCollapsingTheSharePrefix() {
        val primary = RecordingRootedStore("//server/share/repo/.git")
        primary.write(
            "objects/info/alternates",
            "//server/share/shared/objects\n\\\\server\\share\\other\\objects\n"
                .encodeToByteArray()
        )

        val result = runUnderTest { AlternateObjectDirectoryResolver.resolve(primary) }

        assertTrue(result.diagnostics.isEmpty(), result.diagnostics.toString())
        assertEquals(
            listOf(
                "//server/share/repo/.git/objects",
                "//server/share/shared/objects",
                "//server/share/other/objects"
            ),
            primary.openedPaths
        )
        assertEquals(2, result.directories.size)
    }

    @Test
    fun recognizesBackslashUncRootsAsWindowsHostPaths() {
        val primary = RecordingRootedStore("\\\\server\\share\\repo\\.git")
        primary.write(
            "objects/info/alternates",
            "//server/share/shared/objects\n".encodeToByteArray()
        )

        val result = runUnderTest { AlternateObjectDirectoryResolver.resolve(primary) }

        assertTrue(result.diagnostics.isEmpty(), result.diagnostics.toString())
        assertEquals(
            listOf(
                "\\\\server\\share\\repo\\.git/objects",
                "//server/share/shared/objects"
            ),
            primary.openedPaths
        )
    }

    private class RecordingRootedStore(
        override val rootPath: String
    ) : RootedFileStore, FileStore by MemoryFileStore() {
        val openedPaths = ArrayList<String>()
        private val opened = HashMap<String, FileStore>()

        override fun openFileStore(path: String): FileStore? {
            openedPaths.add(path)
            return opened.getOrPut(path) { MemoryFileStore() }
        }
    }
}
