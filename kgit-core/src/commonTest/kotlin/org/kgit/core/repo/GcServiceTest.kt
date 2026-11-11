package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.pack.PackWriter
import org.kgit.core.repo.CommitBuilder
import org.kgit.core.repo.Repository
import org.kgit.core.repo.RepositoryLimits
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun pruneNowRemovesUnreachableLooseObjectsButKeepsOldPacks() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)

        val unreachableLoose = fixture.objects.insert(
            ObjectType.BLOB,
            "unreachable loose\n".encodeToByteArray()
        )
        val unreachablePacked = fixture.objects.insert(
            ObjectType.BLOB,
            "unreachable packed\n".encodeToByteArray()
        )
        val oldPack = PackWriter(fixture.objects, fixture.gitStore).write(
            listOf(unreachablePacked)
        )
        fixture.gitStore.delete(ObjectStorageScan.loosePath(unreachablePacked))

        val retained = GcService(fixture.repository).gc()
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachableLoose)))
        assertEquals(0, retained.removedUnreachable)

        val pruned = GcService(fixture.repository).gc(pruneNow = true)
        assertEquals(1, pruned.removedUnreachable)
        assertFalse(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachableLoose)))
        assertTrue(fixture.gitStore.isFile(oldPack.packPath))
        assertTrue(fixture.gitStore.isFile(oldPack.indexPath))
        assertEquals(unreachablePacked, fixture.objects.readRaw(unreachablePacked).id)
        assertEquals(commit, fixture.objects.readRaw(commit).id)
    }

    @Test
    fun retainsAnObjectReachableOnlyFromAReflogOldId() {
        val fixture = WorktreeFixture()
        val oldTree = fixture.tree(listOf(TestFile.text("old.txt", "old\n")))
        val oldCommit = fixture.commit(oldTree, message = "old")
        val newTree = fixture.tree(listOf(TestFile.text("new.txt", "new\n")))
        val newCommit = fixture.commit(newTree, message = "new")
        fixture.setMain(newCommit)
        fixture.repository.writeReflog(
            "refs/heads/main",
            oldCommit,
            newCommit,
            fixture.ident,
            "reset: moving to new"
        )

        val reachable = Reachability(fixture.repository).collectAll()
        assertTrue(oldCommit in reachable)
        val result = GcService(fixture.repository).gc()
        assertTrue(result.packedObjects > 0)
        assertEquals(oldCommit, fixture.objects.readRaw(oldCommit).id)
        assertTrue(fixture.objects.has(oldCommit))
    }

    @Test
    fun failsWithAnActionableErrorWhenTheConfiguredPackLimitIsTooSmall() {
        val gitStore = org.kgit.core.fs.MemoryFileStore()
        val workTree = org.kgit.core.fs.MemoryFileStore()
        val repository = Repository.init(
            gitStore,
            workTree,
            limits = RepositoryLimits(maxPackSizeBytes = 200)
        )
        val objects = repository.objectDatabase
        val blob = objects.insert(ObjectType.BLOB, ByteArray(2_000) { (it % 251).toByte() })
        val tree = objects.insert(
            org.kgit.core.objects.Tree(
                listOf(
                    org.kgit.core.objects.TreeEntry(
                        org.kgit.core.objects.FileMode.REGULAR_FILE,
                        "large.bin".encodeToByteArray(),
                        blob
                    )
                )
            )
        )
        val ident = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)
        val commit = CommitBuilder(objects).createCommit(
            tree = tree,
            parents = emptyList(),
            author = ident,
            committer = ident,
            messageBytes = "large\n".encodeToByteArray()
        )
        repository.refDatabase.update("refs/heads/main", commit, ObjectId.ZERO)

        val failure = assertFailsWith<IllegalStateException> {
            GcService(repository).gc()
        }
        assertTrue("kgit.maxPackSizeBytes" in (failure.message ?: ""), failure.message)
        assertFalse(
            gitStore.isDirectory("objects/pack") &&
                gitStore.list("objects/pack").any { it.name.endsWith(".pack") }
        )
    }

    @Test
    fun pruneNowRemovesUnreachableObjectsEvenWhenNothingIsReachable() {
        val fixture = WorktreeFixture()
        val unreachable = fixture.objects.insert(
            ObjectType.BLOB,
            "orphan\n".encodeToByteArray()
        )
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachable)))

        val result = GcService(fixture.repository).gc(pruneNow = true)

        assertEquals(0, result.reachableObjects)
        assertEquals(0, result.packedObjects)
        assertEquals(1, result.removedUnreachable)
        assertEquals(0, result.looseAfter)
        assertFalse(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachable)))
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

    @Test
    fun pruneNowRetainsObjectsReachableOnlyFromOperationStateFiles() {
        for (path in Reachability.OPERATION_STATE_FILES) {
            val fixture = WorktreeFixture()
            val mainTree = fixture.tree(listOf(TestFile.text("main.txt", "main\n")))
            val main = fixture.commit(mainTree, message = "main")
            fixture.initialise(main, mainTree)

            val rescueTree = fixture.tree(
                listOf(TestFile.text("rescue.txt", "rescue\n"))
            )
            val rescue = fixture.commit(rescueTree, message = "rescue")
            fixture.gitStore.write(path, "${rescue.name()}\n".encodeToByteArray())

            val result = GcService(fixture.repository).gc(pruneNow = true)

            assertFalse(result.pruneSkipped, "$path: ${result.warnings}")
            assertEquals(0, result.removedUnreachable, path)
            assertTrue(fixture.objects.has(rescue), "$path: rescue commit was pruned")
            assertEquals(rescue, fixture.objects.readRaw(rescue).id)
            val rescueBlob = org.kgit.core.objects.Tree.parse(
                fixture.objects.readRaw(rescueTree).data
            ).entries.single().id
            assertTrue(fixture.objects.has(rescueBlob), "$path: rescue blob was pruned")
        }
    }

    @Test
    fun aRefChangedDuringGcSkipsPruningInsteadOfDeletingNewlyReachableObjects() {
        val fixture = WorktreeFixture()
        val mainTree = fixture.tree(listOf(TestFile.text("main.txt", "main\n")))
        val main = fixture.commit(mainTree, message = "main")
        fixture.initialise(main, mainTree)

        val rescueTree = fixture.tree(
            listOf(TestFile.text("rescue.txt", "rescue\n"))
        )
        val rescue = fixture.commit(rescueTree, message = "rescue")
        var changed = false
        val git = HookStore(
            fixture.gitStore,
            onWrite = { path ->
                if (!changed &&
                    path.startsWith("objects/pack/") &&
                    path.endsWith(".pack")
                ) {
                    changed = true
                    fixture.repository.refDatabase.update(
                        "refs/heads/main",
                        rescue,
                        main
                    )
                }
            }
        )
        val repository = Repository.open(git, fixture.workTree)

        val result = GcService(repository).gc(pruneNow = true)

        assertTrue(changed)
        assertTrue(result.pruneSkipped)
        assertEquals(0, result.removedUnreachable)
        assertTrue(
            result.warnings.any { it.contains("changed during gc") },
            result.warnings.toString()
        )
        assertTrue(fixture.objects.has(rescue))
        assertEquals(rescue, fixture.objects.readRaw(rescue).id)
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(rescueTree)))
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(rescue)))
    }

    @Test
    fun pruneNowRefusesToRunWhenARepositoryLockIsHeld() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("main.txt", "main\n")))
        val main = fixture.commit(tree, message = "main")
        fixture.initialise(main, tree)
        val unreachable = fixture.objects.insert(
            ObjectType.BLOB,
            "orphan\n".encodeToByteArray()
        )
        assertTrue(fixture.gitStore.createNew("index.lock", ByteArray(0)))

        try {
            val result = GcService(fixture.repository).gc(pruneNow = true)

            assertTrue(result.pruneSkipped)
            assertEquals(0, result.removedUnreachable)
            assertTrue(
                result.warnings.any { it.contains("locks are held") },
                result.warnings.toString()
            )
            assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachable)))
        } finally {
            fixture.gitStore.delete("index.lock")
        }
    }

    private class HookStore(
        private val delegate: FileStore,
        private val onWrite: (String) -> Unit
    ) : FileStore by delegate {
        override fun write(path: String, data: ByteArray, executable: Boolean) {
            delegate.write(path, data, executable)
            onWrite(path)
        }
    }
}
