package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.repo.DirectRef
import org.kgit.core.repo.SymbolicRef
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class CheckoutServiceTest {
    private class Fixture {
        val base = WorktreeFixture()
        val treeA = base.tree(
            listOf(
                TestFile.text("a.txt", "A\n"),
                TestFile.text("shared.txt", "shared\n")
            )
        )
        val commitA = base.commit(treeA, message = "A")
        val treeB = base.tree(
            listOf(
                TestFile.text("a.txt", "B\n"),
                TestFile.text("shared.txt", "shared\n"),
                TestFile.text("b.txt", "b\n")
            )
        )
        val commitB = base.commit(treeB, listOf(commitA), message = "B")
        val treeC = base.tree(
            listOf(
                TestFile.text("a.txt", "C\n"),
                TestFile.text("shared.txt", "shared\n"),
                TestFile.text("c.txt", "c\n"),
                TestFile.text("run.sh", "#!/bin/sh\n", executable = true),
                TestFile.symlink("link", "a.txt")
            )
        )
        val commitC = base.commit(treeC, listOf(commitA), message = "C")

        init {
            base.initialise(commitB, treeB)
            base.setBranch("side", commitC)
        }

        fun service() = CheckoutService(base.repository)
    }

    @Test
    fun successfulBranchAndDetachedCheckoutsClearTheMergeState() {
        val fixture = Fixture()
        val service = fixture.service()
        writeMergeState(fixture, fixture.commitC)

        runUnderTest { service.checkoutBranch("side", ident = fixture.base.ident) }

        assertFalse(fixture.base.gitStore.isFile("MERGE_HEAD"))
        assertFalse(fixture.base.gitStore.isFile("MERGE_MSG"))
        assertFalse(fixture.base.gitStore.isFile("MERGE_MODE"))
        assertFalse(fixture.base.gitStore.isFile("AUTO_MERGE"))
        assertTrue(fixture.base.gitStore.isFile("ORIG_HEAD"))

        writeMergeState(fixture, fixture.commitC)
        runUnderTest {
            service.checkoutDetached(fixture.commitB, displayArg = "main", ident = fixture.base.ident)
        }

        assertFalse(fixture.base.gitStore.isFile("MERGE_HEAD"))
        assertFalse(fixture.base.gitStore.isFile("MERGE_MSG"))
        assertFalse(fixture.base.gitStore.isFile("MERGE_MODE"))
        assertFalse(fixture.base.gitStore.isFile("AUTO_MERGE"))
        assertEquals(fixture.commitB, fixture.base.headId())
    }

    private fun writeMergeState(fixture: Fixture, mergeHead: org.kgit.core.ObjectId) {
        fixture.base.gitStore.write(
            "MERGE_HEAD",
            (mergeHead.name() + "\n").encodeToByteArray()
        )
        fixture.base.gitStore.write("MERGE_MSG", "Merge branch 'side'\n".encodeToByteArray())
        fixture.base.gitStore.write("MERGE_MODE", ByteArray(0))
        fixture.base.gitStore.write("AUTO_MERGE", (fixture.treeC.name() + "\n").encodeToByteArray())
        fixture.base.gitStore.write("ORIG_HEAD", (fixture.commitB.name() + "\n").encodeToByteArray())
    }

    @Test
    fun refusesBranchAndDetachedCheckoutWhileTheIndexIsUnmerged() {
        val fixture = Fixture()
        val service = fixture.service()
        val stages = listOf(
            DirCacheEntry(
                path = "a.txt",
                objectId = fixture.base.objects.insert(
                    ObjectType.BLOB,
                    "base\n".encodeToByteArray()
                ),
                mode = FileMode.REGULAR_FILE,
                stage = 1
            ),
            DirCacheEntry(
                path = "a.txt",
                objectId = fixture.base.objects.insert(
                    ObjectType.BLOB,
                    "ours\n".encodeToByteArray()
                ),
                mode = FileMode.REGULAR_FILE,
                stage = 2
            ),
            DirCacheEntry(
                path = "a.txt",
                objectId = fixture.base.objects.insert(
                    ObjectType.BLOB,
                    "theirs\n".encodeToByteArray()
                ),
                mode = FileMode.REGULAR_FILE,
                stage = 3
            )
        )
        fixture.base.repository.indexFile.update {
            DirCache(
                it.entries.filter { entry -> entry.path != "a.txt" } + stages
            )
        }
        writeMergeState(fixture, fixture.commitC)
        val conflicted = fixture.base.repository.indexFile.read()

        // Even the same-branch no-op (`checkout HEAD`/`switch main`) must be
        // rejected before the merge state is cleared.
        for (block in listOf<() -> Unit>(
            { runUnderTest { service.checkoutBranch("main", ident = fixture.base.ident) } },
            { runUnderTest { service.checkoutDetached(fixture.commitB, ident = fixture.base.ident) } }
        )) {
            val failure = assertFailsWith<CheckoutUnmergedIndexException> { block() }
            assertEquals(listOf("a.txt"), failure.paths)
            assertEquals(fixture.commitB, fixture.base.headId())
            assertTrue(fixture.base.gitStore.isFile("MERGE_HEAD"))
            assertEquals(conflicted, fixture.base.repository.indexFile.read())
            assertEquals("B\n", fixture.base.read("a.txt"))
        }

        // `--force` discards the conflict like `git checkout -f`.
        runUnderTest { service.checkoutBranch("side", force = true, ident = fixture.base.ident) }
        assertFalse(fixture.base.gitStore.isFile("MERGE_HEAD"))
        assertEquals(fixture.commitC, fixture.base.headId())
        assertEquals("C\n", fixture.base.read("a.txt"))
        assertTrue(fixture.base.repository.indexFile.read().entries.all { it.stage == 0 })
    }

    @Test
    fun switchesBranchesInBothDirectionsAndWritesHeadReflog() {
        val fixture = Fixture()
        val service = fixture.service()

        val toSide = runUnderTest { service.checkoutBranch("side", ident = fixture.base.ident) }
        assertEquals("Switched to branch 'side'", toSide.message)
        assertEquals(fixture.commitC, fixture.base.headId())
        assertEquals("refs/heads/side", (fixture.base.repository.refDatabase.head() as SymbolicRef).target)
        assertEquals("C\n", fixture.base.read("a.txt"))
        assertFalse(fixture.base.exists("b.txt"))
        assertTrue(fixture.base.workTree.isExecutable("run.sh"))
        assertEquals("a.txt", fixture.base.workTree.readSymbolicLink("link"))
        assertEquals(
            fixture.base.objects.insert(ObjectType.BLOB, "C\n".encodeToByteArray()),
            fixture.base.indexEntry("a.txt")!!.objectId
        )
        assertTrue(
            fixture.base.gitStore.read("logs/HEAD").decodeToString()
                .contains("checkout: moving from main to side")
        )

        val back = runUnderTest { service.checkoutBranch("main", ident = fixture.base.ident) }
        assertEquals("Switched to branch 'main'", back.message)
        assertEquals(fixture.commitB, fixture.base.headId())
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertFalse(fixture.base.exists("c.txt"))
        assertTrue(
            fixture.base.gitStore.read("logs/HEAD").decodeToString()
                .contains("checkout: moving from side to main")
        )
    }

    @Test
    fun createsResetsAndDetachesBranchesWithGitLikeMessages() {
        val fixture = Fixture()
        val service = fixture.service()

        val created = runUnderTest {
            service.checkoutBranch(
                "feature",
                create = true,
                startPoint = "main",
                ident = fixture.base.ident
            )
        }
        assertEquals("Switched to a new branch 'feature'", created.message)
        assertEquals(fixture.commitB, fixture.base.repository.refDatabase.resolve("refs/heads/feature"))
        assertTrue(
            fixture.base.gitStore.read("logs/refs/heads/feature").decodeToString()
                .contains("branch: Created from main")
        )

        val reset = runUnderTest {
            service.checkoutBranch(
                "feature",
                create = true,
                startPoint = "side",
                resetExisting = true,
                ident = fixture.base.ident
            )
        }
        assertEquals("Switched to and reset branch 'feature'", reset.message)
        assertEquals(fixture.commitC, fixture.base.repository.refDatabase.resolve("refs/heads/feature"))
        assertEquals("C\n", fixture.base.read("a.txt"))
        assertTrue(
            fixture.base.gitStore.read("logs/refs/heads/feature").decodeToString()
                .contains("branch: Reset to side")
        )

        val detached = runUnderTest {
            service.checkoutDetached(fixture.commitA, ident = fixture.base.ident)
        }
        assertTrue(detached.detached)
        assertTrue(detached.message!!.startsWith("HEAD is now at "), detached.message)
        assertEquals(fixture.commitA, fixture.base.headId())
        assertTrue(
            fixture.base.repository.refDatabase.head() is DirectRef
        )
        assertEquals("A\n", fixture.base.read("a.txt"))

        val already = runUnderTest { service.checkoutBranch("feature", ident = fixture.base.ident) }
        assertEquals("Switched to branch 'feature'", already.message)
        val onFeature = runUnderTest { service.checkoutBranch("feature", ident = fixture.base.ident) }
        assertTrue(onFeature.alreadyOnBranch)
        assertEquals("Already on 'feature'", onFeature.message)
        assertEquals(fixture.commitC, fixture.base.repository.refDatabase.resolve("refs/heads/feature"))
    }

    @Test
    fun refusesToOverwriteLocalChangesAndUntrackedFilesUnlessForced() {
        val fixture = Fixture()
        val service = fixture.service()

        fixture.base.workTree.write("a.txt", "local\n".encodeToByteArray())
        val local = assertFailsWith<WorktreeConflictException> {
            runUnderTest { service.checkoutBranch("side", ident = fixture.base.ident) }
        }
        assertTrue(local.message!!.contains("local changes"))
        assertEquals("local\n", fixture.base.read("a.txt"))
        assertEquals("refs/heads/main", (fixture.base.repository.refDatabase.head() as SymbolicRef).target)

        runUnderTest { service.checkoutBranch("side", force = true, ident = fixture.base.ident) }
        assertEquals("C\n", fixture.base.read("a.txt"))
        runUnderTest { service.checkoutBranch("main", force = true, ident = fixture.base.ident) }

        fixture.base.workTree.write("c.txt", "untracked\n".encodeToByteArray())
        val untracked = assertFailsWith<WorktreeConflictException> {
            runUnderTest { service.checkoutBranch("side", ident = fixture.base.ident) }
        }
        assertTrue(untracked.message!!.contains("untracked"))
        assertEquals("untracked\n", fixture.base.read("c.txt"))

        runUnderTest { service.checkoutBranch("side", force = true, ident = fixture.base.ident) }
        assertEquals("c\n", fixture.base.read("c.txt"))
    }

    @Test
    fun restoresPathsFromARevisionAndLeavesUnrelatedFilesAlone() {
        val fixture = Fixture()
        val service = fixture.service()
        fixture.base.workTree.write("shared.txt", "local\n".encodeToByteArray())
        fixture.base.workTree.write("untracked.txt", "keep\n".encodeToByteArray())

        val count = runUnderTest { service.checkoutPaths(listOf("shared.txt"), fixture.commitA) }
        assertEquals(1, count)
        assertEquals("shared\n", fixture.base.read("shared.txt"))
        assertEquals("keep\n", fixture.base.read("untracked.txt"))
        assertEquals(
            fixture.base.objects.insert(ObjectType.BLOB, "shared\n".encodeToByteArray()),
            fixture.base.indexEntry("shared.txt")!!.objectId
        )
    }

    @Test
    fun unbornHeadCheckoutKeepsStagedPathsAbsentFromTheTarget() {
        val fixture = WorktreeFixture()
        val otherTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val otherCommit = fixture.commit(otherTree, message = "other")
        fixture.setBranch("other", otherCommit)
        fixture.workTree.write("extra.txt", "staged\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("extra.txt"))
        assertNull(fixture.headId())
        assertNotNull(fixture.indexEntry("extra.txt"))

        runUnderTest {
            CheckoutService(fixture.repository).checkoutBranch("other", ident = fixture.ident)
        }

        assertEquals(otherCommit, fixture.headId())
        assertEquals("a\n", fixture.read("a.txt"))
        assertEquals("staged\n", fixture.read("extra.txt"))
        assertNotNull(fixture.indexEntry("extra.txt"))
    }

    @Test
    fun unbornHeadCheckoutRefusesWhenTheTargetCollidesWithAStagedPath() {
        val fixture = WorktreeFixture()
        val otherTree = fixture.tree(listOf(TestFile.text("a.txt", "other\n")))
        val otherCommit = fixture.commit(otherTree, message = "other")
        fixture.setBranch("other", otherCommit)
        fixture.workTree.write("a.txt", "staged\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("a.txt"))

        val refused = assertFailsWith<WorktreeConflictException> {
            runUnderTest {
                CheckoutService(fixture.repository).checkoutBranch("other", ident = fixture.ident)
            }
        }
        assertTrue(refused.message!!.contains("a.txt"))
        assertNull(fixture.headId())
        assertEquals("staged\n", fixture.read("a.txt"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "staged\n".encodeToByteArray()),
            fixture.indexEntry("a.txt")!!.objectId
        )
    }

    @Test
    fun forceCheckoutRestoresModifiedTrackedFilesEvenWhenTheirTreeIsUnchanged() {
        val fixture = Fixture()
        fixture.base.workTree.write("shared.txt", "local\n".encodeToByteArray())
        val service = fixture.service()

        runUnderTest { service.checkoutBranch("main", force = true, ident = fixture.base.ident) }

        assertEquals("shared\n", fixture.base.read("shared.txt"))
        assertTrue(
            fixture.base.indexEntry("shared.txt")!!.mode == FileMode.REGULAR_FILE
        )
    }
}
