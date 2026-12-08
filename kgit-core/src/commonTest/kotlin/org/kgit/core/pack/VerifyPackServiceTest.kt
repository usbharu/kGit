package org.kgit.core.pack

import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.repo.Repository
import org.kgit.core.repo.RepositoryLimits
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@MutationTest
class VerifyPackServiceTest {
    @Test
    fun verifiesANonDeltaPackAndRendersEntriesAndSummary() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)
        val packed = PackWriter(fixture.objects, fixture.gitStore).write(
            org.kgit.core.repo.Reachability(fixture.repository).collectAll()
        )

        val result = runUnderTest {
            VerifyPackService(fixture.gitStore).verify(packed.indexPath)
        }
        assertEquals(packed.indexPath, result.indexPath)
        assertEquals(packed.packPath, result.packPath)
        assertEquals(packed.objectCount, result.entries.size)
        assertEquals(packed.objectCount, result.nonDeltaCount)
        assertTrue(result.chainLengths.isEmpty())
        assertEquals(packed.packChecksum, result.packChecksum)
        assertTrue(result.entries.all { it.deltaDepth == 0 && it.baseId == null })

        val verbose = runUnderTest { VerifyPackService.render(result, verbose = true) }
        assertTrue("non delta: ${packed.objectCount} objects\n" in verbose, verbose)
        assertTrue(": ok\n" in verbose, verbose)
        assertTrue(verbose.contains(commit.name()), verbose)
        assertTrue(verbose.contains("commit"), verbose)

        val summary = runUnderTest { VerifyPackService.render(result, summaryOnly = true) }
        assertTrue(summary.startsWith("non delta: "), summary)
        assertTrue(": ok" !in summary, summary)
        assertEquals("", runUnderTest { VerifyPackService.render(result) })
    }

    @Test
    fun resolvesDeltaChainsAndReportsDepthAndImmediateBase() {
        val store = MemoryFileStore()
        val base = "base payload\n".encodeToByteArray()
        val firstResult = "base payload with one change\n".encodeToByteArray()
        val secondResult = "base payload with two changes\n".encodeToByteArray()
        val builder = PackBuilder()
        val baseOffset = builder.addBase(ObjectType.BLOB, base)
        val firstOffset = builder.addOfsDelta(baseOffset, firstResult)
        val firstId = PackTestData.objectId(ObjectType.BLOB, firstResult)
        builder.addRefDelta(firstId, secondResult)
        val secondId = PackTestData.objectId(ObjectType.BLOB, secondResult)
        val fixture = builder.build()
        fixture.writeTo(store, "pack-delta")

        val result = runUnderTest { VerifyPackService(store).verify("objects/pack/pack-delta.idx") }
        assertEquals(3, result.entries.size)
        assertEquals(1, result.nonDeltaCount)
        assertEquals(mapOf(1 to 1, 2 to 1), result.chainLengths)

        val first = result.entries.first { it.id == firstId }
        assertEquals(1, first.deltaDepth)
        assertEquals(PackTestData.objectId(ObjectType.BLOB, base), first.baseId)
        assertEquals(firstResult.size.toLong(), first.size)
        assertEquals(ObjectType.BLOB, first.type)
        assertTrue(first.offset > baseOffset)

        val second = result.entries.first { it.id == secondId }
        assertEquals(2, second.deltaDepth)
        assertEquals(firstId, second.baseId)
        assertEquals(secondResult.size.toLong(), second.size)
        assertTrue(second.offset > firstOffset)

        val verbose = runUnderTest { VerifyPackService.render(result, verbose = true) }
        assertTrue(verbose.contains(secondId.name()), verbose)
        assertTrue(verbose.contains(firstId.name()), verbose)
        assertTrue("chain length = 1: 1 object\n" in verbose, verbose)
        assertTrue("chain length = 2: 1 object\n" in verbose, verbose)
    }

    @Test
    fun detectsPackTrailerIndexCrcAndTruncationCorruption() {
        val builder = PackBuilder()
        builder.addBase(ObjectType.BLOB, "one\n".encodeToByteArray())
        builder.addBase(ObjectType.BLOB, "two\n".encodeToByteArray())
        val fixture = builder.build()

        val badTrailerStore = MemoryFileStore()
        val badTrailer = fixture.pack.copyOf()
        badTrailer[badTrailer.size - 1] = (badTrailer[badTrailer.size - 1].toInt() xor 1).toByte()
        badTrailerStore.write("objects/pack/pack-bad.pack", badTrailer)
        badTrailerStore.write("objects/pack/pack-bad.idx", fixture.index)
        assertFailsWith<CorruptPackException> {
            runUnderTest { VerifyPackService(badTrailerStore).verify("objects/pack/pack-bad.idx") }
        }

        val badCrcStore = MemoryFileStore()
        val badCrc = fixture.index.copyOf()
        val crcStart = 8 + 256 * 4 + fixture.entries.size * 20
        badCrc[crcStart] = (badCrc[crcStart].toInt() xor 1).toByte()
        badCrcStore.write("objects/pack/pack-bad.pack", fixture.pack)
        badCrcStore.write(
            "objects/pack/pack-bad.idx",
            PackTestData.resealIndex(badCrc)
        )
        assertFailsWith<CorruptPackException> {
            runUnderTest { VerifyPackService(badCrcStore).verify("objects/pack/pack-bad.idx") }
        }

        val truncatedStore = MemoryFileStore()
        truncatedStore.write("objects/pack/pack-bad.pack", fixture.pack)
        truncatedStore.write(
            "objects/pack/pack-bad.idx",
            fixture.index.copyOfRange(0, fixture.index.size - 8)
        )
        assertFailsWith<CorruptPackException> {
            runUnderTest { VerifyPackService(truncatedStore).verify("objects/pack/pack-bad.idx") }
        }
    }

    @Test
    fun verifiesAnEmptyPackAndAnObjectDatabaseWrittenPack() {
        val store = MemoryFileStore()
        val fixture = WorktreeFixture()
        val empty = PackWriter(fixture.objects, store).write(emptyList())
        val emptyResult = runUnderTest { VerifyPackService(store).verify(empty.indexPath) }
        assertEquals(0, emptyResult.entries.size)
        assertEquals(0, emptyResult.nonDeltaCount)

        val database = ObjectDatabase(store)
        val blob = database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())
        val written = PackWriter(database, store).write(listOf(blob))
        val readBack = runUnderTest { VerifyPackService(store).verify(written.indexPath) }
        assertEquals(1, readBack.entries.size)
        assertEquals(blob, readBack.entries.single().id)

        assertEquals(
            "",
            runUnderTest { VerifyPackService.render(emptyResult, summaryOnly = true) }
        )
        assertEquals(
            "${emptyResult.packPath}: ok\n",
            runUnderTest { VerifyPackService.render(emptyResult, verbose = true) }
        )
    }

    @Test
    fun verifiesDeltaChainsDeeperThanFiftyAndHonoursConfiguredLimits() {
        val store = MemoryFileStore()
        val base = "base\n".encodeToByteArray()
        var payload = base
        val builder = PackBuilder()
        var offset = builder.addBase(ObjectType.BLOB, base)
        repeat(60) {
            payload = (payload.decodeToString() + "more\n").encodeToByteArray()
            offset = builder.addOfsDelta(offset, payload)
        }
        val fixture = builder.build()
        fixture.writeTo(store)
        val deepest = PackTestData.objectId(ObjectType.BLOB, payload)

        val result = runUnderTest { VerifyPackService(store).verify("objects/pack/pack-test.idx") }
        assertEquals(60, result.entries.first { it.id == deepest }.deltaDepth)

        val shallow = VerifyPackService(store, RepositoryLimits(maxDeltaDepth = 50))
        assertFailsWith<CorruptPackException> {
            runUnderTest { shallow.verify("objects/pack/pack-test.idx") }
        }

        val tinyIndex = VerifyPackService(store, RepositoryLimits(maxIndexSizeBytes = 8))
        val indexFailure = assertFailsWith<CorruptPackException> {
            runUnderTest { tinyIndex.verify("objects/pack/pack-test.idx") }
        }
        assertTrue("cannot read pack index" in (indexFailure.message ?: ""), indexFailure.message)
    }

    @Test
    fun repositoryOverloadsApplyTheConfiguredLimits() {
        val store = MemoryFileStore()
        val repository = Repository.init(
            store,
            MemoryFileStore(),
            limits = RepositoryLimits(maxIndexSizeBytes = 16)
        )
        val id = repository.objectDatabase.insert(
            ObjectType.BLOB,
            "repository limits\n".encodeToByteArray()
        )
        val packed = repository.createPackWriter().write(listOf(id))

        assertFailsWith<CorruptPackException> {
            runUnderTest { VerifyPackService(repository).verify(packed.indexPath) }
        }
        assertFailsWith<CorruptPackException> {
            runUnderTest { VerifyPackService.verify(repository, packed.indexPath) }
        }
    }

    @Test
    fun showsThePacksRootedPathWhenOnlyTheIndexBasenameIsGiven() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "rooted\n".encodeToByteArray())
        }.build()
        val delegate = MemoryFileStore()
        delegate.write("pack-rooted.pack", fixture.pack)
        delegate.write("pack-rooted.idx", fixture.index)
        val store = RootedMemoryStore("/tmp/example/.git/objects/pack", delegate)

        val result = runUnderTest { VerifyPackService(store).verify("pack-rooted.idx") }
        assertEquals(
            "/tmp/example/.git/objects/pack/pack-rooted.pack",
            result.packPath
        )
        assertTrue(
            "${result.packPath}: ok\n" in
                runUnderTest { VerifyPackService.render(result, verbose = true) }
        )

        // A caller that already supplies a directory component keeps it verbatim.
        delegate.mkdirs("objects/pack")
        delegate.write("objects/pack/pack-relative.pack", fixture.pack)
        delegate.write("objects/pack/pack-relative.idx", fixture.index)
        val relative = runUnderTest {
            VerifyPackService(store).verify("objects/pack/pack-relative.idx")
        }
        assertEquals("objects/pack/pack-relative.pack", relative.packPath)
    }

    private class RootedMemoryStore(
        override val rootPath: String,
        delegate: FileStore
    ) : FileStore by delegate, RootedFileStore
}
