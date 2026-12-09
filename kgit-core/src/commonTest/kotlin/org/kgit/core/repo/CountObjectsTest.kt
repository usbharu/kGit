package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.pack.PackBuilder
import org.kgit.core.pack.PackWriter
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class CountObjectsTest {
    @Test
    fun countsLooseObjectsPacksAndPrunePackableObjects() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)
        val unreachable = fixture.objects.insert(
            ObjectType.BLOB,
            "unreachable\n".encodeToByteArray()
        )

        val before = runUnderTest { CountObjects(fixture.repository).count() }
        assertTrue(before.count >= 4)
        assertEquals(0L, before.inPack)
        assertEquals(0, before.packs)
        assertEquals(0L, before.prunePackable)
        assertTrue(before.sizeKiB * 1024 <= before.looseBytes)
        assertTrue((before.sizeKiB + 1) * 1024 > before.looseBytes)

        val writer = PackWriter(fixture.objects, fixture.gitStore)
        val packed = writer.write(
            Reachability(fixture.repository).collectAll().filter { it != unreachable }
        )
        val after = runUnderTest { CountObjects(fixture.repository).count() }

        assertEquals(before.count, after.count)
        assertEquals(packed.objectCount.toLong(), after.inPack)
        assertEquals(1, after.packs)
        assertEquals(packed.objectCount.toLong(), after.prunePackable)
        assertEquals(packed.packSize + packed.indexSize, after.packBytes)
        assertEquals(after.packBytes / 1024, after.sizePackKiB)

        val verbose = runUnderTest { CountObjects.format(after, verbose = true, human = false) }
        assertTrue("count: ${after.count}\n" in verbose, verbose)
        assertTrue("in-pack: ${after.inPack}\n" in verbose, verbose)
        assertTrue("packs: 1\n" in verbose, verbose)
        assertTrue("prune-packable: ${after.prunePackable}\n" in verbose, verbose)

        val human = runUnderTest { CountObjects.format(after, verbose = true, human = true) }
        assertTrue("size-pack: " in human && "KiB" in human, human)
        assertTrue("size-garbage: 0 bytes\n" in human, human)
        val shortHuman = runUnderTest { CountObjects.format(after, human = true) }
        assertTrue(shortHuman.endsWith("\n"))
        assertTrue(shortHuman.contains("KiB") || shortHuman.contains("bytes"))
    }

    @Test
    fun reportsGarbageInLooseAndPackDirectories() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        fixture.setMain(fixture.commit(tree))
        fixture.gitStore.write("objects/ab/not-an-object", ByteArray(1500) { 1 })
        fixture.gitStore.write("objects/pack/junk", ByteArray(1100) { 2 })

        val stats = runUnderTest { CountObjects(fixture.repository).count() }
        assertEquals(2L, stats.garbage)
        assertEquals(2600L, stats.garbageBytes)
        assertEquals(2600L / 1024L, stats.sizeGarbageKiB)
        assertTrue("garbage: 2\n" in runUnderTest { CountObjects.format(stats, verbose = true) })
    }

    @Test
    fun shortFormAlwaysUsesThePluralObjectWord() {
        val one = CountObjectsStats(
            count = 1,
            sizeKiB = 0,
            inPack = 0,
            packs = 0,
            sizePackKiB = 0,
            prunePackable = 0,
            garbage = 0,
            sizeGarbageKiB = 0,
            looseBytes = 10,
            packBytes = 0,
            garbageBytes = 0
        )
        assertEquals("1 objects, 0 kilobytes\n", runUnderTest { CountObjects.format(one) })
    }

    @Test
    fun countsPacksWithArbitraryBaseNamesAndIgnoresMultiPackIndex() {
        val store = MemoryFileStore()
        val repository = Repository.init(store, MemoryFileStore())
        val payload = "custom pack\n".encodeToByteArray()
        repository.objectDatabase.insert(ObjectType.BLOB, payload)
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build().writeTo(store, "custom")
        store.write("objects/pack/multi-pack-index", ByteArray(4))
        val multiPackHash = "0123456789abcdef0123456789abcdef01234567"
        for (extension in listOf("bitmap", "rev", "mtimes")) {
            store.write(
                "objects/pack/multi-pack-index-$multiPackHash.$extension",
                ByteArray(4)
            )
        }

        val stats = runUnderTest { CountObjects(repository).count() }
        assertEquals(1, stats.packs)
        assertEquals(1L, stats.inPack)
        assertEquals(0L, stats.garbage)
    }

    @Test
    fun indexReadsUseTheRepositoryIndexSizeLimit() {
        val gitDir = MemoryFileStore()
        val repository = Repository.init(
            gitDir,
            MemoryFileStore(),
            limits = RepositoryLimits(maxIndexSizeBytes = 16)
        )
        val id = repository.objectDatabase.insert(
            ObjectType.BLOB,
            "limited index\n".encodeToByteArray()
        )
        PackWriter(repository.objectDatabase, gitDir).write(listOf(id))

        assertFailsWith<FileTooLargeException> {
            runUnderTest { CountObjects(repository).count() }
        }
    }

    @Test
    fun humanByteFormattingUsesBinaryUnits() {
        assertEquals("0 bytes", runUnderTest { CountObjects.humanBytes(0) })
        assertEquals("1000 bytes", runUnderTest { CountObjects.humanBytes(1000) })
        assertEquals("1.00 KiB", runUnderTest { CountObjects.humanBytes(1024) })
        assertEquals("1.08 KiB", runUnderTest { CountObjects.humanBytes(1104) })
        assertEquals("1.50 MiB", runUnderTest { CountObjects.humanBytes(1024L * 1024L * 3L / 2L) })
    }
}
