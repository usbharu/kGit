package org.kgit.core.repo

import org.kgit.core.ObjectType
import org.kgit.core.pack.PackWriter
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

        val before = CountObjects(fixture.repository).count()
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
        val after = CountObjects(fixture.repository).count()

        assertEquals(before.count, after.count)
        assertEquals(packed.objectCount.toLong(), after.inPack)
        assertEquals(1, after.packs)
        assertEquals(packed.objectCount.toLong(), after.prunePackable)
        assertEquals(packed.packSize + packed.indexSize, after.packBytes)
        assertEquals(after.packBytes / 1024, after.sizePackKiB)

        val verbose = CountObjects.format(after, verbose = true, human = false)
        assertTrue("count: ${after.count}\n" in verbose, verbose)
        assertTrue("in-pack: ${after.inPack}\n" in verbose, verbose)
        assertTrue("packs: 1\n" in verbose, verbose)
        assertTrue("prune-packable: ${after.prunePackable}\n" in verbose, verbose)

        val human = CountObjects.format(after, verbose = true, human = true)
        assertTrue("size-pack: " in human && "KiB" in human, human)
        assertTrue("size-garbage: 0 bytes\n" in human, human)
        val shortHuman = CountObjects.format(after, human = true)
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

        val stats = CountObjects(fixture.repository).count()
        assertEquals(2L, stats.garbage)
        assertEquals(2600L, stats.garbageBytes)
        assertEquals(2600L / 1024L, stats.sizeGarbageKiB)
        assertTrue("garbage: 2\n" in CountObjects.format(stats, verbose = true))
    }

    @Test
    fun humanByteFormattingUsesBinaryUnits() {
        assertEquals("0 bytes", CountObjects.humanBytes(0))
        assertEquals("1000 bytes", CountObjects.humanBytes(1000))
        assertEquals("1.00 KiB", CountObjects.humanBytes(1024))
        assertEquals("1.08 KiB", CountObjects.humanBytes(1104))
        assertEquals("1.50 MiB", CountObjects.humanBytes(1024L * 1024L * 3L / 2L))
    }
}
