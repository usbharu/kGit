package org.kgit.core.diff

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObject
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.repo.CommitService
import org.kgit.core.repo.Repository
import org.kgit.core.storage.ObjectReader
import org.kgit.core.storage.RawObject
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.Pathspec

@MutationTest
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

        val service = DiffService(fixture.repository)
        val entries = runUnderTest { service.treeToTree(oldTree, newTree) }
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
        val service = DiffService(fixture.repository)
        val entry = runUnderTest { service.treeToTree(oldTree, newTree) }.single()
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
        val staged = runUnderTest { service.headToIndex() }
        assertEquals(listOf("a.txt"), staged.map { it.path })
        assertEquals(DiffStatus.MODIFIED, staged.single().status)
        assertEquals("one\n", staged.single().oldData!!.decodeToString())
        assertEquals("two\n", staged.single().newData!!.decodeToString())

        val unstaged = runUnderTest { service.indexToWorktree() }
        assertEquals(listOf("b.txt", "mode.sh"), unstaged.map { it.path })
        assertEquals(DiffStatus.DELETED, unstaged[0].status)
        assertEquals(DiffStatus.MODIFIED, unstaged[1].status)
        assertEquals(FileMode.EXECUTABLE_FILE, unstaged[1].newMode)

        val againstHead = runUnderTest { service.commitToWorktree(first) }
        assertEquals(listOf("a.txt", "b.txt", "mode.sh"), againstHead.map { it.path })
        assertEquals("two\n", againstHead[0].newData!!.decodeToString())
        assertEquals(DiffStatus.DELETED, againstHead[1].status)
    }

    private class RecordingObjectReader(private val delegate: ObjectReader) : ObjectReader {
        val readRawIds = ArrayList<ObjectId>()

        override fun has(id: ObjectId): Boolean = delegate.has(id)

        override fun read(id: ObjectId): GitObject = delegate.read(id)

        override fun readRaw(id: ObjectId): RawObject {
            readRawIds.add(id)
            return delegate.readRaw(id)
        }

        override fun resolveAbbrev(prefix: String): List<ObjectId> = delegate.resolveAbbrev(prefix)
    }

    @Test
    fun unchangedFilesDoNotLoadTheirOldBlobFromObjectDatabase() {
        val fixture = Fixture()
        fixture.workTree.write("unchanged.txt", "same\n".encodeToByteArray())
        fixture.workTree.write("changed.txt", "old\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        val head = fixture.commit("initial\n")
        val index = fixture.repository.indexFile.read()
        val unchangedId = index.getEntry("unchanged.txt")!!.objectId
        val changedId = index.getEntry("changed.txt")!!.objectId

        val recording = RecordingObjectReader(fixture.objects)
        val service = DiffService(fixture.repository, 50, null, recording)

        // A clean indexToWorktree does not read any object at all.
        val cleanUnstaged = runUnderTest { service.indexToWorktree() }
        assertTrue(cleanUnstaged.isEmpty())
        assertTrue(recording.readRawIds.isEmpty(), recording.readRawIds.toString())

        fixture.workTree.write("changed.txt", "new\n".encodeToByteArray())
        val unstaged = runUnderTest { service.indexToWorktree() }
        assertEquals(listOf("changed.txt"), unstaged.map { it.path })
        assertTrue(unchangedId !in recording.readRawIds)
        assertTrue(changedId in recording.readRawIds)
        assertEquals("old\n", unstaged.single().oldData!!.decodeToString())
        assertEquals("new\n", unstaged.single().newData!!.decodeToString())

        // Return the worktree to HEAD: commitToWorktree still reads commit and
        // tree objects but must not load either file's blob.
        fixture.workTree.write("changed.txt", "old\n".encodeToByteArray())
        recording.readRawIds.clear()
        val cleanHead = runUnderTest { service.commitToWorktree(head) }
        assertTrue(cleanHead.isEmpty())
        assertTrue(unchangedId !in recording.readRawIds)
        assertTrue(changedId !in recording.readRawIds)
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
        val dirPathspec = Pathspec.compile("dir")
        val filtered = runUnderTest { service.indexToWorktree(listOf(dirPathspec)) }
        assertEquals(listOf("dir/a.txt", "dir/b.txt"), filtered.map { it.path })

        val globPathspec = Pathspec.compile("dir/*.txt")
        val globbed = runUnderTest { service.indexToWorktree(listOf(globPathspec)) }
        assertEquals(listOf("dir/a.txt", "dir/b.txt"), globbed.map { it.path })
    }

    @Test
    fun symlinkTargetChangesCompareTargetBytes() {
        val fixture = Fixture()
        fixture.workTree.writeSymbolicLink("link", "one")
        IndexOperations(fixture.repository).add(listOf("."))
        fixture.commit("initial\n")

        fixture.workTree.writeSymbolicLink("link", "two")
        val service = DiffService(fixture.repository)
        val entry = runUnderTest { service.indexToWorktree() }.single()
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
        assertEquals(emptyList(), runUnderTest { service.headToIndex() })
        val entry = runUnderTest { service.indexToWorktree() }.single()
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
        val service = DiffService(fixture.repository)
        val entries = runUnderTest { service.treeToTree(oldTree, newTree) }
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
        val fromParent = runUnderTest { service.commitToParent(second) }
        assertEquals(listOf("a.txt", "b.txt"), fromParent.map { it.path })
        assertEquals(
            fromParent.map { it.path },
            runUnderTest { service.commitToCommit(first, second) }.map { it.path }
        )

        val root = runUnderTest { service.commitToParent(first) }
        assertEquals(listOf("a.txt"), root.map { it.path })
        assertEquals(DiffStatus.ADDED, root.single().status)
    }

    @Test
    fun commitToWorktreeUsesTheWorktreeForUnmergedPathsWithoutReportingDeletions() {
        val fixture = Fixture()
        fixture.workTree.write("f.txt", "a\nOURS\nc\n".encodeToByteArray())
        fixture.workTree.write("md.txt", "ours-md\n".encodeToByteArray())
        fixture.workTree.write("aa.txt", "ours-add\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        val head = fixture.commit("base\n")

        // Content conflict, modify/delete where ours survives unchanged,
        // delete/modify where HEAD has no file, and an add/add conflict.
        fixture.workTree.write(
            "f.txt",
            "a\n<<<<<<< HEAD\nOURS\n=======\nTHEIRS\n>>>>>>> side\nc\n"
                .encodeToByteArray()
        )
        fixture.workTree.write("dm.txt", "theirs-dm\n".encodeToByteArray())
        fixture.workTree.write(
            "aa.txt",
            "<<<<<<< HEAD\nours-add\n=======\ntheirs-add\n>>>>>>> side\n"
                .encodeToByteArray()
        )
        val base = fixture.blob("a\nbase\nc\n")
        val ours = fixture.blob("a\nOURS\nc\n")
        val theirs = fixture.blob("a\nTHEIRS\nc\n")
        val mdBase = fixture.blob("base-md\n")
        val mdOurs = fixture.blob("ours-md\n")
        val dmBase = fixture.blob("base-dm\n")
        val dmTheirs = fixture.blob("theirs-dm\n")
        val aaOurs = fixture.blob("ours-add\n")
        val aaTheirs = fixture.blob("theirs-add\n")
        fixture.repository.indexFile.update {
            DirCache(
                listOf(
                    DirCacheEntry("aa.txt", aaOurs, FileMode.REGULAR_FILE, stage = 2),
                    DirCacheEntry("aa.txt", aaTheirs, FileMode.REGULAR_FILE, stage = 3),
                    DirCacheEntry("dm.txt", dmBase, FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("dm.txt", dmTheirs, FileMode.REGULAR_FILE, stage = 3),
                    DirCacheEntry("f.txt", base, FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("f.txt", ours, FileMode.REGULAR_FILE, stage = 2),
                    DirCacheEntry("f.txt", theirs, FileMode.REGULAR_FILE, stage = 3),
                    DirCacheEntry("md.txt", mdBase, FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("md.txt", mdOurs, FileMode.REGULAR_FILE, stage = 2)
                )
            )
        }

        val service = DiffService(fixture.repository)
        val entries = runUnderTest { service.commitToWorktree(head) }
        assertEquals(listOf("aa.txt", "dm.txt", "f.txt"), entries.map { it.path })
        assertEquals(
            listOf(DiffStatus.MODIFIED, DiffStatus.ADDED, DiffStatus.MODIFIED),
            entries.map { it.status }
        )
        assertEquals("ours-add\n", entries[0].oldData!!.decodeToString())
        assertTrue(entries[0].newData!!.decodeToString().contains("<<<<<<< HEAD"))
        assertEquals(dmTheirs, entries[1].newId)
        assertEquals(
            "a\n<<<<<<< HEAD\nOURS\n=======\nTHEIRS\n>>>>>>> side\nc\n",
            entries[2].newData!!.decodeToString()
        )
        assertEquals(ours, entries[2].oldId)
    }

    @Test
    fun submoduleEntriesCompareSubprojectCommitsAndNeverReadBlobs() {
        val fixture = Fixture()
        val oldId = ObjectId(ByteArray(20) { 1 })
        val newId = ObjectId(ByteArray(20) { 2 })
        val oldTree = fixture.repository.objectDatabase.insert(
            Tree(listOf(TreeEntry(FileMode.GITLINK, "sub", oldId)))
        )
        val newTree = fixture.repository.objectDatabase.insert(
            Tree(listOf(TreeEntry(FileMode.GITLINK, "sub", newId)))
        )

        val service = DiffService(fixture.repository)
        val treeEntry = runUnderTest { service.treeToTree(oldTree, newTree) }.single()
        assertEquals(DiffStatus.MODIFIED, treeEntry.status)
        assertTrue(!treeEntry.binary)
        assertEquals(
            "Subproject commit ${oldId.name()}\n",
            treeEntry.oldData!!.decodeToString()
        )
        assertEquals(
            "Subproject commit ${newId.name()}\n",
            treeEntry.newData!!.decodeToString()
        )
        val formatter = UnifiedDiffFormatter()
        val treeText = runUnderTest { formatter.formatToString(listOf(treeEntry)) }
        assertTrue("-Subproject commit ${oldId.name()}" in treeText, treeText)
        assertTrue("+Subproject commit ${newId.name()}" in treeText, treeText)
        assertTrue("160000" in treeText, treeText)
        assertTrue("Binary files" !in treeText, treeText)

        fixture.repository.indexFile.update {
            DirCache(listOf(DirCacheEntry("sub", oldId, FileMode.GITLINK)))
        }
        fixture.workTree.mkdirs("sub")
        fixture.workTree.write("sub/.git/HEAD", "${newId.name()}\n".encodeToByteArray())
        val worktreeEntry = runUnderTest { service.indexToWorktree() }.single()
        assertEquals(DiffStatus.MODIFIED, worktreeEntry.status)
        assertEquals(oldId, worktreeEntry.oldId)
        assertEquals(newId, worktreeEntry.newId)
        assertTrue(!worktreeEntry.binary)
        assertEquals(
            "Subproject commit ${newId.name()}\n",
            worktreeEntry.newData!!.decodeToString()
        )
        val statFormatter = UnifiedDiffFormatter(UnifiedDiffOptions(stat = true))
        val stat = runUnderTest { statFormatter.formatToString(listOf(worktreeEntry)) }
        assertTrue("Bin " !in stat, stat)

        fixture.workTree.write("sub/.git/HEAD", "${oldId.name()}\n".encodeToByteArray())
        assertEquals(emptyList(), runUnderTest { service.indexToWorktree() })

        fixture.workTree.deleteRecursively("sub")
        val deleted = runUnderTest { service.indexToWorktree() }.single()
        assertEquals(DiffStatus.DELETED, deleted.status)
        val deletedText = runUnderTest { formatter.formatToString(listOf(deleted)) }
        assertTrue("deleted file mode 160000" in deletedText, deletedText)
        assertTrue("-Subproject commit ${oldId.name()}" in deletedText, deletedText)
        assertTrue("Binary files" !in deletedText, deletedText)
    }

    @Test
    fun symlinkDiffReadsRawTargetBytesWithoutUtf8Loss() {
        val fixture = Fixture()
        val rawTarget = byteArrayOf(0xFF.toByte(), 'x'.code.toByte(), 0xFE.toByte())
        fixture.workTree.writeSymbolicLinkBytes("link", rawTarget)
        val blobId = fixture.objects.insert(ObjectType.BLOB, rawTarget)
        fixture.repository.indexFile.update {
            DirCache(
                listOf(
                    DirCacheEntry(
                        path = "link",
                        objectId = blobId,
                        mode = FileMode.SYMLINK
                    ).withStat(
                        fixture.workTree.lastModified("link"),
                        fixture.workTree.size("link")
                    )
                )
            )
        }
        val service = DiffService(fixture.repository)

        assertEquals(emptyList(), runUnderTest { service.indexToWorktree() })

        val changedTarget = byteArrayOf(0xFF.toByte(), 'y'.code.toByte())
        fixture.workTree.writeSymbolicLinkBytes("link", changedTarget)
        val entry = runUnderTest { service.indexToWorktree() }.single()
        assertContentEquals(rawTarget, entry.oldData)
        assertContentEquals(changedTarget, entry.newData)
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, changedTarget),
            entry.newId
        )
    }

    @Test
    fun skipWorktreeAndAssumeUnchangedHideUnstagedEditsFromBothDiffModes() {
        val fixture = Fixture()
        fixture.workTree.write("skip.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("assume.txt", "one\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("."))
        val head = fixture.commit("base\n")

        fixture.workTree.write("skip.txt", "changed\n".encodeToByteArray())
        fixture.workTree.write("assume.txt", "changed\n".encodeToByteArray())
        fixture.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    when (entry.path) {
                        "skip.txt" -> copyEntry(entry, skipWorktree = true)
                        "assume.txt" -> copyEntry(entry, assumeValid = true)
                        else -> entry
                    }
                },
                version = 3
            )
        }

        val service = DiffService(fixture.repository)
        assertEquals(emptyList(), runUnderTest { service.indexToWorktree() })
        assertEquals(emptyList(), runUnderTest { service.commitToWorktree(head) })
    }

    private fun copyEntry(
        entry: DirCacheEntry,
        assumeValid: Boolean = entry.assumeValid,
        skipWorktree: Boolean = entry.skipWorktree
    ): DirCacheEntry = DirCacheEntry(
        pathBytes = entry.pathBytes,
        objectId = entry.objectId,
        mode = entry.mode,
        stage = entry.stage,
        ctimeSeconds = entry.ctimeSeconds,
        ctimeNanos = entry.ctimeNanos,
        mtimeSeconds = entry.mtimeSeconds,
        mtimeNanos = entry.mtimeNanos,
        dev = entry.dev,
        ino = entry.ino,
        uid = entry.uid,
        gid = entry.gid,
        size = entry.size,
        assumeValid = assumeValid,
        skipWorktree = skipWorktree,
        intentToAdd = entry.intentToAdd
    )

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
