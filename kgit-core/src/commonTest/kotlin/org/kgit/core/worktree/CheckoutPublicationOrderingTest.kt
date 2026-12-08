package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.repo.ConcurrentHeadChangeException
import org.kgit.core.repo.DirectRef
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * Checkout must take its ref/reflog locks before touching the worktree and
 * restore the previous HEAD tree if publication later fails.
 */
@MutationTest
class CheckoutPublicationOrderingTest {
    private class Fixture {
        val base = WorktreeFixture()
        val treeA = base.tree(listOf(TestFile.text("a.txt", "A\n")))
        val commitA = base.commit(treeA, message = "A")
        val mainTree = base.tree(
            listOf(
                TestFile.text("a.txt", "B\n"),
                TestFile.text("b.txt", "b\n")
            )
        )
        val main = base.commit(mainTree, listOf(commitA), message = "main")
        val sideTree = base.tree(
            listOf(
                TestFile.text("a.txt", "C\n"),
                TestFile.text("c.txt", "c\n")
            )
        )
        val side = base.commit(sideTree, listOf(commitA), message = "side")

        init {
            base.initialise(main, mainTree)
            base.setBranch("side", side)
        }

        fun service(repository: Repository = base.repository) =
            CheckoutService(repository)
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

    private fun assertMainState(fixture: Fixture) {
        val head = fixture.base.repository.refDatabase.head()
        assertEquals("refs/heads/main", (head as SymbolicRef).target)
        assertEquals(fixture.main, fixture.base.headId())
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals("b\n", fixture.base.read("b.txt"))
        assertFalse(fixture.base.exists("c.txt"))
        assertEquals(
            fixture.base.objects.insert(ObjectType.BLOB, "B\n".encodeToByteArray()),
            fixture.base.indexEntry("a.txt")!!.objectId
        )
        assertEquals(
            listOf("a.txt", "b.txt"),
            fixture.base.repository.indexFile.read().entries.map { it.path }
        )
    }

    private fun assertNoCheckoutReflog(fixture: Fixture) {
        val reflog = if (fixture.base.gitStore.isFile("logs/HEAD")) {
            fixture.base.gitStore.read("logs/HEAD").decodeToString()
        } else {
            ""
        }
        assertFalse(reflog.contains("checkout:"), reflog)
    }

    @Test
    fun anExistingHeadLockFailsBeforeAnyWorktreeOrIndexChange() {
        val fixture = Fixture()
        assertTrue(fixture.base.gitStore.createNew("HEAD.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service().checkoutBranch("side", ident = fixture.base.ident)
            }
        }

        assertMainState(fixture)
        assertNoCheckoutReflog(fixture)
        fixture.base.gitStore.delete("HEAD.lock")
    }

    @Test
    fun anExistingTargetBranchLockFailsBeforeCreatingTheBranchOrChangingFiles() {
        val fixture = Fixture()
        assertTrue(fixture.base.gitStore.createNew("refs/heads/feature.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service().checkoutBranch(
                    "feature",
                    create = true,
                    startPoint = "main",
                    ident = fixture.base.ident
                )
            }
        }

        assertMainState(fixture)
        assertEquals(null, fixture.base.repository.refDatabase.resolve("refs/heads/feature"))
        assertNoCheckoutReflog(fixture)
        fixture.base.gitStore.delete("refs/heads/feature.lock")
    }

    @Test
    fun aReflogLockFailureLeavesHeadWorktreeAndIndexUntouched() {
        val fixture = Fixture()
        assertTrue(fixture.base.gitStore.createNew("logs/HEAD.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service().checkoutBranch("side", ident = fixture.base.ident)
            }
        }

        assertMainState(fixture)
        assertNoCheckoutReflog(fixture)
        fixture.base.gitStore.delete("logs/HEAD.lock")
    }

