package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Tag
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GcServiceTest {
    @Test
    fun packsReachableObjectsRemovesTheirLooseCopiesAndKeepsUnreachableOnes() {
        val fixture = WorktreeFixture()
        val firstTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val first = fixture.commit(firstTree, message = "first")
        val secondTree = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a2\n"),
                TestFile.text("dir/b.txt", "b\n")
            )
        )
        val second = fixture.commit(secondTree, listOf(first), message = "second")
        fixture.setMain(second)
        fixture.repository.refDatabase.update("refs/heads/side", first, ObjectId.ZERO)
        val tag = fixture.objects.insert(
            Tag(second, ObjectType.COMMIT, "v1", fixture.ident, "release\n")
        )
        fixture.repository.refDatabase.update("refs/tags/v1", tag, ObjectId.ZERO)

        // Staged-only blob: reachable through the index, never in a commit.
        val stagedTree = fixture.tree(listOf(TestFile.text("staged.txt", "staged\n")))
        fixture.setIndex(stagedTree)
        val stagedBlob = org.kgit.core.objects.Tree.parse(
            fixture.objects.readRaw(stagedTree).data
        ).entries.single().id

        val unreachable = fixture.objects.insert(
            ObjectType.BLOB,
            "unreachable\n".encodeToByteArray()
        )
        val before = CountObjects(fixture.repository).count()
        assertTrue(before.count > before.inPack)
        assertEquals(0L, before.inPack)

        val result = GcService(fixture.repository).gc()

        assertTrue(result.packedObjects > 0)
        assertEquals(result.reachableObjects, result.packedObjects)
        assertNotNull(result.packPath)
        assertNotNull(result.packChecksum)
        val packPath = requireNotNull(result.packPath)
        assertTrue(fixture.gitStore.isFile(packPath))
        assertEquals(2, result.looseAfter)
        assertEquals(before.count.toInt() - 2, result.removedLoose)

        // Every reachable object is readable through the new pack, including the
        // staged-only blob.
        val reachable = Reachability(fixture.repository).collectAll()
        assertTrue(stagedBlob in reachable)
        for (id in reachable) {
            assertTrue(fixture.objects.has(id), "missing packed object ${id.name()}")
            assertEquals(id, fixture.objects.readRaw(id).id)
        }

        // Unreachable objects are deliberately left loose for a future prune.
        val unreachablePath = ObjectStorageScan.loosePath(unreachable)
        assertTrue(fixture.gitStore.isFile(unreachablePath))
        assertEquals(unreachable, fixture.objects.readRaw(unreachable).id)

        // The index and refs were not disturbed.
        assertEquals(second, fixture.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(first, fixture.repository.refDatabase.resolve("refs/heads/side"))
        assertEquals(stagedBlob, fixture.repository.indexFile.read().entries.single().objectId)

        val after = CountObjects(fixture.repository).count()
        assertEquals(2L, after.count)
        assertEquals(result.packedObjects.toLong(), after.inPack)
        assertEquals(1, after.packs)
        assertEquals(0L, after.prunePackable)
    }

    @Test
    fun repeatedGcIsIdempotentAndAggressiveModeIsSafe() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)
        val service = GcService(fixture.repository)

        val first = service.gc()
        val second = service.gc()
        val aggressive = service.gc(aggressive = true)

        assertEquals(first.packChecksum, second.packChecksum)
        assertEquals(0, second.removedLoose)
        assertEquals(0, aggressive.removedLoose)
        assertEquals(first.packedObjects, aggressive.packedObjects)
        assertEquals(first.looseAfter, aggressive.looseAfter)
        assertTrue(fixture.repository.objectDatabase.has(commit))
        assertTrue(fixture.gitStore.isFile(requireNotNull(aggressive.packPath)))
        assertEquals(commit, fixture.repository.objectDatabase.readRaw(commit).id)
    }

    @Test
    fun packsStagedObjectsEvenWhenTheRepositoryHasNoCommits() {
        val fixture = WorktreeFixture()
        val stagedTree = fixture.tree(listOf(TestFile.text("staged.txt", "staged\n")))
        fixture.setIndex(stagedTree)
        val blob = org.kgit.core.objects.Tree.parse(
            fixture.objects.readRaw(stagedTree).data
        ).entries.single().id

        val result = GcService(fixture.repository).gc()

        assertEquals(1, result.packedObjects)
        assertEquals(1, result.reachableObjects)
        assertEquals(1, result.removedLoose)
        assertTrue(fixture.repository.objectDatabase.has(blob))
        assertEquals(blob, fixture.repository.indexFile.read().entries.single().objectId)
        assertEquals(null, fixture.repository.headCommitId())
    }

    @Test
    fun emptyRepositoryIsANoOp() {
        val fixture = WorktreeFixture()
        val result = GcService(fixture.repository).gc()

        assertEquals(0, result.reachableObjects)
        assertEquals(0, result.packedObjects)
        assertEquals(0, result.removedLoose)
        assertEquals(null, result.packPath)
        assertEquals(0, result.looseBefore)
        assertEquals(0, result.looseAfter)
        assertFalse(fixture.gitStore.isDirectory("objects/pack") &&
            fixture.gitStore.list("objects/pack").any { it.name.endsWith(".pack") })
    }
}
