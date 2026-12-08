package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import org.kgit.core.fs.FileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

/** Guards against moving a branch that changed between planning and ref update. */
@MutationTest
class HeadUpdaterGuardTest {
    private class HookStore(
        private val delegate: FileStore,
        var beforeRead: ((String) -> Unit)? = null
    ) : FileStore {
        override fun exists(path: String) = delegate.exists(path)
        override fun isDirectory(path: String) = delegate.isDirectory(path)
        override fun isFile(path: String) = delegate.isFile(path)
        override fun isSymbolicLink(path: String) = delegate.isSymbolicLink(path)
        override fun readSymbolicLink(path: String) = delegate.readSymbolicLink(path)
        override fun writeSymbolicLink(path: String, target: String) =
            delegate.writeSymbolicLink(path, target)
        override fun isExecutable(path: String) = delegate.isExecutable(path)
        override fun read(path: String): ByteArray {
            beforeRead?.invoke(path)
            return delegate.read(path)
        }
        override fun readLimited(path: String, maxBytes: Long) =
            delegate.readLimited(path, maxBytes)
        override fun readRange(path: String, offset: Long, length: Int) =
            delegate.readRange(path, offset, length)
        override fun write(path: String, data: ByteArray, executable: Boolean) =
            delegate.write(path, data, executable)
        override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean =
            delegate.createNew(path, data, executable)
        override fun mkdirs(path: String) = delegate.mkdirs(path)
        override fun list(path: String) = delegate.list(path)
        override fun delete(path: String) = delegate.delete(path)
        override fun deleteRecursively(path: String) = delegate.deleteRecursively(path)
        override fun move(from: String, to: String) = delegate.move(from, to)
        override fun size(path: String) = delegate.size(path)
        override fun lastModified(path: String) = delegate.lastModified(path)
        override fun setExecutable(path: String, executable: Boolean) =
            delegate.setExecutable(path, executable)
    }

    @Test
    fun changingHeadAfterTheSnapshotMakesMoveCurrentFailWithoutMovingAnything() {
        val fixture = WorktreeFixture()
        val mainTree = fixture.tree(listOf(TestFile.text("a.txt", "main\n")))
        val main = fixture.commit(mainTree, message = "main")
        fixture.initialise(main, mainTree)
        val otherTree = fixture.tree(listOf(TestFile.text("a.txt", "other\n")))
        val other = fixture.commit(otherTree, message = "other")
        fixture.setBranch("other", other)

        val git = HookStore(fixture.gitStore)
        val repository = Repository.open(git, fixture.workTree)
        val updater = HeadUpdater(repository)
        val snapshot = runUnderTest { updater.state() }
        assertEquals("refs/heads/main", (snapshot.ref as SymbolicRef).target)

        // Simulate a competing process retargeting HEAD after planning.
        git.beforeRead = { path ->
            if (path == "HEAD") {
                git.beforeRead = null
                fixture.gitStore.write(
                    "HEAD",
                    "ref: refs/heads/other\n".encodeToByteArray()
                )
            }
        }
        assertFailsWith<ConcurrentHeadChangeException> {
            runUnderTest {
                updater.moveCurrent(
                    main,
                    fixture.ident,
                    "reset: moving to main",
                    expected = snapshot
                )
            }
        }

        assertEquals(
            "ref: refs/heads/other\n",
            fixture.gitStore.read("HEAD").decodeToString()
        )
        assertEquals(main, fixture.repository.refDatabase.resolve("refs/heads/main"))
        assertFalse(fixture.gitStore.isFile("logs/refs/heads/other"))
    }

    @Test
    fun changingTheBranchObjectIdAfterTheSnapshotIsRejected() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "one\n")))
        val first = fixture.commit(tree, message = "one")
        fixture.initialise(first, tree)
        val second = fixture.commit(tree, listOf(first), "two")
        val updater = HeadUpdater(fixture.repository)
        val snapshot = runUnderTest { updater.state() }

        fixture.setMain(second)

        assertFailsWith<ConcurrentHeadChangeException> {
            runUnderTest {
                updater.moveCurrent(
                    first,
                    fixture.ident,
                    "reset: moving to first",
                    expected = snapshot
                )
            }
        }
        assertEquals(second, fixture.headId())
    }
}
