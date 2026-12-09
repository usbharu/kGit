package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

/** Reset must lock HEAD/branch before mixed/hard mutation and roll back on failure. */
@MutationTest
class ResetPublicationOrderingTest {
    private class Fixture {
        val base = WorktreeFixture()
        val treeA = base.tree(
            listOf(
                TestFile.text("a.txt", "A\n"),
                TestFile.text("b.txt", "B\n")
            )
        )
        val commitA = base.commit(treeA, message = "A")
        val treeB = base.tree(
            listOf(
                TestFile.text("a.txt", "B\n"),
                TestFile.text("b.txt", "B\n"),
                TestFile.text("c.txt", "C\n")
            )
        )
        val commitB = base.commit(treeB, listOf(commitA), message = "B")

        init {
            base.initialise(commitB, treeB)
        }

        fun service(repository: Repository = base.repository) = ResetService(repository)
        fun blob(text: String) =
            base.objects.insert(ObjectType.BLOB, text.encodeToByteArray())

        fun assertBState(repository: Repository = base.repository) {
            assertEquals(commitB, repository.refDatabase.resolve("refs/heads/main"))
            assertEquals(commitB, base.headId())
            assertEquals("B\n", base.read("a.txt"))
            assertEquals("B\n", base.read("b.txt"))
            assertEquals("C\n", base.read("c.txt"))
            assertEquals(blob("B\n"), base.indexEntry("a.txt")!!.objectId)
            assertEquals(
                listOf("a.txt", "b.txt", "c.txt"),
                repository.indexFile.read().entries.map { it.path }
            )
        }
    }

    private class HookStore(
        private val delegate: FileStore,
        var failMove: ((String, String) -> Boolean)? = null,
        var onCreate: ((String) -> Unit)? = null
    ) : FileStore by delegate {
        override fun createNew(
            path: String,
            data: ByteArray,
            executable: Boolean
        ): Boolean {
            onCreate?.invoke(path)
            return delegate.createNew(path, data, executable)
        }

        override fun move(from: String, to: String) {
            if (failMove?.invoke(from, to) == true) {
                throw IllegalStateException("injected move failure: $from -> $to")
            }
            delegate.move(from, to)
        }
    }

    @Test
    fun aHardResetWithAnExistingBranchLockDoesNotTouchAnything() {
        val fixture = Fixture()
        assertTrue(fixture.base.gitStore.createNew("refs/heads/main.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest { fixture.service().reset(ResetMode.HARD, fixture.commitA, "HEAD~1", fixture.base.ident) }
        }

        fixture.assertBState()
        assertFalse(fixture.base.gitStore.isFile("ORIG_HEAD"))
        fixture.base.gitStore.delete("refs/heads/main.lock")
    }

    @Test
    fun aMixedResetWithAnExistingHeadLockDoesNotChangeTheIndex() {
        val fixture = Fixture()
        val before = fixture.base.repository.indexFile.read()
        assertTrue(fixture.base.gitStore.createNew("HEAD.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest { fixture.service().reset(ResetMode.MIXED, fixture.commitA, "HEAD~1", fixture.base.ident) }
        }

        assertEquals(before, fixture.base.repository.indexFile.read())
        fixture.assertBState()
        assertFalse(fixture.base.gitStore.isFile("ORIG_HEAD"))
        fixture.base.gitStore.delete("HEAD.lock")
    }

    @Test
    fun aReflogLockFailureLeavesIndexWorktreeAndHeadUntouched() {
        val fixture = Fixture()
        assertTrue(fixture.base.gitStore.createNew("logs/refs/heads/main.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest { fixture.service().reset(ResetMode.HARD, fixture.commitA, "HEAD~1", fixture.base.ident) }
        }

        fixture.assertBState()
        assertFalse(fixture.base.gitStore.isFile("ORIG_HEAD"))
        fixture.base.gitStore.delete("logs/refs/heads/main.lock")
    }

    @Test
    fun aHardResetPublishFailureRestoresThePreviousTreeIndexAndOrigHead() {
        val fixture = Fixture()
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to ->
                from == "refs/heads/main.lock" && to == "refs/heads/main"
            }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        val failure = assertFailsWith<RefUpdateException> {
            runUnderTest { fixture.service(repository).reset(
                ResetMode.HARD,
                fixture.commitA,
                "HEAD~1",
                fixture.base.ident
            ) }
        }
        assertTrue(failure.message!!.contains("injected move failure"), failure.message)

        fixture.assertBState()
        assertFalse(git.isFile("ORIG_HEAD"))
        assertFalse(git.isFile("refs/heads/main.lock"))
    }

    @Test
    fun aMixedResetPublishFailureRestoresTheOldIndexWithoutTouchingTheWorktree() {
        val fixture = Fixture()
        val before = fixture.base.repository.indexFile.read()
        val beforeBytes = fixture.base.gitStore.read("index")
        val beforeA = fixture.base.read("a.txt")
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to ->
                from == "refs/heads/main.lock" && to == "refs/heads/main"
            }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<RefUpdateException> {
            runUnderTest { fixture.service(repository).reset(
                ResetMode.MIXED,
                fixture.commitA,
                "HEAD~1",
                fixture.base.ident
            ) }
        }

        assertEquals(before, fixture.base.repository.indexFile.read())
        assertContentEquals(beforeBytes, fixture.base.gitStore.read("index"))
        fixture.assertBState()
        assertEquals(beforeA, fixture.base.read("a.txt"))
        assertFalse(git.isFile("ORIG_HEAD"))
    }

    @Test
    fun aConcurrentHeadChangeFailsBeforeAStateWriteOrWorktreeChange() {
        val fixture = Fixture()
        var changed = false
        val git = HookStore(
            fixture.base.gitStore,
            onCreate = { path ->
                if (path == "HEAD.lock" && !changed) {
                    changed = true
                    fixture.base.gitStore.write(
                        "HEAD",
                        "ref: refs/heads/side\n".encodeToByteArray()
                    )
                }
            }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<ConcurrentHeadChangeException> {
            runUnderTest { fixture.service(repository).reset(
                ResetMode.HARD,
                fixture.commitA,
                "HEAD~1",
                fixture.base.ident
            ) }
        }

        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals(fixture.blob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertFalse(git.isFile("ORIG_HEAD"))
        fixture.base.gitStore.write(
            "HEAD",
            "ref: refs/heads/main\n".encodeToByteArray()
        )
        fixture.assertBState()
    }
}
