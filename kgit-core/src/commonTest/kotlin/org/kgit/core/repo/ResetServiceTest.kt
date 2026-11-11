package org.kgit.core.repo

import org.kgit.core.ObjectType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
        val result = fixture.service().reset(
            ResetMode.SOFT,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        )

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

        val result = fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitA,
            "HEAD",
            fixture.base.ident
        )

        assertEquals(fixture.commitA, fixture.base.headId())
        assertEquals("B\n", fixture.base.read("a.txt"))
        assertEquals(fixture.aBlob("A\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertEquals(null, fixture.base.indexEntry("c.txt"))
        assertTrue(result.unstaged.any { it == "M\ta.txt" }, result.unstaged.toString())
    }

    @Test
    fun hardResetRestoresTheWorkingTreeAndPreservesUnrelatedUntrackedFiles() {
        val fixture = Fixture()
        fixture.base.workTree.write("a.txt", "modified\n".encodeToByteArray())
        fixture.base.workTree.delete("b.txt")
        fixture.base.workTree.write("untracked.txt", "keep\n".encodeToByteArray())

        val result = fixture.service().reset(
            ResetMode.HARD,
            fixture.commitB,
            "main",
            fixture.base.ident
        )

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

        val result = fixture.service().reset(
            ResetMode.MIXED,
            fixture.commitB,
            "HEAD",
            fixture.base.ident
        )

        assertEquals(fixture.aBlob("B\n"), fixture.base.indexEntry("a.txt")!!.objectId)
        assertEquals("staged\n", fixture.base.read("a.txt"))
        assertTrue(result.unstaged.any { it == "M\ta.txt" })
    }

    @Test
    fun hardResetOnADetachedHeadDoesNotMoveTheBranch() {
        val fixture = Fixture()
        fixture.base.setDetached(fixture.commitB)

        fixture.service().reset(
            ResetMode.HARD,
            fixture.commitA,
            "HEAD~1",
            fixture.base.ident
        )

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
            fixture.service().reset(ResetMode.SOFT, fixture.commitA, "HEAD~1", fixture.base.ident)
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
                fixture.service().reset(
                    ResetMode.MIXED,
                    fixture.commitA,
                    "HEAD~1",
                    fixture.base.ident
                )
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
        fixture.service().reset(
            ResetMode.HARD,
            commitWithoutA,
            "remove-a",
            fixture.base.ident
        )

        assertTrue(fixture.base.workTree.isDirectory("a.txt"))
        assertEquals("keep\n", fixture.base.read("a.txt/keep.txt"))
        assertEquals(null, fixture.base.indexEntry("a.txt"))
    }
}
