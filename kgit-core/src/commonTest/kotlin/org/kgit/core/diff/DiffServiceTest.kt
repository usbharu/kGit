package org.kgit.core.diff

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.repo.CommitService
import org.kgit.core.repo.Repository
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.Pathspec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiffServiceTest {
    private val author = PersonIdent("A", "a@example.com", 1_700_000_000, 0)
    private val committer = PersonIdent("A", "a@example.com", 1_700_000_000, 0)

    @Test
    fun treeToTreeClassifiesAddsDeletesModesAndTypeChanges() {
        val fixture = Fixture()
        val oldTree = fixture.tree(
            "a.txt" to (FileMode.REGULAR_FILE to "one\n"),
            "run.sh" to (FileMode.REGULAR_FILE to "#!/bin/sh\n"),
            "gone.txt" to (FileMode.REGULAR_FILE to "gone\n")
        )
        val newTree = fixture.tree(
            "a.txt" to (FileMode.REGULAR_FILE to "two\n"),
            "run.sh" to (FileMode.EXECUTABLE_FILE to "#!/bin/sh\n"),
            "link" to (FileMode.SYMLINK to "target"),
            "added.txt" to (FileMode.REGULAR_FILE to "added\n")
        )

        val entries = DiffService(fixture.repository).treeToTree(oldTree, newTree)
        assertEquals(
            listOf("a.txt", "added.txt", "gone.txt", "link", "run.sh"),
            entries.map { it.path }
        )
        assertEquals(DiffStatus.MODIFIED, entries[0].status)
        assertEquals(DiffStatus.ADDED, entries[1].status)
        assertEquals(DiffStatus.DELETED, entries[2].status)
        assertEquals(DiffStatus.ADDED, entries[3].status)
        assertEquals(DiffStatus.MODIFIED, entries[4].status)
        assertEquals(FileMode.SYMLINK, entries[3].newMode)
        assertEquals("target", entries[3].newData!!.decodeToString())
    }

    @Test
    fun typeChangeBetweenRegularFileAndSymlinkIsOneTypedEntry() {
        val fixture = Fixture()
        val oldTree = fixture.tree(
            "f" to (FileMode.REGULAR_FILE to "one")
        )
        val newTree = fixture.tree(
            "f" to (FileMode.SYMLINK to "target")
        )
        val entry = DiffService(fixture.repository).treeToTree(oldTree, newTree).single()
        assertEquals(DiffStatus.TYPE_CHANGED, entry.status)
        assertEquals(FileMode.REGULAR_FILE, entry.oldMode)
        assertEquals(FileMode.SYMLINK, entry.newMode)
        assertEquals("one", entry.oldData!!.decodeToString())
        assertEquals("target", entry.newData!!.decodeToString())
    }

    @Test
    fun headToIndexAndIndexToWorktreeSeparateStagedAndUnstagedChanges() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("b.txt", "b\n".encodeToByteArray())
        fixture.workTree.write("mode.sh", "#!/bin/sh\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        val first = fixture.commit("initial\n")

        fixture.workTree.write("a.txt", "two\n".encodeToByteArray())
        fixture.workTree.write("mode.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        fixture.workTree.delete("b.txt")
        fixture.workTree.write("untracked.txt", "u\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("a.txt"))

        val service = DiffService(fixture.repository)
        val staged = service.headToIndex()
        assertEquals(listOf("a.txt"), staged.map { it.path })
        assertEquals(DiffStatus.MODIFIED, staged.single().status)
        assertEquals("one\n", staged.single().oldData!!.decodeToString())
        assertEquals("two\n", staged.single().newData!!.decodeToString())

        val unstaged = service.indexToWorktree()
        assertEquals(listOf("b.txt", "mode.sh"), unstaged.map { it.path })
        assertEquals(DiffStatus.DELETED, unstaged[0].status)
        assertEquals(DiffStatus.MODIFIED, unstaged[1].status)
        assertEquals(FileMode.EXECUTABLE_FILE, unstaged[1].newMode)

        val againstHead = service.commitToWorktree(first)
        assertEquals(listOf("a.txt", "b.txt", "mode.sh"), againstHead.map { it.path })
        assertEquals("two\n", againstHead[0].newData!!.decodeToString())
        assertEquals(DiffStatus.DELETED, againstHead[1].status)
    }

    @Test
    fun indexToWorktreeIgnoresUntrackedFilesAndPathFiltersWork() {
        val fixture = Fixture()
        fixture.workTree.write("dir/a.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("dir/b.txt", "b\n".encodeToByteArray())
        fixture.workTree.write("other.txt", "o\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        fixture.commit("initial\n")

        fixture.workTree.write("dir/a.txt", "two\n".encodeToByteArray())
        fixture.workTree.write("dir/b.txt", "bb\n".encodeToByteArray())
        fixture.workTree.write("other.txt", "oo\n".encodeToByteArray())
        fixture.workTree.write("untracked.txt", "u\n".encodeToByteArray())

        val service = DiffService(fixture.repository)
        val filtered = service.indexToWorktree(listOf(Pathspec.compile("dir")))
        assertEquals(listOf("dir/a.txt", "dir/b.txt"), filtered.map { it.path })

        val globbed = service.indexToWorktree(listOf(Pathspec.compile("dir/*.txt")))
        assertEquals(listOf("dir/a.txt", "dir/b.txt"), globbed.map { it.path })
    }

    @Test
    fun symlinkTargetChangesCompareTargetBytes() {
        val fixture = Fixture()
        fixture.workTree.writeSymbolicLink("link", "one")
        IndexOperations(fixture.repository).add(listOf("."))
        fixture.commit("initial\n")

        fixture.workTree.writeSymbolicLink("link", "two")
        val entry = DiffService(fixture.repository).indexToWorktree().single()
        assertEquals(DiffStatus.MODIFIED, entry.status)
        assertEquals(FileMode.SYMLINK, entry.oldMode)
        assertEquals("one", entry.oldData!!.decodeToString())
        assertEquals("two", entry.newData!!.decodeToString())
    }

    @Test
    fun intentToAddIsIgnoredByCachedDiffAndComparedWithHeadForWorktreeDiff() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        fixture.commit("initial\n")

        fixture.workTree.write("a.txt", "two\n".encodeToByteArray())
        val emptyBlob = GitObjectCodec.hashObject(ObjectType.BLOB, ByteArray(0))
        fixture.repository.indexFile.update { current ->
            org.kgit.core.index.DirCache(
                current.entries.filter { it.path != "a.txt" } + org.kgit.core.index.DirCacheEntry(
                    path = "a.txt",
                    objectId = emptyBlob,
                    mode = FileMode.REGULAR_FILE,
                    intentToAdd = true
                ),
                version = 3
            )
        }

        val service = DiffService(fixture.repository)
        assertEquals(emptyList(), service.headToIndex())
        val entry = service.indexToWorktree().single()
        assertEquals(DiffStatus.MODIFIED, entry.status)
        assertEquals("one\n", entry.oldData!!.decodeToString())
        assertEquals("two\n", entry.newData!!.decodeToString())
    }

    @Test
    fun binaryDetectionOnlyLooksAtTheFirstEightThousandBytes() {
        val fixture = Fixture()
        val textOld = ByteArray(9000) { 'a'.code.toByte() }
        val textNew = ByteArray(9000) { 'a'.code.toByte() }.also { it[0] = 'b'.code.toByte() }
        textNew[8500] = 0
        val binaryOld = ByteArray(100) { 'x'.code.toByte() }.also { it[10] = 0 }
        val binaryNew = ByteArray(100) { 'y'.code.toByte() }.also { it[10] = 0 }

        val oldTree = fixture.repository.objectDatabase.insert(
            Tree(
                listOf(
                    TreeEntry(FileMode.REGULAR_FILE, "late.bin", fixture.blob(textOld)),
                    TreeEntry(FileMode.REGULAR_FILE, "early.bin", fixture.blob(binaryOld))
                )
            )
        )
        val newTree = fixture.repository.objectDatabase.insert(
            Tree(
                listOf(
                    TreeEntry(FileMode.REGULAR_FILE, "late.bin", fixture.blob(textNew)),
                    TreeEntry(FileMode.REGULAR_FILE, "early.bin", fixture.blob(binaryNew))
                )
            )
        )
        val entries = DiffService(fixture.repository).treeToTree(oldTree, newTree)
        assertEquals(listOf("early.bin", "late.bin"), entries.map { it.path })
        assertEquals(true, entries[0].binary)
        assertEquals(false, entries[1].binary)
    }

    @Test
    fun commitToParentAndCommitToCommitMatchTreeComparison() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        val first = fixture.commit("first\n")

        fixture.workTree.write("a.txt", "two\n".encodeToByteArray())
        fixture.workTree.write("b.txt", "b\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        val second = fixture.commit("second\n")

        val service = DiffService(fixture.repository)
        val fromParent = service.commitToParent(second)
        assertEquals(listOf("a.txt", "b.txt"), fromParent.map { it.path })
        assertEquals(fromParent.map { it.path }, service.commitToCommit(first, second).map { it.path })

        val root = service.commitToParent(first)
        assertEquals(listOf("a.txt"), root.map { it.path })
        assertEquals(DiffStatus.ADDED, root.single().status)
    }

    private inner class Fixture {
        val gitStore = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(gitStore, workTree)
        val objects = repository.objectDatabase

        fun blob(text: String): ObjectId =
            objects.insert(ObjectType.BLOB, text.encodeToByteArray())

        fun blob(data: ByteArray): ObjectId =
            objects.insert(ObjectType.BLOB, data)

        fun tree(vararg entries: Pair<String, Pair<FileMode, String>>): ObjectId {
            val values = entries.map { (path, value) ->
                TreeEntry(value.first, path, blob(value.second))
            }
            return objects.insert(Tree(values))
        }

        fun commit(message: String): ObjectId {
            val result = CommitService(repository).commit(
                author = author,
                committer = committer,
                messageBytes = message.encodeToByteArray(),
                allowEmpty = true
            )
            return result.id
        }

        fun read(id: ObjectId): Commit = objects.read(id) as Commit
    }
}
