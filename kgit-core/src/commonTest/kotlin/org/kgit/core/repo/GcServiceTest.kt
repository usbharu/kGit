package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.pack.PackIndex
import org.kgit.core.pack.PackWriter
import org.kgit.core.repo.CommitBuilder
import org.kgit.core.repo.Repository
import org.kgit.core.repo.RepositoryLimits
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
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

        val result = runUnderTest { GcService(fixture.repository).gc() }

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

        val first = runUnderTest { service.gc() }
        val packsAfterFirst = fixture.gitStore.list("objects/pack").map { it.name }.sorted()
        assertEquals(first.reachableObjects, first.packedObjects)

        val second = runUnderTest { service.gc() }
        val aggressive = runUnderTest { service.gc(aggressive = true) }

        // All reachable objects are already in the pack written above, so later
        // runs must not write another copy.
        assertEquals(0, second.packedObjects)
        assertEquals(null, second.packPath)
        assertEquals(0, second.removedLoose)
        assertEquals(0, aggressive.packedObjects)
        assertEquals(null, aggressive.packPath)
        assertEquals(0, aggressive.removedLoose)
        assertEquals(first.looseAfter, second.looseAfter)
        assertEquals(first.looseAfter, aggressive.looseAfter)
        assertEquals(
            packsAfterFirst,
            fixture.gitStore.list("objects/pack").map { it.name }.sorted()
        )
        assertTrue(fixture.repository.objectDatabase.has(commit))
        assertEquals(commit, fixture.repository.objectDatabase.readRaw(commit).id)
    }

    @Test
    fun doesNotDuplicateReachableObjectsAlreadyInAnExistingPack() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)

        // Simulate `git gc`: move every reachable object into an existing pack
        // and remove its loose copy.
        val reachable = Reachability(fixture.repository).collectAll()
        val existing = PackWriter(fixture.objects, fixture.gitStore).write(reachable)
        for (id in reachable) {
            fixture.gitStore.delete(ObjectStorageScan.loosePath(id))
        }
        val packsBefore = fixture.gitStore.list("objects/pack").map { it.name }.sorted()

        val result = runUnderTest { GcService(fixture.repository).gc() }

        assertEquals(reachable.size, result.reachableObjects)
        assertEquals(0, result.packedObjects)
        assertEquals(0, result.removedLoose)
        assertEquals(null, result.packPath)
        assertEquals(
            packsBefore,
            fixture.gitStore.list("objects/pack").map { it.name }.sorted()
        )
        assertTrue(fixture.gitStore.isFile(existing.packPath))
        assertTrue(fixture.gitStore.isFile(existing.indexPath))
        for (id in reachable) {
            assertEquals(id, fixture.repository.objectDatabase.readRaw(id).id)
        }
        assertEquals(1, CountObjects(fixture.repository).count().packs)
    }

    @Test
    fun packsOnlyReachableObjectsMissingFromExistingPacks() {
        val fixture = WorktreeFixture()
        val firstTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val first = fixture.commit(firstTree, message = "first")
        fixture.setMain(first)

        val firstReachable = Reachability(fixture.repository).collectAll()
        val existing = PackWriter(fixture.objects, fixture.gitStore).write(firstReachable)

        val secondTree = fixture.tree(listOf(TestFile.text("b.txt", "b\n")))
        val second = fixture.commit(secondTree, listOf(first), message = "second")
        fixture.setMain(second)
        val allReachable = Reachability(fixture.repository).collectAll()
        val missing = allReachable - firstReachable
        assertTrue(missing.isNotEmpty())

        val result = runUnderTest { GcService(fixture.repository).gc() }

        assertEquals(missing.size, result.packedObjects)
        assertEquals(missing.size, result.removedLoose)
        assertNotNull(result.packPath)
        assertTrue(result.packPath != existing.packPath)
        assertTrue(fixture.gitStore.isFile(existing.packPath))
        assertEquals(
            2,
            fixture.gitStore.list("objects/pack").count { it.name.endsWith(".pack") }
        )
        for (id in allReachable) {
            assertEquals(id, fixture.repository.objectDatabase.readRaw(id).id)
        }
        // The new pack contains only objects that were not in the old pack.
        val newIdx = result.packPath!!.replace(".pack", ".idx")
        val newIndex = PackIndex.parse(fixture.gitStore.read(newIdx))
        assertEquals(missing.map { it.name() }.sorted(), newIndex.entries.map { it.id.name() })
    }

    @Test
    fun packsStagedObjectsEvenWhenTheRepositoryHasNoCommits() {
        val fixture = WorktreeFixture()
        val stagedTree = fixture.tree(listOf(TestFile.text("staged.txt", "staged\n")))
        fixture.setIndex(stagedTree)
        val blob = org.kgit.core.objects.Tree.parse(
            fixture.objects.readRaw(stagedTree).data
        ).entries.single().id

        val result = runUnderTest { GcService(fixture.repository).gc() }

        assertEquals(1, result.packedObjects)
        assertEquals(1, result.reachableObjects)
        assertEquals(1, result.removedLoose)
        assertTrue(fixture.repository.objectDatabase.has(blob))
        assertEquals(blob, fixture.repository.indexFile.read().entries.single().objectId)
        assertEquals(null, fixture.repository.headCommitId())
    }

    @Test
    fun pruneNowIsRejectedBeforeAnyRepositoryChange() {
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
        val packsBefore = fixture.gitStore.list("objects/pack").map { it.name }.sorted()
        val before = CountObjects(fixture.repository).count()

        val failure = assertFailsWith<GcPruneNotSupportedException> {
            runUnderTest { GcService(fixture.repository).gc(pruneNow = true) }
        }

        assertTrue("not supported" in failure.message.orEmpty(), failure.message)
        assertTrue("not modified" in failure.message.orEmpty(), failure.message)
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachableLoose)))
        assertTrue(fixture.gitStore.isFile(oldPack.packPath))
        assertTrue(fixture.gitStore.isFile(oldPack.indexPath))
        assertEquals(packsBefore, fixture.gitStore.list("objects/pack").map { it.name }.sorted())
        assertEquals(before, CountObjects(fixture.repository).count())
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
        val result = runUnderTest { GcService(fixture.repository).gc() }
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
            runUnderTest { GcService(repository).gc() }
        }
        assertTrue("kgit.maxPackSizeBytes" in (failure.message ?: ""), failure.message)
        assertFalse(
            gitStore.isDirectory("objects/pack") &&
                gitStore.list("objects/pack").any { it.name.endsWith(".pack") }
        )
    }

    @Test
    fun pruneNowIsRejectedEvenWhenNothingIsReachable() {
        val fixture = WorktreeFixture()
        val unreachable = fixture.objects.insert(
            ObjectType.BLOB,
            "orphan\n".encodeToByteArray()
        )
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachable)))

        assertFailsWith<GcPruneNotSupportedException> {
            runUnderTest { GcService(fixture.repository).gc(pruneNow = true) }
        }

        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(unreachable)))
        assertEquals(unreachable, fixture.objects.readRaw(unreachable).id)
    }

    @Test
    fun emptyRepositoryIsANoOp() {
        val fixture = WorktreeFixture()
        val result = runUnderTest { GcService(fixture.repository).gc() }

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
    fun gcRetainsObjectsReachableOnlyFromOperationStateFiles() {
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

            val result = runUnderTest { GcService(fixture.repository).gc() }

            assertTrue(result.reachableObjects > 0, path)
            assertTrue(fixture.objects.has(rescue), "$path: rescue commit was lost")
            assertEquals(rescue, fixture.objects.readRaw(rescue).id)
            val rescueBlob = org.kgit.core.objects.Tree.parse(
                fixture.objects.readRaw(rescueTree).data
            ).entries.single().id
            assertTrue(fixture.objects.has(rescueBlob), "$path: rescue blob was lost")
        }
    }

    @Test
    fun aRefChangedDuringGcDoesNotCauseNewlyReachableObjectsToBeDeleted() {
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

        val result = runUnderTest { GcService(repository).gc() }

        assertTrue(changed)
        assertTrue(result.packedObjects > 0)
        assertTrue(fixture.objects.has(rescue))
        assertEquals(rescue, fixture.objects.readRaw(rescue).id)
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(rescueTree)))
        assertTrue(fixture.gitStore.isFile(ObjectStorageScan.loosePath(rescue)))
    }

    @Test
    fun reflogExpiryPreservesReflogWhenItsLockIsHeld() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)
        fixture.repository.writeReflog(
            "refs/heads/main",
            ObjectId.ZERO,
            commit,
            fixture.ident,
            "initial"
        )
        val logPath = "logs/refs/heads/main"
        val lockPath = "$logPath.lock"
        val before = fixture.gitStore.read(logPath)
        assertTrue(fixture.gitStore.createNew(lockPath, "other-owner\n".encodeToByteArray()))

        val result = runUnderTest {
            ReflogExpiry(fixture.repository).expire(
                fixture.ident.whenSeconds + 365L * 24 * 60 * 60,
                reachableExpire = "now",
                unreachableExpire = "now",
                refs = listOf("refs/heads/main")
            )
        }

        assertEquals(1, result.expiredEntries)
        assertEquals(0, result.rewrittenReflogs)
        assertTrue(
            result.warnings.any { "lock" in it },
            "expected lock warning, got ${result.warnings}"
        )
        assertContentEquals(before, fixture.gitStore.read(logPath))
        assertEquals(
            "other-owner\n",
            fixture.gitStore.read(lockPath).decodeToString()
        )
    }

    @Test
    fun gcPackFailureLeavesReflogsUnexpired() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(
            listOf(TestFile.text("large.bin", "x".repeat(2_000) + "\n"))
        )
        val commit = fixture.commit(tree)
        fixture.setMain(commit)
        fixture.repository.writeReflog(
            "refs/heads/main",
            ObjectId.ZERO,
            commit,
            fixture.ident,
            "initial"
        )
        fixture.repository.writeReflog(
            "HEAD",
            ObjectId.ZERO,
            commit,
            fixture.ident,
            "initial"
        )
        val mainLog = fixture.gitStore.read("logs/refs/heads/main")
        val headLog = fixture.gitStore.read("logs/HEAD")
        val limited = Repository.open(
            fixture.gitStore,
            fixture.workTree,
            limits = RepositoryLimits(maxPackSizeBytes = 200)
        )
        val future = fixture.ident.whenSeconds + 365L * 24 * 60 * 60

        assertFailsWith<IllegalStateException> {
            runUnderTest { GcService(limited).gc(nowEpochSeconds = future) }
        }

        assertContentEquals(mainLog, fixture.gitStore.read("logs/refs/heads/main"))
        assertContentEquals(headLog, fixture.gitStore.read("logs/HEAD"))

        // The same repository expires its reflogs when packing succeeds, so
        // the preserved logs above are due to the failure ordering.
        val result = runUnderTest {
            GcService(fixture.repository).gc(nowEpochSeconds = future)
        }
        assertTrue(result.expiredReflogEntries > 0)
        assertTrue(result.rewrittenReflogs > 0)
        assertContentEquals(
            ByteArray(0),
            fixture.gitStore.read("logs/refs/heads/main")
        )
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
