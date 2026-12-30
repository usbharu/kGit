package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.index.IndexExtension
import org.kgit.core.objects.FileMode
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class ResetServiceTest {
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

        fun service() = ResetService(base.repository)
        fun aBlob(text: String) =
            base.objects.insert(ObjectType.BLOB, text.encodeToByteArray())
    }

    @Test
    fun softResetOnlyMovesTheBranch() {
        val fixture = Fixture()
        val result = runUnderTest { fixture.service().reset(
            ResetMode.SOFT,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }

        assertEquals(fixture.commitA, fixture.base.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(fixture.commitA, fixture.base.headId())
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals(fixture.aBlob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertEquals(0, result.updated)
        assertEquals(0, result.removed)
        assertTrue(
            fixture.base.gitStore.read("logs/HEAD").decodeToString()
                .contains("reset: moving to HEAD~1")
        )
        assertTrue(
            fixture.base.gitStore.read("logs/refs/heads/main").decodeToString()
                .contains("reset: moving to HEAD~1")
        )
    }

    @Test
    fun mixedResetRebuildsTheIndexAndLeavesTheWorkingTree() {
        val fixture = Fixture()
        fixture.service().reset(ResetMode.SOFT, fixture.commitA, "HEAD~1", fixture.base.ident)

        val result = runUnderTest { fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitA,
            "HEAD",
            fixture.base.ident
        ) }

        assertEquals(fixture.commitA, fixture.base.headId())
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals(fixture.aBlob("A\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertEquals(null, fixture.base.indexEntry("c.txt"))
        assertTrue(result.unstaged.any { it == "M\ta.txt" }, result.unstaged.toString())
    }

    @Test
    fun mixedResetInheritsSkipWorktreeAndAssumeUnchangedFlags() {
        val fixture = Fixture()
        val index = fixture.base.repository.indexFile.read()
        fixture.base.repository.indexFile.update { current ->
            DirCache(
                current.entries.map { entry ->
                    when (entry.path) {
                        "a.txt" -> entry.withFlags(skipWorktree = true)
                        "b.txt" -> entry.withFlags(assumeValid = true)
                        else -> entry
                    }
                },
                version = 3
            )
        }
        assertEquals(3, index.size)

        runUnderTest { fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }

        val after = fixture.base.repository.indexFile.read()
        assertTrue(after.getEntry("a.txt")!!.skipWorktree)
        assertFalse(after.getEntry("a.txt")!!.assumeValid)
        assertTrue(after.getEntry("b.txt")!!.assumeValid)
        assertFalse(after.getEntry("b.txt")!!.skipWorktree)
    }

    @Test
    fun mixedResetClearsAssumeUnchangedOnContentOrModeChangeAndKeepsSkipWorktree() {
        val base = WorktreeFixture()
        val oldTree = base.tree(
            listOf(
                TestFile.text("content.txt", "old\n"),
                TestFile.text("mode.txt", "same\n"),
                TestFile.text("same.txt", "same\n"),
                TestFile.text("skip.txt", "old\n")
            )
        )
        val oldCommit = base.commit(oldTree, message = "old")
        val newTree = base.tree(
            listOf(
                TestFile.text("content.txt", "new\n"),
                TestFile.text("mode.txt", "same\n", executable = true),
                TestFile.text("same.txt", "same\n"),
                TestFile.text("skip.txt", "new\n")
            )
        )
        val newCommit = base.commit(newTree, listOf(oldCommit), message = "new")
        base.initialise(newCommit, newTree)
        base.repository.indexFile.update { current ->
            DirCache(
                current.entries.map { entry ->
                    when (entry.path) {
                        "content.txt", "mode.txt", "same.txt" ->
                            entry.withFlags(assumeValid = true, skipWorktree = true)
                        "skip.txt" -> entry.withFlags(skipWorktree = true)
                        else -> entry
                    }
                },
                version = 3
            )
        }

        runUnderTest {
            ResetService(base.repository).reset(
                ResetMode.MIXED,
                oldCommit,
                "HEAD~1",
                base.ident
            )
        }

        val after = base.repository.indexFile.read()
        val contentChanged = after.getEntry("content.txt")!!
        assertFalse(contentChanged.assumeValid)
        assertTrue(contentChanged.skipWorktree)
        val modeChanged = after.getEntry("mode.txt")!!
        assertFalse(modeChanged.assumeValid)
        assertTrue(modeChanged.skipWorktree)
        val unchanged = after.getEntry("same.txt")!!
        assertTrue(unchanged.assumeValid)
        assertTrue(unchanged.skipWorktree)
        val skipOnly = after.getEntry("skip.txt")!!
        assertFalse(skipOnly.assumeValid)
        assertTrue(skipOnly.skipWorktree)
    }

    @Test
    fun mixedResetDropsFlaggedEntryMissingFromTheTargetTree() {
        val fixture = Fixture()
        fixture.base.repository.indexFile.update { current ->
            DirCache(
                current.entries.map { entry ->
                    if (entry.path == "c.txt") entry.withFlags(skipWorktree = true) else entry
                },
                version = 3
            )
        }

        runUnderTest { fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }

        assertNull(fixture.base.repository.indexFile.read().getEntry("c.txt"))
        assertFalse(fixture.base.repository.indexFile.read().getEntry("a.txt")!!.skipWorktree)
    }

    @Test
    fun mixedAndPathspecResetPreserveUnknownOptionalIndexExtensions() {
        val fixture = Fixture()
        val extension = IndexExtension("ZZZZ", byteArrayOf(7, 8))
        fixture.base.repository.indexFile.update { index ->
            DirCache(index.entries, index.version, listOf(extension))
        }

        runUnderTest { fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }
        assertEquals(listOf(extension), fixture.base.repository.indexFile.read().extensions)

        runUnderTest { fixture.service().resetPaths("HEAD", listOf("a.txt")) }
        assertEquals(listOf(extension), fixture.base.repository.indexFile.read().extensions)
    }

    @Test
    fun pathspecResetRestoresOnlySelectedIndexEntriesAndKeepsTheWorktree() {
        val fixture = Fixture()
        val head = fixture.base.headId()
        fixture.base.workTree.write("a.txt", "local\n".encodeToByteArray())
        IndexOperations(fixture.base.repository).add(listOf("a.txt"))
        assertEquals(
            fixture.aBlob("local\n"),
            fixture.base.indexEntry("a.txt")!!.objectId
        )

        val result = runUnderTest { fixture.service().resetPaths("HEAD", listOf("a.txt")) }

        assertEquals(head, fixture.base.headId())
        assertEquals(fixture.commitB, fixture.base.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(fixture.aBlob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertEquals("local\n", fixture.base.read("a.txt"))
        assertEquals(1, result.updated)
        assertEquals(0, result.removed)
        assertTrue(result.unstaged.any { it == "M\ta.txt" }, result.unstaged.toString())
    }

    @Test
    fun pathspecResetRemovesAStagedAdditionAndCanUseAnotherTree() {
        val fixture = Fixture()
        fixture.base.workTree.write("new.txt", "new\n".encodeToByteArray())
        IndexOperations(fixture.base.repository).add(listOf("new.txt"))
        assertEquals(
            fixture.aBlob("new\n"),
            fixture.base.indexEntry("new.txt")!!.objectId
        )

        val removed = runUnderTest { fixture.service().resetPaths("HEAD", listOf("new.txt")) }
        assertEquals(1, removed.removed)
        assertEquals(null, fixture.base.indexEntry("new.txt"))
        assertEquals("new\n", fixture.base.read("new.txt"))
        assertEquals(fixture.commitB, fixture.base.headId())

        val older = runUnderTest { fixture.service().resetPaths("HEAD~1", listOf("a.txt")) }
        assertEquals(fixture.commitB, fixture.base.headId())
        assertEquals(fixture.aBlob("A\n"), fixture.base.indexEntry("a.txt")!!.objectId)
    }

    @Test
    fun pathspecResetReplacesFileAndDirectoryEntriesInBothDirections() {
        // HEAD has `a/b`, the index has a file `a`: resetting `a/b` must drop
        // the conflicting ancestor before restoring the nested path.
        val nestedHead = WorktreeFixture()
        val nestedTree = nestedHead.tree(
            listOf(TestFile.text("a/b", "nested\n"), TestFile.text("keep.txt", "keep\n"))
        )
        val nestedCommit = nestedHead.commit(nestedTree, message = "nested")
        nestedHead.initialise(nestedCommit, nestedTree)
        val fileBlob = nestedHead.objects.insert(
            ObjectType.BLOB,
            "file\n".encodeToByteArray()
        )
        nestedHead.repository.indexFile.update {
            DirCache(
                it.entries.filter { entry -> entry.path != "a/b" } +
                    DirCacheEntry(
                        path = "a",
                        objectId = fileBlob,
                        mode = FileMode.REGULAR_FILE
                    )
            )
        }

        val restoredNested = runUnderTest {
            ResetService(nestedHead.repository)
                .resetPaths("HEAD", listOf("a/b"))
        }

        assertNull(nestedHead.indexEntry("a"))
        assertEquals(
            nestedHead.objects.insert(ObjectType.BLOB, "nested\n".encodeToByteArray()),
            nestedHead.indexEntry("a/b")!!.objectId
        )
        assertEquals(1, restoredNested.updated)
        assertEquals(1, restoredNested.removed)

        // The opposite direction: HEAD has a file `a`, the index has `a/b`.
        val fileHead = WorktreeFixture()
        val fileTree = fileHead.tree(
            listOf(TestFile.text("a", "file\n"), TestFile.text("keep.txt", "keep\n"))
        )
        val fileCommit = fileHead.commit(fileTree, message = "file")
        fileHead.initialise(fileCommit, fileTree)
        val nestedBlob = fileHead.objects.insert(
            ObjectType.BLOB,
            "nested\n".encodeToByteArray()
        )
        fileHead.repository.indexFile.update {
            DirCache(
                it.entries.filter { entry -> entry.path != "a" } +
                    DirCacheEntry(
                        path = "a/b",
                        objectId = nestedBlob,
                        mode = FileMode.REGULAR_FILE
                    )
            )
        }

        val restoredFile = runUnderTest {
            ResetService(fileHead.repository)
                .resetPaths("HEAD", listOf("a"))
        }

        assertNull(fileHead.indexEntry("a/b"))
        assertEquals(
            fileHead.objects.insert(ObjectType.BLOB, "file\n".encodeToByteArray()),
            fileHead.indexEntry("a")!!.objectId
        )
        assertEquals(1, restoredFile.updated)
        assertEquals(1, restoredFile.removed)
    }

    @Test
    fun pathspecResetWithNoMatchingPathIsANoOp() {
        val fixture = Fixture()
        val head = fixture.base.headId()

        val result = runUnderTest { fixture.service().resetPaths("HEAD", listOf("does-not-exist")) }

        assertEquals(0, result.updated)
        assertEquals(0, result.removed)
        assertEquals(head, fixture.base.headId())
        assertEquals(fixture.aBlob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
    }

    @Test
    fun hardResetRestoresTheWorkingTreeAndPreservesUnrelatedUntrackedFiles() {
        val fixture = Fixture()
        fixture.base.workTree.write("a.txt", "modified\n".encodeToByteArray())
        fixture.base.workTree.delete("b.txt")
        fixture.base.workTree.write("untracked.txt", "keep\n".encodeToByteArray())

        val result = runUnderTest { fixture.service().reset(
            ResetMode.HARD,
            fixture.commitB,
            "main",
            fixture.base.ident
        ) }

        assertEquals(fixture.commitB, fixture.base.headId())
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals("B\n", fixture.base.read("b.txt"))
        assertEquals("C\n", fixture.base.read("c.txt"))
        assertEquals("keep\n", fixture.base.read("untracked.txt"))
        assertEquals(fixture.aBlob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertTrue(result.message!!.startsWith("HEAD is now at "))
    }

    @Test
    fun resetToHeadUnstagesAStagedChange() {
        val fixture = Fixture()
        fixture.base.workTree.write("a.txt", "staged\n".encodeToByteArray())
        IndexOperations(fixture.base.repository).add(listOf("a.txt"))
        assertEquals(fixture.aBlob("staged\n"), fixture.base.indexEntry("a.txt")!!.objectId)

        val result = runUnderTest { fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitB,
            "HEAD",
            fixture.base.ident
        ) }

        assertEquals(fixture.aBlob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertEquals("staged\n", fixture.base.read("a.txt"))
        assertTrue(result.unstaged.any { it == "M\ta.txt" })
    }

    @Test
    fun hardResetRefusesFlaggedLocalChangesWhenTheTargetChangesTheirPath() {
        for (skipWorktree in listOf(true, false)) {
            val fixture = Fixture()
            fixture.base.repository.indexFile.update { index ->
                DirCache(
                    index.entries.map { entry ->
                        if (entry.path != "a.txt") {
                            entry
                        } else {
                            entry.withFlags(
                                assumeValid = !skipWorktree,
                                skipWorktree = skipWorktree
                            )
                        }
                    },
                    version = 3
                )
            }
            fixture.base.workTree.write("a.txt", "local\n".encodeToByteArray())
            val indexBefore = fixture.base.repository.indexFile.read()
            val blobBefore = fixture.base.indexEntry("a.txt")!!.objectId

            val failure = assertFailsWith<ResetNotUpToDateException> {
                runUnderTest { fixture.service().reset(
                    ResetMode.HARD,
                    fixture.commitA,
                    "HEAD~1",
                    fixture.base.ident
                ) }
            }

            assertEquals("a.txt", failure.path)
            assertEquals(
                "Entry 'a.txt' not uptodate. Cannot merge.",
                failure.message
            )
            assertEquals(fixture.commitB, fixture.base.headId())
            assertEquals("local\n", fixture.base.read("a.txt"))
            assertEquals(blobBefore, fixture.base.indexEntry("a.txt")!!.objectId)
            assertEquals(indexBefore.entries, fixture.base.repository.indexFile.read().entries)
            assertTrue(fixture.base.exists("c.txt"))
            assertFalse(fixture.base.gitStore.isFile("ORIG_HEAD"))
        }
    }


    @Test
    fun hardResetOnADetachedHeadDoesNotMoveTheBranch() {
        val fixture = Fixture()
        fixture.base.setDetached(fixture.commitB)

        runUnderTest { fixture.service().reset(
            ResetMode.HARD,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }

        assertEquals(fixture.commitA, fixture.base.headId())
        assertEquals(fixture.commitB, fixture.base.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals("A\n", fixture.base.read("a.txt"))
        assertFalse(fixture.base.exists("c.txt"))
    }

    @Test
    fun softResetRefusesAnUnmergedIndexWithoutMovingHead() {
        val fixture = Fixture()
        val stageOne = DirCacheEntry(
            path = "a.txt",
            objectId = fixture.aBlob("ours\n"),
            mode = FileMode.REGULAR_FILE,
            stage = 1
        )
        val stageTwo = DirCacheEntry(
            path = "a.txt",
            objectId = fixture.aBlob("theirs\n"),
            mode = FileMode.REGULAR_FILE,
            stage = 2
        )
        fixture.base.repository.indexFile.update { DirCache(listOf(stageOne, stageTwo)) }

        assertFailsWith<IllegalStateException> {
            runUnderTest { fixture.service().reset(ResetMode.SOFT, fixture.commitA, "HEAD~1", fixture.base.ident) }
        }
        assertEquals(fixture.commitB, fixture.base.headId())
        assertEquals(2, fixture.base.repository.indexFile.read().size)
    }

    @Test
    fun mixedResetDoesNotMoveHeadWhenTheIndexCannotBeLocked() {
        val fixture = Fixture()
        val originalIndex = fixture.base.repository.indexFile.read()
        assertTrue(fixture.base.gitStore.createNew("index.lock", ByteArray(0)))
        try {
            assertFailsWith<org.kgit.core.index.IndexLockException> {
                runUnderTest { fixture.service().reset(
                    ResetMode.MIXED,
                    fixture.commitA,
                    "HEAD~1",
                    fixture.base.ident
                ) }
            }
            assertEquals(fixture.commitB, fixture.base.headId())
            assertEquals(
                fixture.commitB,
                fixture.base.repository.refDatabase.resolve("refs/heads/main")
            )
            assertEquals(originalIndex, fixture.base.repository.indexFile.read())
            val reflog = if (fixture.base.gitStore.isFile("logs/HEAD")) {
                fixture.base.gitStore.read("logs/HEAD").decodeToString()
            } else {
                ""
            }
            assertFalse(reflog.contains("reset: moving to"), reflog)
        } finally {
            fixture.base.gitStore.delete("index.lock")
        }
    }

    @Test
    fun hardResetPreservesUntrackedDirectoryContentsAtARemovedTrackedPath() {
        val fixture = Fixture()
        fixture.base.workTree.delete("a.txt")
        fixture.base.workTree.mkdirs("a.txt")
        fixture.base.workTree.write("a.txt/keep.txt", "keep\n".encodeToByteArray())

        // commitA has a.txt as a file; targeting a tree without it must not
        // recursively delete the untracked directory contents.
        val treeWithoutA = fixture.base.tree(
            listOf(TestFile.text("b.txt", "B\n"))
        )
        val commitWithoutA = fixture.base.commit(
            treeWithoutA,
            listOf(fixture.commitA),
            message = "remove a"
        )
        runUnderTest { fixture.service().reset(
            ResetMode.HARD,
            commitWithoutA,
            "remove-a",
            fixture.base.ident
        ) }

        assertTrue(fixture.base.workTree.isDirectory("a.txt"))
        assertEquals("keep\n", fixture.base.read("a.txt/keep.txt"))
        assertEquals(null, fixture.base.indexEntry("a.txt"))
    }

    private fun installConflictedMerge(fixture: Fixture) {
        fixture.base.gitStore.write(
            "MERGE_HEAD",
            "${fixture.commitA.name()}\n".encodeToByteArray()
        )
        fixture.base.gitStore.write(
            "MERGE_MSG",
            "Merge branch 'stale'\n".encodeToByteArray()
        )
        fixture.base.gitStore.write(
            "ORIG_HEAD",
            "${fixture.commitB.name()}\n".encodeToByteArray()
        )
        val base = fixture.aBlob("base\n")
        val ours = fixture.aBlob("ours\n")
        val theirs = fixture.aBlob("theirs\n")
        fixture.base.repository.indexFile.update {
            DirCache(
                listOf(
                    DirCacheEntry("a.txt", base, FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("a.txt", ours, FileMode.REGULAR_FILE, stage = 2),
                    DirCacheEntry("a.txt", theirs, FileMode.REGULAR_FILE, stage = 3)
                )
            )
        }
    }

    @Test
    fun softResetWritesOrigHeadButRefusesToLeaveAnUnresolvedMerge() {
        val fixture = Fixture()
        installConflictedMerge(fixture)

        assertFailsWith<IllegalStateException> {
            runUnderTest { fixture.service().reset(ResetMode.SOFT, fixture.commitA, "HEAD~1", fixture.base.ident) }
        }
        assertEquals(fixture.commitB, fixture.base.headId())
        assertTrue(fixture.base.gitStore.isFile("MERGE_HEAD"))
        assertTrue(fixture.base.repository.indexFile.read().entries.any { it.stage != 0 })

        fixture.base.gitStore.delete("MERGE_HEAD")
        fixture.base.gitStore.delete("MERGE_MSG")
        fixture.base.setIndex(fixture.treeB)
        val result = runUnderTest { fixture.service().reset(
            ResetMode.SOFT,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }
        assertEquals(fixture.commitB, result.previousHead)
        assertEquals(
            fixture.commitB,
            ObjectId.fromString(fixture.base.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
        assertFalse(fixture.base.gitStore.isFile("MERGE_MSG"))
    }

    @Test
    fun mixedAndHardResetsClearMergeParentsAndRecordOrigHead() {
        for (mode in listOf(ResetMode.MIXED, ResetMode.HARD)) {
            val fixture = Fixture()
            installConflictedMerge(fixture)

            val result = runUnderTest { fixture.service().reset(
                mode,
                fixture.commitB,
                "main",
                fixture.base.ident
            ) }

            assertEquals(fixture.commitB, result.previousHead)
            assertEquals(
                fixture.commitB,
                ObjectId.fromString(
                    fixture.base.gitStore.read("ORIG_HEAD").decodeToString().trim()
                )
            )
            assertFalse(fixture.base.gitStore.isFile("MERGE_HEAD"))
            assertFalse(fixture.base.gitStore.isFile("MERGE_MSG"))
            assertFalse(fixture.base.gitStore.isFile("MERGE_MODE"))
            assertTrue(fixture.base.repository.indexFile.read().entries.none { it.stage != 0 })

            fixture.base.workTree.write("after-reset.txt", "after\n".encodeToByteArray())
            IndexOperations(fixture.base.repository).add(listOf("after-reset.txt"))
            val commit = runUnderTest { CommitService(fixture.base.repository).commit(
                author = fixture.base.ident,
                committer = fixture.base.ident,
                messageBytes = "after reset\n".encodeToByteArray()
            ) }
            assertEquals(listOf(fixture.commitB), commit.parents)
        }
    }

    @Test
    fun detachedHardResetAlsoWritesOrigHeadAndClearsMergeFiles() {
        val fixture = Fixture()
        fixture.base.setDetached(fixture.commitB)
        installConflictedMerge(fixture)

        runUnderTest { fixture.service().reset(
            ResetMode.HARD,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        ) }

        assertEquals(fixture.commitB, fixture.base.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(
            fixture.commitB,
            ObjectId.fromString(fixture.base.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
        assertFalse(fixture.base.gitStore.isFile("MERGE_HEAD"))
    }
}
