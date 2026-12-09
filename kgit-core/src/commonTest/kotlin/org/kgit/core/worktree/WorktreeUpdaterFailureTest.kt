package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * Failure injection for the checkout/reset worktree transaction. The decorator
 * fails one specific operation after planning has succeeded, which is the point
 * where a partial checkout used to escape.
 */
@MutationTest
class WorktreeUpdaterFailureTest {
    private class FaultyStore(
        private val delegate: FileStore,
        var failRead: ((String) -> Boolean)? = null,
        var failReadLimited: ((String) -> Boolean)? = null,
        var failWrite: ((String) -> Boolean)? = null,
        var failMove: ((String, String) -> Boolean)? = null
    ) : FileStore {
        override fun exists(path: String) = delegate.exists(path)
        override fun isDirectory(path: String) = delegate.isDirectory(path)
        override fun isFile(path: String) = delegate.isFile(path)
        override fun isRegularFile(path: String) = delegate.isRegularFile(path)
        override fun isSymbolicLink(path: String) = delegate.isSymbolicLink(path)
        override fun readSymbolicLink(path: String) = delegate.readSymbolicLink(path)
        override fun readSymbolicLinkBytes(path: String) = delegate.readSymbolicLinkBytes(path)
        override fun writeSymbolicLink(path: String, target: String) =
            delegate.writeSymbolicLink(path, target)
        override fun writeSymbolicLinkBytes(path: String, target: ByteArray) =
            delegate.writeSymbolicLinkBytes(path, target)
        override fun isExecutable(path: String) = delegate.isExecutable(path)
        override fun read(path: String): ByteArray {
            if (failRead?.invoke(path) == true) throw IllegalStateException("injected read failure: $path")
            return delegate.read(path)
        }
        override fun readLimited(path: String, maxBytes: Long): ByteArray {
            if (failReadLimited?.invoke(path) == true ||
                failRead?.invoke(path) == true
            ) {
                throw IllegalStateException("injected read failure: $path")
            }
            return delegate.readLimited(path, maxBytes)
        }
        override fun readRange(path: String, offset: Long, length: Int): ByteArray =
            delegate.readRange(path, offset, length)
        override fun write(path: String, data: ByteArray, executable: Boolean) {
            if (failWrite?.invoke(path) == true) {
                throw IllegalStateException("injected write failure: $path")
            }
            delegate.write(path, data, executable)
        }
        override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean =
            delegate.createNew(path, data, executable)
        override fun mkdirs(path: String) = delegate.mkdirs(path)
        override fun list(path: String) = delegate.list(path)
        override fun delete(path: String) = delegate.delete(path)
        override fun deleteRecursively(path: String) = delegate.deleteRecursively(path)
        override fun move(from: String, to: String) {
            if (failMove?.invoke(from, to) == true) {
                throw IllegalStateException("injected move failure: $from -> $to")
            }
            delegate.move(from, to)
        }
        override fun size(path: String) = delegate.size(path)
        override fun lastModified(path: String) = delegate.lastModified(path)
        override fun setExecutable(path: String, executable: Boolean) =
            delegate.setExecutable(path, executable)
    }

