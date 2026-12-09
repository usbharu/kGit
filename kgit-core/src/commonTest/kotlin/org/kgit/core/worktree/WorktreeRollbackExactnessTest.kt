package org.kgit.core.worktree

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
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.repo.Repository
import org.kgit.core.repo.ResetMode
import org.kgit.core.repo.ResetService
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * Ref publication failure must restore the exact pre-operation index bytes and
 * working-tree contents, not merely the old HEAD tree. These tests deliberately
 * make committed, staged and unstaged content distinct.
 */
@MutationTest
class WorktreeRollbackExactnessTest {
    private class Fixture {
        val base = WorktreeFixture()
        val committedTree = base.tree(
            listOf(
                TestFile.text("a.txt", "committed\n"),
                TestFile.text("exec.sh", "committed-exec\n"),
                TestFile.text("removed.txt", "removed\n")
            )
        )
        val committed = base.commit(committedTree, message = "committed")
        val targetTree = base.tree(
            listOf(
                TestFile.text("a.txt", "target\n"),
                TestFile.text("exec.sh", "target-exec\n", executable = true),
                TestFile.text("target-only.txt", "target\n")
            )
        )
        val target = base.commit(targetTree, listOf(committed), message = "target")

        init {
            base.initialise(committed, committedTree)
            base.setBranch("target", target)
        }

        fun stageDistinctState(): State {
            val objects = base.objects
            val stagedA = objects.insert(ObjectType.BLOB, "staged-a\n".encodeToByteArray())
            val stagedExec = objects.insert(ObjectType.BLOB, "staged-exec\n".encodeToByteArray())
            val stagedLink = objects.insert(ObjectType.BLOB, "staged-target".encodeToByteArray())
            val stagedOnly = objects.insert(ObjectType.BLOB, "staged-only\n".encodeToByteArray())

            val current = base.repository.indexFile.read()
            val entries = current.entries
                .filter { it.path != "a.txt" && it.path != "exec.sh" }
                .toMutableList()
            entries.add(
                DirCacheEntry(path = "a.txt", objectId = stagedA, mode = FileMode.REGULAR_FILE)
            )
            entries.add(
                DirCacheEntry(
                    path = "exec.sh",
                    objectId = stagedExec,
                    mode = FileMode.EXECUTABLE_FILE
                )
            )
            entries.add(
                DirCacheEntry(path = "link", objectId = stagedLink, mode = FileMode.SYMLINK)
            )
            entries.add(
                DirCacheEntry(path = "staged-only.txt", objectId = stagedOnly, mode = FileMode.REGULAR_FILE)
            )
            base.repository.indexFile.update {
                DirCache(entries, it.version, it.extensions)
            }

            base.workTree.write("a.txt", "unstaged-a\n".encodeToByteArray())
            base.workTree.write("exec.sh", "unstaged-exec\n".encodeToByteArray(), executable = false)
            base.workTree.writeSymbolicLink("link", "unstaged-target")
            base.workTree.write("untracked.txt", "untracked\n".encodeToByteArray())

            return State(
                indexBytes = base.gitStore.read("index"),
                headBytes = base.gitStore.read("HEAD"),
                mainBytes = base.gitStore.read("refs/heads/main"),
                stagedA = stagedA,
                stagedExec = stagedExec,
                stagedLink = stagedLink,
                stagedOnly = stagedOnly
            )
        }

        fun assertRestored(state: State, repository: Repository) {
            assertContentEquals(state.indexBytes, base.gitStore.read("index"), "index bytes")
            assertContentEquals(state.headBytes, base.gitStore.read("HEAD"), "HEAD bytes")
            assertContentEquals(
                state.mainBytes,
                base.gitStore.read("refs/heads/main"),
                "main ref bytes"
            )
            assertEquals(committed, repository.headCommitId())

            assertEquals("unstaged-a\n", base.read("a.txt"))
            assertEquals("unstaged-exec\n", base.read("exec.sh"))
            assertFalse(base.workTree.isExecutable("exec.sh"), "executable bit")
            assertTrue(base.workTree.isSymbolicLink("link"), "link must remain a symlink")
            assertEquals("unstaged-target", base.workTree.readSymbolicLink("link"))
            assertEquals("removed\n", base.read("removed.txt"))
            assertEquals("untracked\n", base.read("untracked.txt"))
            assertFalse(base.exists("target-only.txt"))
            assertFalse(base.exists("staged-only.txt"))

            val index = repository.indexFile.read()
            assertEquals(state.stagedA, index.getEntry("a.txt")!!.objectId)
            assertEquals(FileMode.REGULAR_FILE, index.getEntry("a.txt")!!.mode)
            assertEquals(state.stagedExec, index.getEntry("exec.sh")!!.objectId)
            assertEquals(FileMode.EXECUTABLE_FILE, index.getEntry("exec.sh")!!.mode)
            assertEquals(state.stagedLink, index.getEntry("link")!!.objectId)
            assertEquals(FileMode.SYMLINK, index.getEntry("link")!!.mode)
            assertEquals(state.stagedOnly, index.getEntry("staged-only.txt")!!.objectId)
        }
    }

