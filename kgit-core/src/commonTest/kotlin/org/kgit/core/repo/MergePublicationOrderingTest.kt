package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

/** Merge publication must be ordered around ref locks and merge-state files. */
@MutationTest
class MergePublicationOrderingTest {
    private class Fixture {
        val base = WorktreeFixture()
    }

    private class HookStore(
        private val delegate: FileStore,
        var failMove: ((String, String) -> Boolean)? = null,
        var failWrite: ((String) -> Boolean)? = null
    ) : FileStore by delegate {
        override fun write(path: String, data: ByteArray, executable: Boolean) {
            if (failWrite?.invoke(path) == true) {
                throw IllegalStateException("injected write failure: $path")
            }
            delegate.write(path, data, executable)
        }

        override fun move(from: String, to: String) {
            if (failMove?.invoke(from, to) == true) {
                throw IllegalStateException("injected move failure: $from -> $to")
            }
            delegate.move(from, to)
        }
    }

    private fun diverged(fixture: Fixture): Triple<ObjectId, ObjectId, ObjectId> {
        val base = fixture.base
        val baseTree = base.tree(listOf(TestFile.text("f.txt", "base\n")))
        val baseCommit = base.commit(baseTree, message = "base")
        val oursTree = base.tree(listOf(TestFile.text("f.txt", "ours\n")))
        val ours = base.commit(oursTree, listOf(baseCommit), "ours")
        val sideTree = base.tree(
            listOf(
                TestFile.text("f.txt", "base\n"),
                TestFile.text("g.txt", "side\n")
            )
        )
        val side = base.commit(sideTree, listOf(baseCommit), "side")
        base.initialise(ours, oursTree)
        base.setBranch("side", side)
        return Triple(baseCommit, ours, side)
    }