    private class Scenario {
        val fixture = WorktreeFixture()
        val baseTree = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("b.txt", "b\n"),
                TestFile.text("c.txt", "c\n")
            )
        )
        val baseCommit = fixture.commit(baseTree, message = "base")
        val targetTree = fixture.tree(
            listOf(
                TestFile.text("a.txt", "A\n"),
                TestFile.text("b.txt", "B\n")
            )
        )

        init {
            fixture.initialise(baseCommit, baseTree)
        }

        fun assertOldState(repository: Repository) {
            assertEquals("a\n", repository.workTree!!.read("a.txt").decodeToString())
            assertEquals("b\n", repository.workTree.read("b.txt").decodeToString())
            assertEquals("c\n", repository.workTree.read("c.txt").decodeToString())
            val index = repository.indexFile.read()
            assertEquals(listOf("a.txt", "b.txt", "c.txt"), index.entries.map { it.path })
            assertEquals(
                fixture.objects.insert(ObjectType.BLOB, "a\n".encodeToByteArray()),
                index.getEntry("a.txt")!!.objectId
            )
            assertEquals(
                fixture.objects.insert(ObjectType.BLOB, "b\n".encodeToByteArray()),
                index.getEntry("b.txt")!!.objectId
            )
            assertEquals(
                fixture.objects.insert(ObjectType.BLOB, "c\n".encodeToByteArray()),
                index.getEntry("c.txt")!!.objectId
            )
        }
    }

    @Test
    fun aTargetBlobReadFailureHappensBeforeAnyFileIsRemoved() {
        val scenario = Scenario()
        val targetBlob = scenario.fixture.objects.insert(
            ObjectType.BLOB,
            "B\n".encodeToByteArray()
        )
        val objectPath = "objects/${targetBlob.name().substring(0, 2)}/" +
            targetBlob.name().substring(2)
        val git = FaultyStore(
            scenario.fixture.gitStore,
            failReadLimited = { path -> path == objectPath }
        )
        val repository = Repository.open(git, scenario.fixture.workTree)

        assertFailsWith<IllegalStateException> {
            runUnderTest { WorktreeUpdater(repository).updateToTree(scenario.targetTree) }
        }

        scenario.assertOldState(repository)
        assertFalse(git.exists("index.lock"))
    }

    @Test
    fun aWriteFailureRollsBackEarlierWritesAndDeletes() {
        val scenario = Scenario()
        var failed = false
        val workTree = FaultyStore(
            scenario.fixture.workTree,
            failWrite = { path ->
                if (path == "b.txt" && !failed) {
                    failed = true
                    true
                } else {
                    false
                }
            }
        )
        val repository = Repository.open(scenario.fixture.gitStore, workTree)

        val failure = assertFailsWith<WorktreeUpdateException> {
            runUnderTest { WorktreeUpdater(repository).updateToTree(scenario.targetTree) }
        }
        assertTrue(failure.message!!.contains("injected write failure"), failure.message)
        scenario.assertOldState(repository)
        assertFalse(scenario.fixture.gitStore.exists("index.lock"))
    }

    @Test
    fun anIndexPublishFailureRollsBackTheWorktreeAndLeavesTheOldIndex() {
        val scenario = Scenario()
        val git = FaultyStore(
            scenario.fixture.gitStore,
            failMove = { from, to -> from == "index.lock" && to == "index" }
        )
        val repository = Repository.open(git, scenario.fixture.workTree)

        val failure = assertFailsWith<WorktreeUpdateException> {
            runUnderTest { WorktreeUpdater(repository).updateToTree(scenario.targetTree) }
        }
        assertTrue(failure.message!!.contains("injected move failure"), failure.message)
        scenario.assertOldState(repository)
        assertFalse(git.exists("index.lock"))
    }

    @Test
    fun collidingRawPathBytesAreRejectedBeforeTheWorktreeIsTouched() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)

        val first = byteArrayOf('f'.code.toByte(), 0x80.toByte())
        val second = byteArrayOf('f'.code.toByte(), 0x81.toByte())
        assertEquals(first.decodeToString(), second.decodeToString())
        val tree = Tree(
            listOf(
                TreeEntry(
                    FileMode.REGULAR_FILE,
                    first,
                    fixture.objects.insert(ObjectType.BLOB, "one\n".encodeToByteArray())
                ),
                TreeEntry(
                    FileMode.REGULAR_FILE,
                    second,
                    fixture.objects.insert(ObjectType.BLOB, "two\n".encodeToByteArray())
                )
            )
        )
        val treeId = fixture.objects.insert(tree)

        assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(treeId) }
        }

        assertEquals("keep\n", fixture.read("keep.txt"))
        assertEquals(listOf("keep.txt"), fixture.repository.indexFile.read().entries.map { it.path })
        assertFalse(fixture.gitStore.exists("index.lock"))
    }

    @Test
    fun rollbackDoesNotDeleteUnrelatedFilesInAnAncestorDirectory() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("dir/keep.txt", "keep\n"),
                TestFile.text("dir/a.txt", "a\n"),
                TestFile.text("dir/b.txt", "b\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("dir/keep.txt", "keep\n"),
                TestFile.text("dir/a.txt", "A\n"),
                TestFile.text("dir/b.txt", "B\n")
            )
        )
        var failed = false
        val workTree = FaultyStore(
            fixture.workTree,
            failWrite = { path ->
                if (path == "dir/b.txt" && !failed) {
                    failed = true
                    true
                } else {
                    false
                }
            }
        )
        val repository = Repository.open(fixture.gitStore, workTree)

        assertFailsWith<WorktreeUpdateException> {
            runUnderTest { WorktreeUpdater(repository).updateToTree(target) }
        }

        assertEquals("keep\n", repository.workTree!!.read("dir/keep.txt").decodeToString())
        assertEquals("a\n", repository.workTree.read("dir/a.txt").decodeToString())
        assertEquals("b\n", repository.workTree.read("dir/b.txt").decodeToString())
    }

    @Test
    fun pathCheckoutAlsoValidatesSourcePathsBeforeMutation() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)

        val invalid = byteArrayOf('x'.code.toByte(), 0xFF.toByte())
        val tree = Tree(
            listOf(
                TreeEntry(
                    FileMode.REGULAR_FILE,
                    invalid,
                    fixture.objects.insert(ObjectType.BLOB, "bad\n".encodeToByteArray())
                )
            )
        )
        val treeId = fixture.objects.insert(tree)
        fixture.read("keep.txt")

        assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("keep.txt"), treeId) }
        }
        assertEquals("keep\n", fixture.read("keep.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "keep\n".encodeToByteArray()),
            fixture.indexEntry("keep.txt")!!.objectId
        )
    }

    @Test
    fun failedPathCheckoutRestoresADirectoryItReplaced() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("f", "tracked\n"),
                TestFile.text("keep.txt", "keep\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.delete("f")
        fixture.workTree.write("f/block.txt", "blocking\n".encodeToByteArray())
        val workTree = FaultyStore(
            fixture.workTree,
            failWrite = { path -> path == "f" }
        )
        val repository = Repository.open(fixture.gitStore, workTree)
        val before = repository.indexFile.read()

        assertFailsWith<WorktreeUpdateException> {
            runUnderTest { WorktreeUpdater(repository).restorePaths(listOf("f"), baseCommit) }
        }

        assertEquals(before, repository.indexFile.read())
        assertEquals("blocking\n", fixture.read("f/block.txt"))
        assertEquals("keep\n", fixture.read("keep.txt"))
    }

    @Test
    fun aFailedForceUpdateDoesNotDeleteAnUntouchedSpecialFile() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("z.txt", "z\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.delete("z.txt")
        fixture.workTree.writeSpecialFile("z.txt", MemoryFileStore.SpecialFileType.FIFO)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "A\n"),
                TestFile.text("z.txt", "Z\n")
            )
        )
        var failed = false
        val workTree = FaultyStore(
            fixture.workTree,
            failWrite = { path ->
                if (path == "a.txt" && !failed) {
                    failed = true
                    true
                } else {
                    false
                }
            }
        )
        val repository = Repository.open(fixture.gitStore, workTree)

        val failure = assertFailsWith<WorktreeUpdateException> {
            runUnderTest {
                WorktreeUpdater(repository).updateToTree(
                    target,
                    WorktreeUpdatePolicy(force = true)
                )
            }
        }

        assertTrue(failure.message!!.contains("injected write failure"), failure.message)
        assertTrue(workTree.exists("z.txt"), "the untouched FIFO was deleted by rollback")
        assertFalse(workTree.isRegularFile("z.txt"), "the FIFO was replaced by a regular file")
        assertFalse(workTree.isDirectory("z.txt"), "the FIFO was replaced by a directory")
        assertFalse(workTree.isSymbolicLink("z.txt"), "the FIFO was replaced by a symlink")
        assertEquals("a\n", workTree.read("a.txt").decodeToString())
        assertFalse(fixture.gitStore.exists("index.lock"))
    }
}