    private data class State(
        val indexBytes: ByteArray,
        val headBytes: ByteArray,
        val mainBytes: ByteArray,
        val stagedA: ObjectId,
        val stagedExec: ObjectId,
        val stagedLink: ObjectId,
        val stagedOnly: ObjectId
    )

    private class HookStore(
        private val delegate: FileStore,
        private val failMove: (String, String) -> Boolean
    ) : FileStore by delegate {
        override fun move(from: String, to: String) {
            if (failMove(from, to)) {
                throw IllegalStateException("injected move failure: $from -> $to")
            }
            delegate.move(from, to)
        }
    }

    @Test
    fun aForcedCheckoutPublishFailureRestoresExactStagedAndUnstagedState() {
        val fixture = Fixture()
        val state = fixture.stageDistinctState()
        val git = HookStore(fixture.base.gitStore) { from, to ->
            from == "HEAD.lock" && to == "HEAD"
        }
        val repository = Repository.open(git, fixture.base.workTree)

        val failure = assertFailsWith<RefUpdateException> {
            runUnderTest {
                CheckoutService(repository).checkoutBranch(
                    "target",
                    force = true,
                    ident = fixture.base.ident
                )
            }
        }

        assertTrue(failure.message!!.contains("injected move failure"), failure.message)
        fixture.assertRestored(state, repository)
        assertFalse(git.isFile("HEAD.lock"))
        assertFalse(git.isFile("index.lock"))
    }

    @Test
    fun aHardResetPublishFailureRestoresExactStagedAndUnstagedState() {
        val fixture = Fixture()
        val state = fixture.stageDistinctState()
        val git = HookStore(fixture.base.gitStore) { from, to ->
            from == "refs/heads/main.lock" && to == "refs/heads/main"
        }
        val repository = Repository.open(git, fixture.base.workTree)

        val failure = assertFailsWith<RefUpdateException> {
            runUnderTest {
                ResetService(repository).reset(
                    ResetMode.HARD,
                    fixture.target,
                    "target",
                    fixture.base.ident
                )
            }
        }

        assertTrue(failure.message!!.contains("injected move failure"), failure.message)
        fixture.assertRestored(state, repository)
        assertFalse(git.isFile("refs/heads/main.lock"))
        assertFalse(git.isFile("index.lock"))
    }

    @Test
    fun committingAWorktreeUpdateRetainsTheAppliedState() {
        val fixture = Fixture()
        val before = fixture.base.repository.indexFile.readRaw()
        val transaction = runUnderTest {
            WorktreeUpdater(fixture.base.repository).updateToTreeWithRollback(
                fixture.targetTree,
                WorktreeUpdatePolicy(force = true)
            )
        }

        runUnderTest { transaction.commit() }

        assertEquals("target\n", fixture.base.read("a.txt"))
        assertEquals("target-exec\n", fixture.base.read("exec.sh"))
        assertTrue(fixture.base.workTree.isExecutable("exec.sh"))
        assertFalse(before!!.contentEquals(fixture.base.repository.indexFile.readRaw()!!))
        assertFailsWith<IllegalStateException> { runUnderTest { transaction.rollback() } }
    }

    @Test
    fun rollingBackAStandaloneWorktreeUpdateRestoresExactIndexAndWorktree() {
        val fixture = Fixture()
        val state = fixture.stageDistinctState()
        val transaction = runUnderTest {
            WorktreeUpdater(fixture.base.repository).updateToTreeWithRollback(
                fixture.targetTree,
                WorktreeUpdatePolicy(force = true)
            )
        }

        val errors = runUnderTest { transaction.rollback() }

        assertEquals(emptyList(), errors)
        fixture.assertRestored(state, fixture.base.repository)
        assertFailsWith<IllegalStateException> { runUnderTest { transaction.commit() } }
    }
}
