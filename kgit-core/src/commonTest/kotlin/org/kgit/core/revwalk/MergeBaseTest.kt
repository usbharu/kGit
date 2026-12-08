package org.kgit.core.revwalk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.CommitBuilder
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class MergeBaseTest {
    private class Graph {
        val fixture = WorktreeFixture()
        val repository: Repository get() = fixture.repository
        private val tree = fixture.tree(emptyList())

        fun commit(
            parents: List<ObjectId> = emptyList(),
            time: Long = 1_700_000_000,
            message: String = "commit"
        ): ObjectId {
            val ident = PersonIdent("Alice", "alice@example.com", time, 0)
            return CommitBuilder(fixture.objects).createCommit(
                tree = tree,
                parents = parents,
                author = ident,
                committer = ident,
                messageBytes = "$message\n".encodeToByteArray()
            )
        }
    }

    @Test
    fun linearHistoryUsesTheYoungerCommitAsTheMergeBase() {
        val graph = Graph()
        val first = graph.commit(message = "first")
        val second = graph.commit(listOf(first), time = 1_700_000_100, message = "second")
        val third = graph.commit(listOf(second), time = 1_700_000_200, message = "third")

        assertEquals(
            listOf(second),
            runUnderTest { MergeBase.findBest(graph.repository, second, third) }
        )
        assertEquals(
            listOf(first),
            runUnderTest { MergeBase.findBest(graph.repository, first, third) }
        )
        assertTrue(runUnderTest { MergeBase.isAncestor(graph.repository, first, third) })
        assertTrue(runUnderTest { MergeBase.isAncestor(graph.repository, second, third) })
        assertFalse(runUnderTest { MergeBase.isAncestor(graph.repository, third, first) })
        assertEquals(
            2,
            runUnderTest { MergeBase.distance(graph.repository, first, third) }
        )
        assertEquals(
            1,
            runUnderTest { MergeBase.distance(graph.repository, second, third) }
        )
        assertNull(runUnderTest { MergeBase.distance(graph.repository, third, first) })
        assertEquals(0, runUnderTest { MergeBase.generationNumber(graph.repository, first) })
        assertEquals(1, runUnderTest { MergeBase.generationNumber(graph.repository, second) })
        assertEquals(2, runUnderTest { MergeBase.generationNumber(graph.repository, third) })
    }

    @Test
    fun divergedBranchesShareTheirCommonAncestor() {
        val graph = Graph()
        val root = graph.commit(message = "root")
        val ours = graph.commit(listOf(root), time = 1_700_000_100, message = "ours")
        val theirs = graph.commit(listOf(root), time = 1_700_000_200, message = "theirs")

        assertEquals(
            listOf(root),
            runUnderTest { MergeBase.findBest(graph.repository, ours, theirs) }
        )
        assertFalse(runUnderTest { MergeBase.isAncestor(graph.repository, ours, theirs) })
        assertFalse(runUnderTest { MergeBase.isAncestor(graph.repository, theirs, ours) })
    }

    @Test
    fun crissCrossHistoryHasTwoBestCommonAncestorsInDateOrder() {
        val graph = Graph()
        val root = graph.commit(message = "root")
        val left = graph.commit(listOf(root), time = 1_700_000_100, message = "left")
        val right = graph.commit(listOf(root), time = 1_700_000_200, message = "right")
        val first = graph.commit(
            listOf(left, right),
            time = 1_700_000_300,
            message = "first merge"
        )
        val second = graph.commit(
            listOf(right, left),
            time = 1_700_000_400,
            message = "second merge"
        )

        val best = runUnderTest { MergeBase.findBest(graph.repository, first, second) }
        assertEquals(setOf(left, right), best.toSet())
        assertEquals(listOf(right, left), best)

        // A merge commit's generation is one greater than its oldest parent's
        // generation, i.e. the longest path to a root.
        assertEquals(2, runUnderTest { MergeBase.generationNumber(graph.repository, first) })
        assertEquals(1, runUnderTest { MergeBase.distance(graph.repository, left, first) })
        assertEquals(2, runUnderTest { MergeBase.distance(graph.repository, root, first) })
    }

    @Test
    fun octopusLikeGraphCanAlsoHaveSeveralBestBases() {
        val graph = Graph()
        val root = graph.commit(message = "root")
        val a = graph.commit(listOf(root), time = 1_700_000_100, message = "a")
        val b = graph.commit(listOf(root), time = 1_700_000_200, message = "b")
        val c = graph.commit(listOf(root), time = 1_700_000_300, message = "c")
        val octopus = graph.commit(
            listOf(a, b, c),
            time = 1_700_000_400,
            message = "octopus"
        )
        val subset = graph.commit(
            listOf(b, c),
            time = 1_700_000_500,
            message = "subset"
        )

        val best = runUnderTest { MergeBase.findBest(graph.repository, octopus, subset) }
        assertEquals(setOf(b, c), best.toSet())
    }

    @Test
    fun unrelatedHistoriesHaveNoMergeBase() {
        val graph = Graph()
        val first = graph.commit(message = "one")
        val second = graph.commit(message = "two")

        assertEquals(emptyList(), runUnderTest { MergeBase.findBest(graph.repository, first, second) })
        assertFalse(runUnderTest { MergeBase.isAncestor(graph.repository, first, second) })
        assertNull(runUnderTest { MergeBase.distance(graph.repository, first, second) })
        assertEquals(0, runUnderTest { MergeBase.generationNumber(graph.repository, first) })
    }
}
