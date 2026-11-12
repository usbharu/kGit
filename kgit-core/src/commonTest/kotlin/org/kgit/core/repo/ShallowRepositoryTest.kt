package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.revwalk.RevSort
import org.kgit.core.revwalk.RevWalk
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A shallow repository keeps its boundary commits in `.git/shallow` and
 * deliberately omits their parents. These tests use a boundary commit whose
 * parent is a well-formed id that has no object, which is exactly what a walk
 * sees after `git clone --depth=...`.
 */
class ShallowRepositoryTest {
    @Test
    fun readsShallowBoundariesAndRejectsMalformedLines() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        Repository.init(gitDir, workTree)
        assertEquals(emptySet(), Repository.open(gitDir, workTree).shallowCommits)

        val first = ObjectId(ByteArray(20) { 0x11 })
        val second = ObjectId(ByteArray(20) { 0x22 })
        gitDir.write("shallow", "${first.name()}\r\n${second.name()}\n".encodeToByteArray())

        val repository = Repository.open(gitDir, workTree)
        assertEquals(setOf(first, second), repository.shallowCommits)
        assertTrue(repository.isShallowBoundary(first))
        assertFalse(repository.isShallowBoundary(ObjectId(ByteArray(20) { 0x33 })))

        // An empty boundary file is the same as no boundary file.
        gitDir.write("shallow", "\n".encodeToByteArray())
        assertEquals(emptySet(), Repository.open(gitDir, workTree).shallowCommits)

        gitDir.write("shallow", "${first.name()}\nnot-an-object-id\n".encodeToByteArray())
        val failure = assertFailsWith<IllegalStateException> {
            Repository.open(gitDir, workTree)
        }
        assertTrue(
            failure.message.orEmpty().contains("line 2"),
            "error should name the bad line: ${failure.message}"
        )
    }

    @Test
    fun revWalkTreatsOnlyTheBoundaryCommitAsARoot() {
        val shallow = ShallowFixture()
        val repository = shallow.open()

        assertEquals(
            listOf(shallow.tip, shallow.boundary),
            drain(RevWalk(repository).apply { markStart(shallow.tip) })
        )
        assertEquals(
            listOf(shallow.tip, shallow.boundary),
            drain(
                RevWalk(repository).apply {
                    markStart(shallow.tip)
                    sort(RevSort.TOPO)
                }
            )
        )
        assertEquals(
            listOf(shallow.boundary, shallow.tip),
            drain(
                RevWalk(repository).apply {
                    markStart(shallow.tip)
                    sort(RevSort.REVERSE)
                }
            )
        )

        // The same object database without the shallow metadata really is
        // incomplete. The walk must fail there, so the test above proves the
        // boundary is honored rather than missing objects being swallowed.
        val unshallow = RevWalk(shallow.fixture.repository)
        unshallow.markStart(shallow.tip)
        assertEquals(shallow.tip, unshallow.next()?.id)
        assertFailsWith<NoSuchObjectException> { unshallow.next() }
    }

    @Test
    fun exclusionsAndMergeBaseStopAtTheShallowBoundary() {
        val shallow = ShallowFixture()
        val repository = shallow.open()

        // Excluding the boundary must not expand its absent parent.
        val walk = RevWalk(repository)
        walk.markStart(shallow.tip)
        walk.markUninteresting(shallow.boundary)
        assertEquals(shallow.tip, walk.next()?.id)
        assertNull(walk.next())

        assertEquals(
            listOf(shallow.boundary),
            MergeBase.findBest(repository, shallow.tip, shallow.boundary)
        )
        assertTrue(MergeBase.isAncestor(repository, shallow.boundary, shallow.tip))
        assertEquals(1, MergeBase.distance(repository, shallow.boundary, shallow.tip))
        assertEquals(1, MergeBase.generationNumber(repository, shallow.tip))
    }

    @Test
    fun reachabilityStopsAtTheShallowBoundary() {
        val shallow = ShallowFixture()
        val repository = shallow.open()

        val reachable = Reachability(repository).collectAll()
        assertTrue(shallow.tip in reachable)
        assertTrue(shallow.boundary in reachable)
        assertTrue(shallow.firstTree in reachable)
        assertTrue(shallow.secondTree in reachable)
        assertFalse(shallow.missingParent in reachable)

        // Without the boundary file the same graph is broken, not silently
        // treated as a root.
        assertFailsWith<NoSuchObjectException> {
            Reachability(shallow.fixture.repository).collect(listOf(shallow.tip))
        }
    }

    @Test
    fun gcPacksShallowHistoryWithoutReadingAbsentParents() {
        val shallow = ShallowFixture()
        val repository = shallow.open()

        val result = GcService(repository).gc()

        assertTrue(result.packedObjects > 0)
        assertTrue(repository.objectDatabase.has(shallow.tip))
        assertTrue(repository.objectDatabase.has(shallow.boundary))
        assertEquals(
            listOf(shallow.tip, shallow.boundary),
            drain(RevWalk(repository).apply { markStart(shallow.tip) })
        )
    }

    @Test
    fun cloneCopiesTheShallowBoundaryAndKeepsHistoryReadable() {
        val shallow = ShallowFixture()
        val source = shallow.open()
        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()

        val result = CloneService.clone(
            source = source,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/shallow"
        )
        val target = result.repository

        assertEquals(setOf(shallow.boundary), target.shallowCommits)
        assertTrue(targetGit.isFile("shallow"))
        assertEquals(
            "${shallow.boundary.name()}\n",
            targetGit.read("shallow").decodeToString()
        )
        assertFalse(target.objectDatabase.has(shallow.missingParent))
        assertEquals(
            listOf(shallow.tip, shallow.boundary),
            drain(RevWalk(target).apply { markStart(shallow.tip) })
        )
        assertEquals("two\n", targetWork.read("two.txt").decodeToString())
    }

    private fun drain(walk: RevWalk): List<ObjectId> {
        val ids = ArrayList<ObjectId>()
        while (true) {
            ids.add(walk.next()?.id ?: break)
        }
        return ids
    }

    private class ShallowFixture {
        val fixture = WorktreeFixture()
        val missingParent: ObjectId
        val firstTree: ObjectId
        val secondTree: ObjectId
        val boundary: ObjectId
        val tip: ObjectId

        init {
            firstTree = fixture.tree(listOf(TestFile.text("one.txt", "one\n")))
            // Build a real parent first so CommitBuilder can validate it, then
            // remove it the way a shallow fetch would have never requested it.
            missingParent = fixture.commit(firstTree, message = "missing parent")
            boundary = fixture.commit(
                firstTree,
                parents = listOf(missingParent),
                message = "boundary"
            )
            secondTree = fixture.tree(listOf(TestFile.text("two.txt", "two\n")))
            tip = fixture.commit(secondTree, parents = listOf(boundary), message = "tip")
            fixture.setMain(tip)
            fixture.setIndex(secondTree)
            deleteObject(missingParent)
            fixture.gitStore.write(
                "shallow",
                "${boundary.name()}\n".encodeToByteArray()
            )
        }

        /** Reopens the repository after `.git/shallow` was published. */
        fun open(): Repository = Repository.open(fixture.gitStore, fixture.workTree)

        private fun deleteObject(id: ObjectId) {
            val name = id.name()
            fixture.gitStore.delete("objects/${name.substring(0, 2)}/${name.substring(2)}")
        }
    }
}
