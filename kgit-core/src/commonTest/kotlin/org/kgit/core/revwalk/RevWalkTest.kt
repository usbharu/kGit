package org.kgit.core.revwalk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tree
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.storage.ObjectReader
import org.kgit.core.storage.RawObject
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class RevWalkTest {
    private class Fixture {
        val objects = ObjectDatabase(MemoryFileStore())
        val tree: ObjectId = objects.insert(Tree(emptyList()))

        fun commit(
            time: Long,
            parents: List<ObjectId> = emptyList(),
            message: String = "commit"
        ): ObjectId = objects.insert(
            Commit(
                tree = tree,
                parents = parents,
                author = PersonIdent("A", "a@example.com", time, 0),
                committer = PersonIdent("A", "a@example.com", time, 0),
                message = message
            )
        )

        fun commitWithDates(
            authorTime: Long,
            committerTime: Long,
            parents: List<ObjectId> = emptyList(),
            message: String = "commit"
        ): ObjectId = objects.insert(
            Commit(
                tree = tree,
                parents = parents,
                author = PersonIdent("A", "a@example.com", authorTime, 0),
                committer = PersonIdent("A", "a@example.com", committerTime, 0),
                message = message
            )
        )

        fun walk(): RevWalk = RevWalk(objects)
    }

    @Test
    fun linearHistoryIsReturnedNewestFirst() {
        val fixture = Fixture()
        val first = fixture.commit(100)
        val second = fixture.commit(200, listOf(first))
        val third = fixture.commit(300, listOf(second))

        val walk = fixture.walk()
        runUnderTest { walk.markStart(third) }
        assertEquals(listOf(third, second, first), generate(walk).map { it.id })
        assertNull(runUnderTest { walk.next() })
    }

    @Test
    fun firstParentSkipsSideBranchesOfASimpleMerge() {
        val fixture = Fixture()
        val base = fixture.commit(100)
        val left = fixture.commit(200, listOf(base))
        val right = fixture.commit(300, listOf(base))
        val merge = fixture.commit(400, listOf(left, right))

        val mergeCommit = fixture.objects.read(merge) as Commit
        assertEquals(listOf(left, right), mergeCommit.parents)

        val walk = fixture.walk()
        runUnderTest { walk.markStart(merge) }
        runUnderTest { walk.sort(RevSort.FIRST_PARENT) }
        assertEquals(listOf(merge, left, base), generate(walk).map { it.id })

        val all = fixture.walk()
        runUnderTest { all.markStart(merge) }
        runUnderTest { all.sort(RevSort.COMMIT_TIME_DESC) }
        val allIds = generate(all).map { it.id }
        assertEquals(setOf(merge, left, right, base), allIds.toSet())
        assertEquals(4, allIds.size)
    }

    @Test
    fun uninterestingCommitsExcludeTheirAncestors() {
        val fixture = Fixture()
        val first = fixture.commit(100)
        val second = fixture.commit(200, listOf(first))
        val third = fixture.commit(300, listOf(second))

        val walk = fixture.walk()
        runUnderTest { walk.markStart(third) }
        runUnderTest { walk.markUninteresting(second) }
        assertEquals(listOf(third), generate(walk).map { it.id })
    }

    @Test
    fun tieBreakingPreservesStartOrderForEqualDates() {
        val fixture = Fixture()
        val base = fixture.commit(100)
        val first = fixture.commit(200, listOf(base), "first")
        val second = fixture.commit(200, listOf(base), "second")

        val walk = fixture.walk()
        runUnderTest { walk.markStart(first) }
        runUnderTest { walk.markStart(second) }
        // Git's date-sorted list is stable: equal timestamps keep insertion
        // order instead of being reordered by object id.
        assertEquals(listOf(first, second, base), generate(walk).map { it.id })
    }

    @Test
    fun authorDateOrderUsesAuthorTimestampsWhileKeepingChildrenFirst() {
        val fixture = Fixture()
        val base = fixture.commitWithDates(authorTime = 100, committerTime = 100)
        val olderAuthor = fixture.commitWithDates(
            authorTime = 200,
            committerTime = 300,
            parents = listOf(base),
            message = "older-author-newer-committer"
        )
        val newerAuthor = fixture.commitWithDates(
            authorTime = 300,
            committerTime = 100,
            parents = listOf(base),
            message = "newer-author-older-committer"
        )

        val byCommitter = fixture.walk()
        runUnderTest { byCommitter.markStart(olderAuthor) }
        runUnderTest { byCommitter.markStart(newerAuthor) }
        runUnderTest { byCommitter.sort(RevSort.COMMIT_TIME_DESC) }
        assertEquals(
            listOf(olderAuthor, newerAuthor, base),
            generate(byCommitter).map { it.id }
        )

        val byAuthor = fixture.walk()
        runUnderTest { byAuthor.markStart(olderAuthor) }
        runUnderTest { byAuthor.markStart(newerAuthor) }
        runUnderTest { byAuthor.sort(RevSort.AUTHOR_DATE_DESC) }
        assertEquals(
            listOf(newerAuthor, olderAuthor, base),
            generate(byAuthor).map { it.id }
        )

        val reversed = fixture.walk()
        runUnderTest { reversed.markStart(olderAuthor) }
        runUnderTest { reversed.markStart(newerAuthor) }
        runUnderTest { reversed.sort(RevSort.AUTHOR_DATE_DESC, RevSort.REVERSE) }
        assertEquals(
            listOf(base, olderAuthor, newerAuthor),
            generate(reversed).map { it.id }
        )
    }

    @Test
    fun authorDateOrderBreaksTiesByStartOrder() {
        val fixture = Fixture()
        val base = fixture.commitWithDates(authorTime = 100, committerTime = 100)
        val first = fixture.commitWithDates(
            authorTime = 200,
            committerTime = 400,
            parents = listOf(base)
        )
        val second = fixture.commitWithDates(
            authorTime = 200,
            committerTime = 300,
            parents = listOf(base)
        )

        val walk = fixture.walk()
        runUnderTest { walk.markStart(first) }
        runUnderTest { walk.markStart(second) }
        runUnderTest { walk.sort(RevSort.AUTHOR_DATE_DESC) }
        assertEquals(listOf(first, second, base), generate(walk).map { it.id })
    }

    @Test
    fun reverseAndTopoOrdersAreUsableForLinearHistory() {
        val fixture = Fixture()
        val first = fixture.commit(100)
        val second = fixture.commit(200, listOf(first))
        val third = fixture.commit(300, listOf(second))

        val reverse = fixture.walk()
        runUnderTest { reverse.markStart(third) }
        runUnderTest { reverse.sort(RevSort.COMMIT_TIME_DESC, RevSort.REVERSE) }
        assertEquals(listOf(first, second, third), generate(reverse).map { it.id })

        val topo = fixture.walk()
        runUnderTest { topo.markStart(third) }
        runUnderTest { topo.sort(RevSort.TOPO) }
        assertEquals(listOf(third, second, first), generate(topo).map { it.id })
    }

    @Test
    fun topoKeepsParentsAfterChildrenInAMerge() {
        val fixture = Fixture()
        val base = fixture.commit(100)
        val left = fixture.commit(200, listOf(base))
        val right = fixture.commit(300, listOf(base))
        val merge = fixture.commit(400, listOf(left, right))

        val walk = fixture.walk()
        runUnderTest { walk.markStart(merge) }
        runUnderTest { walk.sort(RevSort.TOPO) }
        val ids = generate(walk).map { it.id }
        assertEquals(merge, ids.first())
        assertTrue(ids.indexOf(base) > ids.indexOf(left))
        assertTrue(ids.indexOf(base) > ids.indexOf(right))
    }

    @Test
    fun topoVisitsTheLastMergeParentFirstRegardlessOfDates() {
        val fixture = Fixture()
        val base = fixture.commit(100)
        // The first parent is newer, but Git's graph order is LIFO: the last
        // parent is emitted before the first. This is why `--topo-order`
        // differs from `--date-order` after a merge.
        val firstParent = fixture.commit(300, listOf(base))
        val lastParent = fixture.commit(200, listOf(base))
        val merge = fixture.commit(400, listOf(firstParent, lastParent))

        val walk = fixture.walk()
        runUnderTest { walk.markStart(merge) }
        runUnderTest { walk.sort(RevSort.TOPO) }
        assertEquals(
            listOf(merge, lastParent, firstParent, base),
            generate(walk).map { it.id }
        )
    }

    @Test
    fun nonCommitStartObjectFailsClearly() {
        val fixture = Fixture()
        val blob = fixture.objects.insert(ObjectType.BLOB, "not a commit".encodeToByteArray())
        val walk = fixture.walk()
        val failure = assertFailsWith<IllegalArgumentException> {
            runUnderTest { walk.markStart(blob) }
        }
        assertEquals(true, failure.message!!.contains("not a commit"))
    }

    @Test
    fun resetClearsStartsAndMarks() {
        val fixture = Fixture()
        val first = fixture.commit(100)
        val second = fixture.commit(200, listOf(first))
        val walk = fixture.walk()
        runUnderTest { walk.markStart(second) }
        assertEquals(second, runUnderTest { walk.next() }!!.id)
        runUnderTest { walk.reset() }
        assertNull(runUnderTest { walk.next() })
        runUnderTest { walk.markStart(first) }
        assertEquals(first, runUnderTest { walk.next() }!!.id)
    }

    @Test
    fun aCyclicCommitGraphTerminates() {
        val a = ObjectId(ByteArray(20) { 1 })
        val b = ObjectId(ByteArray(20) { 2 })
        val tree = ObjectId(ByteArray(20) { 3 })
        val commitA = Commit(
            tree, listOf(b),
            PersonIdent("A", "a@e", 200, 0),
            PersonIdent("A", "a@e", 200, 0),
            "a"
        )
        val commitB = Commit(
            tree, listOf(a),
            PersonIdent("A", "a@e", 100, 0),
            PersonIdent("A", "a@e", 100, 0),
            "b"
        )
        val reader = object : ObjectReader {
            override fun has(id: ObjectId): Boolean = id == a || id == b
            override fun readRaw(id: ObjectId): RawObject = when (id) {
                a -> RawObject(a, ObjectType.COMMIT, commitA.encode())
                b -> RawObject(b, ObjectType.COMMIT, commitB.encode())
                else -> throw IllegalArgumentException("missing")
            }
            override fun read(id: ObjectId): org.kgit.core.objects.GitObject =
                org.kgit.core.objects.GitObjectCodec.decode(readRaw(id).type, readRaw(id).data)
            override fun resolveAbbrev(prefix: String): List<ObjectId> = emptyList()
        }

        val walk = RevWalk(reader)
        runUnderTest { walk.markStart(a) }
        val ids = generate(walk).map { it.id }
        assertEquals(listOf(a, b), ids)
        assertNull(runUnderTest { walk.next() })
    }

    private fun generate(walk: RevWalk): List<RevCommit> = runUnderTest {
        val result = ArrayList<RevCommit>()
        while (true) result.add(walk.next() ?: break)
        result
    }
}