    @Test
    fun aRefPublishFailureRestoresThePreviousHeadTreeAndIndex() {
        val fixture = Fixture()
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "HEAD.lock" && to == "HEAD" }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        val failure = assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service(repository).checkoutBranch("side", ident = fixture.base.ident)
            }
        }
        assertTrue(
            failure.message!!.contains("injected move failure"),
            failure.message
        )

        assertMainState(fixture)
        assertNoCheckoutReflog(fixture)
        assertFalse(git.exists("HEAD.lock"))
    }

    @Test
    fun aFailedHeadMoveRevertsANewlyCreatedBranch() {
        val fixture = Fixture()
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "HEAD.lock" && to == "HEAD" }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service(repository).checkoutBranch(
                    "feature",
                    create = true,
                    startPoint = "main",
                    ident = fixture.base.ident
                )
            }
        }

        assertMainState(fixture)
        assertEquals(null, fixture.base.repository.refDatabase.resolve("refs/heads/feature"))
        assertFalse(git.isFile("refs/heads/feature.lock"))
        assertNoCheckoutReflog(fixture)
    }

    @Test
    fun aDetachedHeadPublishFailureRestoresThePreviousTree() {
        val fixture = Fixture()
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "HEAD.lock" && to == "HEAD" }
        )
        val repository = Repository.open(git, fixture.base.workTree)

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service(repository).checkoutDetached(
                    fixture.commitA,
                    ident = fixture.base.ident
                )
            }
        }

        assertMainState(fixture)
        assertNoCheckoutReflog(fixture)
        assertFalse(git.exists("HEAD.lock"))
    }

    @Test
    fun aConcurrentHeadChangeIsDetectedWhileTheTransactionLocksHead() {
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
            runUnderTest {
                fixture.service(repository).checkoutBranch("side", ident = fixture.base.ident)
            }
        }

        // The worktree and index were never touched. HEAD itself was moved by
        // the simulated competing writer, so restore it for the shared checks.
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals("b\n", fixture.base.read("b.txt"))
        assertFalse(fixture.base.exists("c.txt"))
        assertEquals(
            fixture.base.objects.insert(ObjectType.BLOB, "B\n".encodeToByteArray()),
            fixture.base.indexEntry("a.txt")!!.objectId
        )
        fixture.base.gitStore.write(
            "HEAD",
            "ref: refs/heads/main\n".encodeToByteArray()
        )
        assertMainState(fixture)
        assertNoCheckoutReflog(fixture)
    }

    @Test
    fun aPublishFailureLeavesBothBranchesAtTheirOriginalIds() {
        val fixture = Fixture()
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "HEAD.lock" && to == "HEAD" }
        )
        val repository = Repository.open(git, fixture.base.workTree)
        val sideId = fixture.base.repository.refDatabase.resolve("refs/heads/side")!!

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service(repository).checkoutBranch("side", ident = fixture.base.ident)
            }
        }

        assertMainState(fixture)
        assertEquals(
            fixture.main,
            fixture.base.repository.refDatabase.resolve("refs/heads/main")
        )
        assertEquals(
            sideId,
            fixture.base.repository.refDatabase.resolve("refs/heads/side")
        )
    }

    @Test
    fun aDirectHeadLockFailureLeavesDetachedAndAttachedCheckoutsUntouched() {
        val fixture = Fixture()
        assertTrue(fixture.base.gitStore.createNew("HEAD.lock", ByteArray(0)))

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service().checkoutDetached(fixture.commitA, ident = fixture.base.ident)
            }
        }

        assertMainState(fixture)
        assertTrue(fixture.base.repository.refDatabase.head() is SymbolicRef)
        fixture.base.gitStore.delete("HEAD.lock")
    }

    @Test
    fun publishFailureDoesNotLeaveAStagedReflog() {
        val fixture = Fixture()
        val git = HookStore(
            fixture.base.gitStore,
            failMove = { from, to -> from == "HEAD.lock" && to == "HEAD" }
        )
        val repository = Repository.open(git, fixture.base.workTree)
        val before = fixture.base.repository.refDatabase.resolve("HEAD")

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                fixture.service(repository).checkoutBranch("side", ident = fixture.base.ident)
            }
        }

        assertEquals(before, fixture.base.repository.refDatabase.resolve("HEAD"))
        assertFalse(git.exists("logs/HEAD.lock"))
        assertFalse(git.exists("logs/refs/heads/side.lock"))
        assertEquals(null, fixture.base.repository.refDatabase.head() as? DirectRef)
    }
}