    private fun conflicting(fixture: Fixture): Triple<ObjectId, ObjectId, ObjectId> {
        val base = fixture.base
        val baseTree = base.tree(listOf(TestFile.text("f.txt", "a\nb\nc\n")))
        val baseCommit = base.commit(baseTree, message = "base")
        val oursTree = base.tree(listOf(TestFile.text("f.txt", "a\nOURS\nc\n")))
        val ours = base.commit(oursTree, listOf(baseCommit), "ours")
        val sideTree = base.tree(listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n")))
        val side = base.commit(sideTree, listOf(baseCommit), "side")
        base.initialise(ours, oursTree)
        base.setBranch("side", side)
        return Triple(baseCommit, ours, side)
    }

    private fun merge(
        repository: Repository,
        fixture: Fixture,
        target: ObjectId,
        commit: Boolean = true
    ): MergeResult = MergeService(repository).merge(
        target = target,
        author = fixture.base.ident,
        committer = fixture.base.ident,
        message = "Merge branch 'side'\n",
        targetArg = "side",
        targetLabel = "side",
        commit = commit
    )

    private fun assertOursState(
        fixture: Fixture,
        ours: ObjectId,
        content: String = "ours\n",
        expectOrigHead: Boolean = true
    ) {
        val base = fixture.base
        assertEquals(ours, base.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(ours, base.headId())
        assertEquals(content, base.read("f.txt"))
        assertFalse(base.exists("g.txt"))
        assertEquals(
            base.objects.insert(ObjectType.BLOB, content.encodeToByteArray()),
            base.indexEntry("f.txt")!!.objectId
        )
        assertTrue(base.repository.indexFile.read().entries.none { it.stage != 0 })
        for (path in listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE")) {
            assertFalse(base.gitStore.isFile(path), path)
        }
        if (expectOrigHead) {
            assertEquals(
                ours,
                ObjectId.fromString(
                    base.gitStore.read("ORIG_HEAD").decodeToString().trim()
                )
            )
        } else {
            assertFalse(base.gitStore.isFile("ORIG_HEAD"))
        }
    }

    @Test
    fun aFastForwardWithAnExistingBranchLockDoesNotUpdateTheWorktree() {
        val fixture = Fixture()
        val base = fixture.base
        val baseTree = base.tree(listOf(TestFile.text("a.txt", "base\n")))
        val baseCommit = base.commit(baseTree, message = "base")
        base.initialise(baseCommit, baseTree)
        val sideTree = base.tree(
            listOf(
                TestFile.text("a.txt", "base\n"),
                TestFile.text("side.txt", "side\n")
            )
        )
        val side = base.commit(sideTree, listOf(baseCommit), "side")
        base.setBranch("side", side)
        assertTrue(base.gitStore.createNew("refs/heads/main.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest { merge(base.repository, fixture, side) }
        }

        assertEquals(baseCommit, base.headId())
        assertEquals("base\n", base.read("a.txt"))
        assertFalse(base.exists("side.txt"))
        assertEquals(
            listOf("a.txt"),
            base.repository.indexFile.read().entries.map { it.path }
        )
        assertEquals(
            baseCommit,
            ObjectId.fromString(base.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
        base.gitStore.delete("refs/heads/main.lock")
    }

    @Test
    fun aFastForwardPublishFailureRestoresTheExactPreMergeIndexAndWorktree() {
        val fixture = Fixture()
        val base = fixture.base
        val baseTree = base.tree(listOf(TestFile.text("a.txt", "base\n")))
        val baseCommit = base.commit(baseTree, message = "base")
        base.initialise(baseCommit, baseTree)
        val sideTree = base.tree(
            listOf(
                TestFile.text("a.txt", "base\n"),
                TestFile.text("side.txt", "side\n")
            )
        )
        val side = base.commit(sideTree, listOf(baseCommit), "side")
        base.setBranch("side", side)
        val beforeIndex = base.gitStore.read("index")
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to ->
                from == "refs/heads/main.lock" && to == "refs/heads/main"
            }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<RefUpdateException> {
            runUnderTest { merge(repository, fixture, side) }
        }

        assertContentEquals(beforeIndex, base.gitStore.read("index"))
        assertEquals(baseCommit, base.headId())
        assertEquals("base\n", base.read("a.txt"))
        assertFalse(base.exists("side.txt"))
        assertTrue(base.repository.indexFile.read().entries.none { it.stage != 0 })
        assertFalse(git.isFile("refs/heads/main.lock"))
        assertEquals(
            baseCommit,
            ObjectId.fromString(git.read("ORIG_HEAD").decodeToString().trim())
        )
    }

    @Test
    fun aCompletedMergePublishFailureRestoresThePreMergeTreeIndexAndHead() {
        val fixture = Fixture()
        val (_, ours, side) = diverged(fixture)
        val beforeIndex = fixture.base.gitStore.read("index")
        val beforeF = fixture.base.read("f.txt")
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to ->
                from == "refs/heads/main.lock" && to == "refs/heads/main"
            }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        val failure = assertFailsWith<RefUpdateException> {
            runUnderTest { merge(repository, fixture, side) }
        }
        assertTrue(failure.message!!.contains("injected move failure"), failure.message)

        assertOursState(fixture, ours)
        assertEquals(beforeF, fixture.base.read("f.txt"))
        assertContentEquals(beforeIndex, fixture.base.gitStore.read("index"))
        assertFalse(git.isFile("refs/heads/main.lock"))
        assertFalse(git.isFile("index.lock"))
    }

    @Test
    fun aCompletedMergeReflogLockFailureLeavesEverythingUntouched() {
        val fixture = Fixture()
        val (_, ours, side) = diverged(fixture)
        assertTrue(fixture.base.gitStore.createNew("logs/HEAD.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest { merge(fixture.base.repository, fixture, side) }
        }

        assertOursState(fixture, ours)
        fixture.base.gitStore.delete("logs/HEAD.lock")
    }

    @Test
    fun everyConflictStateWriteFailureLeavesNoMergeStateOrWorktreeChange() {
        for (path in listOf("ORIG_HEAD", "MERGE_MSG", "MERGE_MODE", "MERGE_HEAD")) {
            val fixture = Fixture()
            val (_, ours, side) = conflicting(fixture)
            val git = HookStore(
                fixture.base.gitStore,
                failWrite = { written -> written == path }
            )
            val repository = Repository.open(git, fixture.base.workTree)

            val failure = assertFailsWith<RefUpdateException>(path) {
                runUnderTest { merge(repository, fixture, side) }
            }
            assertTrue(
                failure.message!!.contains("injected write failure"),
                "$path: ${failure.message}"
            )

            assertOursState(
                fixture,
                ours,
                "a\nOURS\nc\n",
                expectOrigHead = path != "ORIG_HEAD"
            )
            assertFalse(git.isFile(path))
        }
    }

    @Test
    fun aConflictIndexPublishFailureAfterStateWriteRollsBackStateAndWorktree() {
        val fixture = Fixture()
        val (_, ours, side) = conflicting(fixture)
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "index.lock" && to == "index" }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<org.kgit.core.worktree.WorktreeUpdateException> {
            runUnderTest { merge(repository, fixture, side) }
        }

        assertOursState(fixture, ours, "a\nOURS\nc\n")
        assertFalse(git.isFile("MERGE_HEAD.lock"))
    }

    @Test
    fun everyNoCommitStateWriteFailureLeavesNoMergeStateOrWorktreeChange() {
        for (path in listOf("ORIG_HEAD", "MERGE_MSG", "MERGE_MODE", "MERGE_HEAD")) {
            val fixture = Fixture()
            val (_, ours, side) = diverged(fixture)
            val git = HookStore(
                fixture.base.gitStore,
                failWrite = { written -> written == path }
            )
            val repository = Repository.open(git, fixture.base.workTree)

            assertFailsWith<RefUpdateException>(path) {
                runUnderTest { merge(repository, fixture, side, commit = false) }
            }

            assertOursState(fixture, ours, expectOrigHead = path != "ORIG_HEAD")
            assertFalse(git.isFile(path))
        }
    }

    @Test
    fun aNoCommitIndexPublishFailureAfterStateWriteRollsBackStateAndWorktree() {
        val fixture = Fixture()
        val (_, ours, side) = diverged(fixture)
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "index.lock" && to == "index" }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<org.kgit.core.worktree.WorktreeUpdateException> {
            runUnderTest { merge(repository, fixture, side, commit = false) }
        }

        assertOursState(fixture, ours)
        assertFalse(git.isFile("MERGE_HEAD.lock"))
    }

    @Test
    fun abortRecoversWhenOnlyTheMergeStateWasPublished() {
        val fixture = Fixture()
        val (_, ours, side) = conflicting(fixture)
        val state = MergeState(fixture.base.gitStore)
        val transaction = state.beginTransaction()
        transaction.writeMergeState(
            ours,
            side,
            "Merge branch 'side'\n".encodeToByteArray()
        )
        assertTrue(transaction.commit().isEmpty())

        // Simulate a crash before the conflict worktree/index was published.
        assertEquals("a\nOURS\nc\n", fixture.base.read("f.txt"))
        assertTrue(fixture.base.gitStore.isFile("MERGE_HEAD"))

        val result = runUnderTest { MergeService(fixture.base.repository).abort(fixture.base.ident) }

        assertEquals(ours, result.restoredHead)
        assertEquals(ours, fixture.base.headId())
        assertEquals("a\nOURS\nc\n", fixture.base.read("f.txt"))
        assertTrue(fixture.base.repository.indexFile.read().entries.none { it.stage != 0 })
        assertFalse(fixture.base.gitStore.isFile("MERGE_HEAD"))
        assertFalse(fixture.base.gitStore.isFile("MERGE_MSG"))
        assertFalse(fixture.base.gitStore.isFile("MERGE_MODE"))
    }
}
