package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.index.IndexExtension
import org.kgit.core.objects.FileMode
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class WorktreeUpdaterTest {
    @Test
    fun updatesAddedModifiedAndDeletedPathsAndFillsStatData() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)

        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "two\n"),
                TestFile.text("c.txt", "see\n"),
                TestFile.symlink("link", "a.txt"),
                TestFile.text("run.sh", "#!/bin/sh\n", executable = true)
            )
        )
        val result = runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals(4, result.updated)
        assertEquals(1, result.removed)
        assertEquals("two\n", fixture.read("a.txt"))
        assertFalse(fixture.exists("b.txt"))
        assertEquals("see\n", fixture.read("c.txt"))
        assertEquals("a.txt", fixture.workTree.readSymbolicLink("link"))
        assertTrue(fixture.workTree.isExecutable("run.sh"))

        val index = fixture.repository.indexFile.read()
        assertEquals(
            listOf("a.txt", "c.txt", "link", "run.sh"),
            index.entries.map { it.path }
        )
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "two\n".encodeToByteArray()),
            index.getEntry("a.txt")!!.objectId
        )
        assertEquals(FileMode.SYMLINK, index.getEntry("link")!!.mode)
        assertEquals(FileMode.EXECUTABLE_FILE, index.getEntry("run.sh")!!.mode)
        for (entry in index.entries) {
            assertEquals(0, entry.stage)
            assertTrue(entry.mtimeSeconds > 0, entry.toString())
            assertEquals(entry.mtimeSeconds, entry.ctimeSeconds)
            assertEquals(entry.size, fixture.workTree.size(entry.path))
        }
    }

    @Test
    fun preservesUnknownOptionalIndexExtensionsOnCheckout() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val extension = IndexExtension("ZZZZ", byteArrayOf(1, 2, 3))
        fixture.repository.indexFile.update { index ->
            DirCache(index.entries, index.version, listOf(extension))
        }
        val target = fixture.tree(listOf(TestFile.text("a.txt", "two\n")))

        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals(listOf(extension), fixture.repository.indexFile.read().extensions)
    }

    @Test
    fun preservesUnknownOptionalIndexExtensionsOnPathCheckout() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(TestFile.text("a.txt", "one\n"), TestFile.text("b.txt", "bee\n"))
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val extension = IndexExtension("ZZZZ", byteArrayOf(4, 5))
        fixture.repository.indexFile.update { index ->
            DirCache(index.entries, index.version, listOf(extension))
        }

        runUnderTest {
            WorktreeUpdater(fixture.repository).restorePaths(listOf("a.txt"))
        }

        assertEquals(listOf(extension), fixture.repository.indexFile.read().extensions)
    }

    @Test
    fun refusesLocalModificationsAndUntrackedCollisionsUnlessForced() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val changed = fixture.tree(
            listOf(
                TestFile.text("a.txt", "two\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val withUntracked = fixture.tree(
            listOf(
                TestFile.text("a.txt", "two\n"),
                TestFile.text("b.txt", "bee\n"),
                TestFile.text("u.txt", "committed\n")
            )
        )

        fixture.workTree.write("a.txt", "local\n".encodeToByteArray())
        val local = assertFailsWith<WorktreeConflictException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(changed) }
        }
        assertTrue(local.message!!.contains("local changes"))
        assertTrue(local.message!!.contains("a.txt"))
        assertEquals("local\n", fixture.read("a.txt"))

        runUnderTest {
            WorktreeUpdater(fixture.repository).updateToTree(
                changed,
                WorktreeUpdatePolicy(force = true)
            )
        }
        assertEquals("two\n", fixture.read("a.txt"))

        // Start from the base again and place an untracked file in the way.
        fixture.initialise(baseCommit, base)
        fixture.workTree.write("u.txt", "untracked\n".encodeToByteArray())
        fixture.workTree.write("unrelated.txt", "keep\n".encodeToByteArray())
        val untracked = assertFailsWith<WorktreeConflictException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(withUntracked) }
        }
        assertTrue(untracked.message!!.contains("untracked"))
        assertTrue(untracked.message!!.contains("u.txt"))
        assertEquals("untracked\n", fixture.read("u.txt"))

        runUnderTest {
            WorktreeUpdater(fixture.repository).updateToTree(
                withUntracked,
                WorktreeUpdatePolicy(force = true)
            )
        }
        assertEquals("committed\n", fixture.read("u.txt"))
        assertEquals("keep\n", fixture.read("unrelated.txt"))
    }

    @Test
    fun leavesLocalChangesAloneWhenTheirPathIsUnchangedBetweenTrees() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "updated\n")
            )
        )
        fixture.workTree.write("a.txt", "local\n".encodeToByteArray())

        val result = runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals(1, result.updated)
        assertEquals("local\n", fixture.read("a.txt"))
        assertEquals("updated\n", fixture.read("b.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "one\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )
        assertTrue(result.carriedOverLocalChanges.any { it.contains("a.txt") })
    }

    @Test
    fun preservesStagedChangesOnUnchangedPathsButForceDiscardsThem() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "updated\n")
            )
        )
        fixture.workTree.write("a.txt", "staged\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("a.txt"))

        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals("staged\n", fixture.read("a.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "staged\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )
        assertEquals("updated\n", fixture.read("b.txt"))

        runUnderTest {
            WorktreeUpdater(fixture.repository).updateToTree(
                target,
                WorktreeUpdatePolicy(force = true)
            )
        }
        assertEquals("one\n", fixture.read("a.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "one\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )
    }

    @Test
    fun refusesToDiscardAStagedDeletionWhenTheTargetChangesThePath() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.delete("a.txt")
        IndexOperations(fixture.repository).remove(listOf("a.txt"), cached = true)
        assertEquals(null, fixture.indexEntry("a.txt"))
        val target = fixture.tree(listOf(TestFile.text("a.txt", "two\n")))

        val refused = assertFailsWith<WorktreeConflictException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }
        }
        assertTrue(refused.message!!.contains("a.txt"))
        assertEquals(null, fixture.indexEntry("a.txt"))
        assertFalse(fixture.exists("a.txt"))

        runUnderTest {
            WorktreeUpdater(fixture.repository).updateToTree(
                target,
                WorktreeUpdatePolicy(force = true)
            )
        }
        assertEquals("two\n", fixture.read("a.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "two\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )
    }

    @Test
    fun forceUpdateClearsUnmergedEntriesAndTheirWorktreeFiles() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.write("conflict.txt", "conflicted\n".encodeToByteArray())
        val stageOne = DirCacheEntry(
            path = "conflict.txt",
            objectId = fixture.objects.insert(ObjectType.BLOB, "ours\n".encodeToByteArray()),
            mode = FileMode.REGULAR_FILE,
            stage = 1
        )
        val stageTwo = DirCacheEntry(
            path = "conflict.txt",
            objectId = fixture.objects.insert(ObjectType.BLOB, "theirs\n".encodeToByteArray()),
            mode = FileMode.REGULAR_FILE,
            stage = 2
        )
        fixture.repository.indexFile.update { DirCache(listOf(stageOne, stageTwo)) }

        val result = runUnderTest {
            WorktreeUpdater(fixture.repository).updateToTree(
                base,
                WorktreeUpdatePolicy(force = true)
            )
        }

        assertFalse(fixture.exists("conflict.txt"))
        assertTrue(fixture.repository.indexFile.read().entries.none { it.path == "conflict.txt" })
        assertEquals("one\n", fixture.read("a.txt"))
        assertTrue(result.updated >= 1)
    }

    @Test
    fun preservesUntrackedDirectoryContentsWhenAForceUpdateRemovesTheTrackedPath() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a", "tracked\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        // Replace the tracked file 'a' with a directory holding untracked data.
        fixture.workTree.delete("a")
        fixture.workTree.mkdirs("a")
        fixture.workTree.write("a/keep.txt", "keep\n".encodeToByteArray())
        val target = fixture.tree(listOf(TestFile.text("b.txt", "bee\n")))

        val result = runUnderTest {
            WorktreeUpdater(fixture.repository).updateToTree(
                target,
                WorktreeUpdatePolicy(force = true)
            )
        }

        assertFalse(fixture.exists("a") && fixture.workTree.isFile("a"))
        assertTrue(fixture.workTree.isDirectory("a"))
        assertEquals("keep\n", fixture.read("a/keep.txt"))
        assertEquals(null, fixture.indexEntry("a"))
        assertTrue(result.warnings.any { it.contains("a") }, result.warnings.toString())
    }

    @Test
    fun treatsAZeroStatIndexEntryWithMatchingContentAsClean() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        // Simulate reset --mixed: index ids/modes are right, stat data is zero.
        fixture.setMain(baseCommit)
        fixture.setIndex(base)
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("b.txt", "bee\n".encodeToByteArray())
        assertEquals(0L, fixture.indexEntry("a.txt")!!.size)

        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "two\n"),
                TestFile.text("b.txt", "bee\n")
            )
        )
        val result = runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals("two\n", fixture.read("a.txt"))
        assertEquals(1, result.updated)
        assertTrue(result.carriedOverLocalChanges.isEmpty(), result.carriedOverLocalChanges.toString())
    }

    @Test
    fun refusesToChangeTheWorktreeWhenTheIndexIsLocked() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(listOf(TestFile.text("a.txt", "two\n")))
        assertTrue(fixture.gitStore.createNew("index.lock", ByteArray(0)))

        try {
            assertFailsWith<org.kgit.core.index.IndexLockException> {
                runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }
            }
            assertEquals("one\n", fixture.read("a.txt"))
            assertEquals(
                fixture.objects.insert(ObjectType.BLOB, "one\n".encodeToByteArray()),
                fixture.indexEntry("a.txt")!!.objectId
            )
        } finally {
            fixture.gitStore.delete("index.lock")
        }
    }

    @Test
    fun changesFilesToSymlinksAndBack() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("target.txt", "target\n"),
                TestFile.text("x", "regular\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val linkTree = fixture.tree(
            listOf(
                TestFile.text("target.txt", "target\n"),
                TestFile.symlink("x", "target.txt")
            )
        )
        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(linkTree) }
        assertTrue(fixture.workTree.isSymbolicLink("x"))
        assertEquals("target.txt", fixture.workTree.readSymbolicLink("x"))
        assertEquals(FileMode.SYMLINK, fixture.indexEntry("x")!!.mode)

        fixture.setMain(fixture.commit(linkTree, listOf(baseCommit), message = "link"))
        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(base) }
        assertTrue(fixture.workTree.isFile("x"))
        assertEquals("regular\n", fixture.read("x"))
        assertEquals(FileMode.REGULAR_FILE, fixture.indexEntry("x")!!.mode)
    }

    @Test
    fun restoresPathsFromTheIndexAndFromATreeWithoutTouchingOtherFiles() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("dir/b.txt", "bee\n"),
                TestFile.text("dir/c.txt", "see\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.write("u.txt", "untracked\n".encodeToByteArray())

        fixture.workTree.write("a.txt", "changed\n".encodeToByteArray())
        fixture.workTree.delete("dir/b.txt")
        val updater = WorktreeUpdater(fixture.repository)
        runUnderTest { updater.restorePaths(listOf("a.txt", "dir")) }

        assertEquals("one\n", fixture.read("a.txt"))
        assertEquals("bee\n", fixture.read("dir/b.txt"))
        assertEquals("see\n", fixture.read("dir/c.txt"))
        assertEquals("untracked\n", fixture.read("u.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "one\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )

        val otherTree = fixture.tree(
            listOf(
                TestFile.text("a.txt", "other\n"),
                TestFile.text("dir/b.txt", "bee\n"),
                TestFile.text("dir/c.txt", "see\n")
            )
        )
        runUnderTest { updater.restorePaths(listOf("a.txt"), otherTree) }
        assertEquals("other\n", fixture.read("a.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "other\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )

        fixture.workTree.write("extra.txt", "extra\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("extra.txt"))
        assertNotNull(fixture.indexEntry("extra.txt"))
        // The path is staged but absent from the source tree. Git rejects the
        // pathspec rather than treating the index entry as a deletion.
        val notInSource = assertFailsWith<PathspecNotMatchedException> {
            runUnderTest { updater.restorePaths(listOf("extra.txt"), base) }
        }
        assertTrue(notInSource.message!!.contains("did not match"))
        assertEquals("extra\n", fixture.read("extra.txt"))
        assertNotNull(fixture.indexEntry("extra.txt"))

        val missing = assertFailsWith<PathspecNotMatchedException> {
            runUnderTest { updater.restorePaths(listOf("does-not-exist")) }
        }
        assertTrue(missing.message!!.contains("did not match"))
    }

    @Test
    fun treePathCheckoutWithDotKeepsStagedPathsMissingFromTheSource() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("dir/b.txt", "bee\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.write("staged-new.txt", "staged\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("staged-new.txt"))

        val restored = runUnderTest {
            WorktreeUpdater(fixture.repository)
                .restorePaths(listOf("."), baseCommit)
        }

        assertEquals(2, restored)
        assertEquals("staged\n", fixture.read("staged-new.txt"))
        assertNotNull(fixture.indexEntry("staged-new.txt"))
        assertEquals("one\n", fixture.read("a.txt"))
    }

    @Test
    fun pathRestoreKeepsUnselectedConflictStagesAndReplacesSelectedOnes() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("conflict.txt", "base\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val stage1 = DirCacheEntry(
            path = "conflict.txt",
            objectId = fixture.objects.insert(ObjectType.BLOB, "base\n".encodeToByteArray()),
            mode = FileMode.REGULAR_FILE,
            stage = 1
        )
        val stage2 = DirCacheEntry(
            path = "conflict.txt",
            objectId = fixture.objects.insert(ObjectType.BLOB, "ours\n".encodeToByteArray()),
            mode = FileMode.REGULAR_FILE,
            stage = 2
        )
        val stage3 = DirCacheEntry(
            path = "conflict.txt",
            objectId = fixture.objects.insert(ObjectType.BLOB, "theirs\n".encodeToByteArray()),
            mode = FileMode.REGULAR_FILE,
            stage = 3
        )
        fixture.repository.indexFile.update {
            DirCache(
                it.entries.filter { entry -> entry.path != "conflict.txt" } +
                    listOf(stage1, stage2, stage3)
            )
        }

        // Restoring an unrelated path must not collapse the conflict stages.
        runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("a.txt"), null) }
        val preserved = fixture.repository.indexFile.read().getEntries("conflict.txt")
        assertEquals(listOf(1, 2, 3), preserved.map { it.stage })
        assertEquals(
            listOf(stage1.objectId, stage2.objectId, stage3.objectId),
            preserved.map { it.objectId }
        )

        // Restoring the conflicted path itself replaces every stage with a
        // single stage-0 entry, like `git checkout <tree> -- <path>`.
        val resolved = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("conflict.txt", "resolved\n")
            )
        )
        runUnderTest {
            WorktreeUpdater(fixture.repository).restorePaths(listOf("conflict.txt"), resolved)
        }
        val replaced = fixture.repository.indexFile.read().getEntries("conflict.txt")
        assertEquals(listOf(0), replaced.map { it.stage })
        assertEquals("resolved\n", fixture.read("conflict.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "resolved\n".encodeToByteArray()),
            replaced.single().objectId
        )
    }

    @Test
    fun conflictStageRestoreWritesThatStageAndKeepsTheUnmergedIndex() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("conflict.txt", "base\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val stages = listOf(
            DirCacheEntry(
                path = "conflict.txt",
                objectId = fixture.objects.insert(ObjectType.BLOB, "base\n".encodeToByteArray()),
                mode = FileMode.REGULAR_FILE,
                stage = 1
            ),
            DirCacheEntry(
                path = "conflict.txt",
                objectId = fixture.objects.insert(ObjectType.BLOB, "ours\n".encodeToByteArray()),
                mode = FileMode.REGULAR_FILE,
                stage = 2
            ),
            DirCacheEntry(
                path = "conflict.txt",
                objectId = fixture.objects.insert(ObjectType.BLOB, "theirs\n".encodeToByteArray()),
                mode = FileMode.REGULAR_FILE,
                stage = 3
            )
        )
        fun installConflict() {
            fixture.repository.indexFile.update {
                DirCache(
                    it.entries.filter { entry -> entry.path != "conflict.txt" } + stages
                )
            }
        }

        installConflict()
        val ours = runUnderTest {
            WorktreeUpdater(fixture.repository)
                .restorePaths(listOf("conflict.txt"), stage = 2)
        }
        assertEquals(1, ours)
        assertEquals("ours\n", fixture.read("conflict.txt"))
        // `checkout --ours` only updates the working tree. The conflict stays
        // in the index until the user stages the chosen side.
        val afterOurs = fixture.repository.indexFile.read().getEntries("conflict.txt")
        assertEquals(listOf(1, 2, 3), afterOurs.map { it.stage })
        assertEquals(stages.map { it.objectId }, afterOurs.map { it.objectId })

        runUnderTest {
            WorktreeUpdater(fixture.repository).restorePaths(listOf("conflict.txt"), stage = 3)
        }
        assertEquals("theirs\n", fixture.read("conflict.txt"))
        val afterTheirs = fixture.repository.indexFile.read().getEntries("conflict.txt")
        assertEquals(listOf(1, 2, 3), afterTheirs.map { it.stage })
        assertEquals(stages.map { it.objectId }, afterTheirs.map { it.objectId })
        assertEquals("one\n", fixture.read("a.txt"))

        // A normal stage-0 path has no conflict stage: Git accepts the
        // pathspec but updates zero paths and leaves the index alone.
        val beforeUnmerged = fixture.repository.indexFile.read()
        assertEquals(
            0,
            runUnderTest {
                WorktreeUpdater(fixture.repository).restorePaths(listOf("a.txt"), stage = 2)
            }
        )
        assertEquals("one\n", fixture.read("a.txt"))
        assertEquals(beforeUnmerged, fixture.repository.indexFile.read())
    }

    @Test
    fun conflictStageRestoreFailsWhenTheRequestedStageDoesNotExist() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "one\n"),
                TestFile.text("deleted.txt", "base\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val baseBlob = fixture.objects.insert(ObjectType.BLOB, "base\n".encodeToByteArray())
        val theirsBlob = fixture.objects.insert(ObjectType.BLOB, "theirs\n".encodeToByteArray())
        // "deleted by us": stages 1 and 3 exist, stage 2 does not.
        val stages = listOf(
            DirCacheEntry(
                path = "deleted.txt",
                objectId = baseBlob,
                mode = FileMode.REGULAR_FILE,
                stage = 1
            ),
            DirCacheEntry(
                path = "deleted.txt",
                objectId = theirsBlob,
                mode = FileMode.REGULAR_FILE,
                stage = 3
            )
        )
        fixture.repository.indexFile.update {
            DirCache(
                it.entries.filter { entry -> entry.path != "deleted.txt" } + stages
            )
        }
        val before = fixture.repository.indexFile.read()

        val failure = assertFailsWith<WorktreeConflictException> {
            runUnderTest {
                WorktreeUpdater(fixture.repository).restorePaths(listOf("deleted.txt"), stage = 2)
            }
        }
        assertTrue(failure.message!!.contains("does not have our version"), failure.message)
        assertEquals(before, fixture.repository.indexFile.read())
        assertEquals("base\n", fixture.read("deleted.txt"))

        // The same path can still be checked out from the stage it does have.
        assertEquals(
            1,
            runUnderTest {
                WorktreeUpdater(fixture.repository).restorePaths(listOf("deleted.txt"), stage = 3)
            }
        )
        assertEquals("theirs\n", fixture.read("deleted.txt"))
        assertEquals(
            listOf(1, 3),
            fixture.repository.indexFile.read().getEntries("deleted.txt").map { it.stage }
        )
    }

    @Test
    fun restoresASubdirectoryPathspec() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("sub/a.txt", "a\n"),
                TestFile.text("sub/deep/b.txt", "b\n"),
                TestFile.text("other.txt", "other\n")
            )
        )
        val commit = fixture.commit(base, message = "base")
        fixture.initialise(commit, base)
        fixture.workTree.write("sub/a.txt", "changed\n".encodeToByteArray())
        fixture.workTree.write("sub/deep/b.txt", "changed\n".encodeToByteArray())

        runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("sub"), null) }

        assertEquals("a\n", fixture.read("sub/a.txt"))
        assertEquals("b\n", fixture.read("sub/deep/b.txt"))
        assertEquals("other\n", fixture.read("other.txt"))
    }

    @Test
    fun createsAnEmptyDirectoryForGitlinkEntries() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val nestedCommit = fixture.commit(base, message = "nested")
        val target = TreeBuilder(fixture.objects).writeTree(
            DirCache(
                listOf(
                    DirCacheEntry(
                        path = "a.txt",
                        objectId = fixture.objects.insert(
                            ObjectType.BLOB,
                            "a\n".encodeToByteArray()
                        ),
                        mode = FileMode.REGULAR_FILE
                    ),
                    DirCacheEntry(
                        path = "sub",
                        objectId = nestedCommit,
                        mode = FileMode.GITLINK
                    )
                )
            )
        )

        val result = runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertTrue(fixture.workTree.isDirectory("sub"))
        assertFalse(fixture.exists("sub/.git"))
        assertEquals(
            nestedCommit,
            fixture.repository.indexFile.read().getEntry("sub")!!.objectId
        )
        assertEquals(FileMode.GITLINK, fixture.indexEntry("sub")!!.mode)
        assertTrue(result.warnings.isEmpty(), result.warnings.joinToString())
    }

    @Test
    fun ignoresExecutableBitDifferencesWhenCoreFilemodeIsFalse() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.setExecutable("a.txt", true)
        fixture.repository.config.setString("core", null, "filemode", "false")
        val target = fixture.tree(listOf(TestFile.text("a.txt", "two\n")))

        val result = runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals(1, result.updated)
        assertEquals("two\n", fixture.read("a.txt"))
    }

    @Test
    fun overwritesIgnoredUntrackedFilesInsteadOfReportingACollision() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("ignored-file", "from target\n")
            )
        )
        fixture.workTree.write(".gitignore", "ignored*\n".encodeToByteArray())
        fixture.workTree.write("ignored-file", "local ignored\n".encodeToByteArray())

        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals("from target\n", fixture.read("ignored-file"))
    }

    @Test
    fun overwritesADirectoryThatContainsOnlyIgnoredUntrackedFiles() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("dir", "from target\n")
            )
        )
        fixture.workTree.write(".gitignore", "*.tmp\n".encodeToByteArray())
        fixture.workTree.write("dir/ignored.tmp", "ignored\n".encodeToByteArray())

        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals("from target\n", fixture.read("dir"))
        assertFalse(fixture.exists("dir/ignored.tmp"))
    }

    @Test
    fun stillRefusesADirectoryThatAlsoContainsNonIgnoredUntrackedFiles() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("dir", "from target\n")
            )
        )
        fixture.workTree.write(".gitignore", "*.tmp\n".encodeToByteArray())
        fixture.workTree.write("dir/ignored.tmp", "ignored\n".encodeToByteArray())
        fixture.workTree.write("dir/keep.txt", "keep\n".encodeToByteArray())

        val failure = assertFailsWith<WorktreeConflictException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }
        }
        assertTrue(failure.message!!.contains("untracked"), failure.message)
        assertTrue(fixture.exists("dir/keep.txt"))
        assertTrue(fixture.exists("dir/ignored.tmp"))
    }

    @Test
    fun explicitPathCheckoutReplacesANonEmptyDirectoryWithTheTrackedFile() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("f", "tracked\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.delete("f")
        fixture.workTree.write("f/block.txt", "blocking\n".encodeToByteArray())

        val restored = runUnderTest {
            WorktreeUpdater(fixture.repository)
                .restorePaths(listOf("f"), baseCommit)
        }

        assertEquals(1, restored)
        assertEquals("tracked\n", fixture.read("f"))
        assertFalse(fixture.exists("f/block.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "tracked\n".encodeToByteArray()),
            fixture.indexEntry("f")!!.objectId
        )
    }

    @Test
    fun ignoreCaseCheckoutRenamesACaseOnlyPathWithoutDuplicatingTheIndex() {
        val fixture = WorktreeFixture(ignoreCase = true)
        val base = fixture.tree(listOf(TestFile.text("File.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)

        val target = fixture.tree(listOf(TestFile.text("file.txt", "two\n")))
        val result = runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals(1, result.updated)
        // The old spelling is deleted rather than overwritten in place, so the
        // worktree and index both end up with the target spelling.
        assertFalse(fixture.exists("File.txt"))
        assertEquals("two\n", fixture.read("file.txt"))
        assertEquals(
            listOf("file.txt"),
            fixture.repository.indexFile.read().entries.map { it.path }
        )
        assertEquals(target, TreeBuilder(fixture.objects).writeTree(fixture.repository.indexFile.read()))
    }

    @Test
    fun ignoreCaseCheckoutRenamesAPathEvenWhenTheContentIsIdentical() {
        val fixture = WorktreeFixture(ignoreCase = true)
        val base = fixture.tree(listOf(TestFile.text("File.txt", "same\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)

        val target = fixture.tree(listOf(TestFile.text("file.txt", "same\n")))
        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertFalse(fixture.exists("File.txt"))
        assertEquals("same\n", fixture.read("file.txt"))
        assertEquals(
            listOf("file.txt"),
            fixture.repository.indexFile.read().entries.map { it.path }
        )
    }

    @Test
    fun ignoreCaseCheckoutRefusesToOverwriteLocalChangesOnACaseOnlyRename() {
        val fixture = WorktreeFixture(ignoreCase = true)
        val base = fixture.tree(listOf(TestFile.text("File.txt", "one\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.workTree.write("File.txt", "local\n".encodeToByteArray())

        val target = fixture.tree(listOf(TestFile.text("file.txt", "two\n")))
        val failure = assertFailsWith<WorktreeConflictException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }
        }
        assertTrue(failure.message!!.contains("File.txt"), failure.message)
        assertEquals("local\n", fixture.read("File.txt"))
        assertEquals(
            listOf("File.txt"),
            fixture.repository.indexFile.read().entries.map { it.path }
        )
    }

    @Test
    fun forceResetLeavesSkipWorktreeEntriesAbsentAndKeepsTheirFlags() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("f", "one\n"),
                TestFile.text("deep/x", "one\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.setIndexFlags(setOf("f", "deep/x"), skipWorktree = true)
        fixture.workTree.delete("f")
        fixture.workTree.delete("deep/x")
        val before = fixture.repository.indexFile.read()

        val result = runUnderTest {
            WorktreeUpdater(fixture.repository)
                .updateToTree(base, WorktreeUpdatePolicy(force = true))
        }

        // Only the non-skipped path is written by the force update.
        assertEquals(1, result.updated)
        assertEquals(0, result.removed)
        assertFalse(fixture.exists("f"))
        assertFalse(fixture.exists("deep/x"))
        val after = fixture.repository.indexFile.read()
        for (path in listOf("f", "deep/x")) {
            val entry = after.getEntry(path)!!
            assertTrue(entry.skipWorktree, path)
            assertEquals(before.getEntry(path)!!.objectId, entry.objectId, path)
        }

        // Local content on a skipped path is never overwritten.
        fixture.workTree.write("f", "local\n".encodeToByteArray())
        runUnderTest {
            WorktreeUpdater(fixture.repository)
                .updateToTree(base, WorktreeUpdatePolicy(force = true))
        }
        assertEquals("local\n", fixture.read("f"))
        assertTrue(fixture.indexEntry("f")!!.skipWorktree)
    }

    @Test
    fun checkoutUpdatesSkipWorktreeIndexEntriesWithoutTouchingTheWorktree() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("f", "one\n"),
                TestFile.text("deep/x", "one\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("b.txt", "b\n"),
                TestFile.text("f", "two\n"),
                TestFile.text("deep/x", "two\n")
            )
        )
        fixture.setIndexFlags(setOf("f", "deep/x"), skipWorktree = true)
        fixture.workTree.write("f", "local\n".encodeToByteArray())
        fixture.workTree.write("deep/x", "local\n".encodeToByteArray())

        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals("local\n", fixture.read("f"))
        assertEquals("local\n", fixture.read("deep/x"))
        assertEquals("b\n", fixture.read("b.txt"))
        val expectedBlob = fixture.objects.insert(
            ObjectType.BLOB,
            "two\n".encodeToByteArray()
        )
        for (path in listOf("f", "deep/x")) {
            val entry = fixture.indexEntry(path)!!
            assertTrue(entry.skipWorktree, path)
            assertEquals(expectedBlob, entry.objectId, path)
        }
    }

    @Test
    fun pathCheckoutSkipsSkipWorktreeEntries() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("f", "one\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.setIndexFlags(setOf("f"), skipWorktree = true)
        fixture.workTree.write("a.txt", "local\n".encodeToByteArray())
        fixture.workTree.write("f", "local\n".encodeToByteArray())

        val restored = runUnderTest {
            WorktreeUpdater(fixture.repository).restorePaths(listOf("."), null)
        }

        assertEquals(1, restored)
        assertEquals("a\n", fixture.read("a.txt"))
        assertEquals("local\n", fixture.read("f"))
        assertTrue(fixture.indexEntry("f")!!.skipWorktree)

        // A pathspec that selects only skip-worktree paths is not a match, as
        // in Git, and must not write the skipped file.
        assertFailsWith<PathspecNotMatchedException> {
            runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("f"), null) }
        }
        assertEquals("local\n", fixture.read("f"))
        assertTrue(fixture.indexEntry("f")!!.skipWorktree)

        fixture.workTree.write("f", "local2\n".encodeToByteArray())
        val fromTree = runUnderTest {
            WorktreeUpdater(fixture.repository)
                .restorePaths(listOf("."), baseCommit)
        }
        assertEquals(1, fromTree)
        assertEquals("local2\n", fixture.read("f"))
        assertTrue(fixture.indexEntry("f")!!.skipWorktree)
    }

    @Test
    fun checkoutAndResetRestoreAssumeUnchangedContentAndKeepTheFlag() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("f", "one\n")
            )
        )
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        fixture.setIndexFlags(setOf("f"), assumeValid = true)
        fixture.workTree.write("f", "local\n".encodeToByteArray())

        runUnderTest {
            WorktreeUpdater(fixture.repository)
                .updateToTree(base, WorktreeUpdatePolicy(force = true))
        }

        assertEquals("one\n", fixture.read("f"))
        val afterReset = fixture.indexEntry("f")!!
        assertTrue(afterReset.assumeValid)
        assertFalse(afterReset.skipWorktree)

        fixture.workTree.write("f", "local2\n".encodeToByteArray())
        runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("f"), null) }

        assertEquals("one\n", fixture.read("f"))
        val afterRestore = fixture.indexEntry("f")!!
        assertTrue(afterRestore.assumeValid)
    }

    @Test
    fun pathCheckoutKeepsIntentToAddFromTheIndexAndClearsItForTreeContent() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val empty = fixture.objects.insert(ObjectType.BLOB, ByteArray(0))
        fixture.repository.indexFile.update { index ->
            DirCache(
                index.entries + DirCacheEntry(
                    path = "n",
                    objectId = empty,
                    mode = FileMode.REGULAR_FILE,
                    intentToAdd = true
                ),
                version = 3
            )
        }
        fixture.workTree.write("n", "draft\n".encodeToByteArray())

        // Restoring from the index writes the empty intent-to-add blob but
        // keeps the intent flag, so the path is still not staged content.
        runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("n"), null) }
        assertEquals("", fixture.read("n"))
        assertTrue(fixture.indexEntry("n")!!.intentToAdd)

        val target = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("n", "committed\n")
            )
        )
        runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("n"), target) }

        assertEquals("committed\n", fixture.read("n"))
        assertFalse(fixture.indexEntry("n")!!.intentToAdd)
    }

    private fun WorktreeFixture.setIndexFlags(
        paths: Set<String>,
        assumeValid: Boolean = false,
        skipWorktree: Boolean = false
    ) {
        repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    if (entry.path in paths) {
                        entry.withFlags(
                            assumeValid = assumeValid,
                            skipWorktree = skipWorktree
                        )
                    } else {
                        entry
                    }
                },
                version = 3,
                extensions = index.extensions
            )
        }
    }
}
