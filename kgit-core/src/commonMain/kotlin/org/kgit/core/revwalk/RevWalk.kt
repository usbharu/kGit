package org.kgit.core.revwalk

import org.kgit.core.ObjectId
import org.kgit.core.objects.Commit
import org.kgit.core.repo.Repository
import org.kgit.core.storage.ObjectReader

/** Sort options understood by [RevWalk]. */
enum class RevSort {
    /**
     * Newest committer timestamp first; equal timestamps keep the order in
     * which commits entered the walk (marked starts first, then parents as
     * each commit is emitted).
     */
    COMMIT_TIME_DESC,

    /**
     * Newest author timestamp first, while still emitting a commit only after
     * its children (Git's `--author-date-order`). When multiple starts contain
     * an ancestor and its descendant, the ancestor waits until it is reached
     * from the descendant. Equal timestamps preserve the order in which
     * commits entered the walk.
     */
    AUTHOR_DATE_DESC,

    /**
     * Topological order: a commit is emitted before any of its parents. This
     * follows Git's `--topo-order` graph order: initial roots are seeded by
     * committer timestamp, then parents that become ready are consumed in
     * last-in-first-out order so the last parent of a merge is visited first.
     */
    TOPO,

    /** Follow only the first parent of merge commits. */
    FIRST_PARENT,

    /** Return the walk in reverse order. */
    REVERSE
}

/** A commit paired with the object id it was read from. */
data class RevCommit(val id: ObjectId, val commit: Commit) {
    /** Committer timestamp in seconds since the Unix epoch. */
    val commitTimeSeconds: Long get() = commit.committer.whenSeconds
}

/**
 * Walks commit history starting from one or more marked commits.
 *
 * At minimum [RevSort.COMMIT_TIME_DESC], [RevSort.AUTHOR_DATE_DESC] and
 * [RevSort.FIRST_PARENT] are exact for linear and simple merge histories.
 * [RevSort.TOPO] is implemented as a
 * full topological ordering (children before parents) using Git's graph-order
 * stack, which differs from date order after a merge. [RevSort.REVERSE]
 * buffers the walk and returns it backwards, matching `git log --reverse`.
 *
 * Uninteresting commits and all of their ancestors are excluded. A commit
 * listed in a shallow repository's boundary file is treated as a root: its
 * parents are never read because they are not present. Malformed objects and
 * non-commit objects fail with a clear exception instead of being silently
 * skipped. A visited set makes the walk terminate even if a hostile object
 * reader returns a cyclic commit graph.
 */
class RevWalk(
    private val reader: ObjectReader,
    private val shallowCommits: Set<ObjectId> = emptySet()
) {
    constructor(repository: Repository) : this(
        repository.objectDatabase,
        repository.shallowCommits
    )

    private val starts = LinkedHashSet<ObjectId>()
    private val uninteresting = HashSet<ObjectId>()
    private val commits = HashMap<ObjectId, Commit>()
    private var sorts: Set<RevSort> = setOf(RevSort.COMMIT_TIME_DESC)

    private var dateQueue: CommitHeap? = null
    private val scheduled = HashSet<ObjectId>()
    private val emitted = HashSet<ObjectId>()
    private var materialized: List<RevCommit>? = null
    private var materializedIndex = 0
    private var nextQueueOrder = 0L

    /** Replaces the active sort options. Calling with no values resets to date order. */
    fun sort(vararg values: RevSort) {
        sorts = if (values.isEmpty()) {
            setOf(RevSort.COMMIT_TIME_DESC)
        } else {
            values.toSet()
        }
        clearTraversal()
    }

    /** Marks [id] as a starting commit and returns its parsed form. */
    fun markStart(id: ObjectId): RevCommit {
        val commit = readCommit(id)
        starts.add(id)
        clearTraversal()
        return RevCommit(id, commit)
    }

    /**
     * Marks [id] and every ancestor as uninteresting, so they are excluded from
     * the walk. This is the primitive used by `A ^B` revision ranges.
     */
    fun markUninteresting(id: ObjectId): RevCommit {
        var result: RevCommit? = null
        val stack = ArrayDeque<ObjectId>()
        stack.addLast(id)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (!uninteresting.add(current)) continue
            val commit = readCommit(current)
            if (current == id) result = RevCommit(current, commit)
            for (parent in parentsToFollow(current, commit)) {
                if (parent !in uninteresting) stack.addLast(parent)
            }
        }
        clearTraversal()
        return result ?: RevCommit(id, readCommit(id))
    }

    /** Returns the next commit, or `null` when the walk is exhausted. */
    fun next(): RevCommit? {
        if (RevSort.REVERSE in sorts) {
            val list = ensureMaterialized()
            val position = list.size - 1 - materializedIndex
            if (position < 0) return null
            materializedIndex++
            return list[position]
        }
        if (RevSort.TOPO in sorts) {
            val list = ensureMaterialized()
            if (materializedIndex >= list.size) return null
            return list[materializedIndex++]
        }
        return nextByDate()
    }

    /** Clears starts, uninteresting marks and all traversal state. */
    fun reset() {
        starts.clear()
        uninteresting.clear()
        commits.clear()
        clearTraversal()
    }

    /**
     * Returns a snapshot of the commits excluded by [markUninteresting],
     * including every ancestor reached by the same parent rules as the walk.
     *
     * `rev-list --boundary` uses this to recognize excluded commits that are
     * directly adjacent to interesting output.
     */
    fun uninterestingCommits(): Set<ObjectId> = uninteresting.toSet()

    private fun ensureMaterialized(): List<RevCommit> {
        materialized?.let { return it }
        val list = if (RevSort.TOPO in sorts) buildTopoOrder() else buildDateOrder()
        materialized = list
        materializedIndex = 0
        return list
    }

    private fun nextByDate(): RevCommit? {
        val queue = dateQueue ?: initializeDateQueue()
        while (queue.isNotEmpty()) {
            val item = queue.poll() ?: break
            if (!emitted.add(item.id)) continue
            for (parent in parentsToFollow(item.id, item.commit)) {
                if (parent in uninteresting || parent in emitted || parent in scheduled) continue
                scheduled.add(parent)
                queue.add(QueuedCommit(parent, readCommit(parent), nextQueueOrder++))
            }
            if (item.id in uninteresting) continue
            return RevCommit(item.id, item.commit)
        }
        return null
    }

    private fun initializeDateQueue(): CommitHeap {
        val authorDate = RevSort.AUTHOR_DATE_DESC in sorts
        val queue = CommitHeap(authorDate = authorDate)
        // Git's --author-date-order never shows a parent before its children.
        // A start that is an ancestor of another start must therefore not be
        // queued up front even when its author date is newer; it is scheduled
        // normally when its descendant path reaches it.
        val deferredAncestors = if (authorDate) ancestorStarts() else emptySet()
        for (id in starts) {
            if (id in uninteresting || id in scheduled || id in deferredAncestors) continue
            scheduled.add(id)
            queue.add(QueuedCommit(id, readCommit(id), nextQueueOrder++))
        }
        dateQueue = queue
        return queue
    }

    /** Starts reachable as ancestors of another interesting start. */
    private fun ancestorStarts(): Set<ObjectId> {
        if (starts.size < 2) return emptySet()
        val interestingStarts = starts.filter { it !in uninteresting }
        if (interestingStarts.size < 2) return emptySet()
        val startSet = interestingStarts.toHashSet()
        val ancestors = HashSet<ObjectId>()
        for (start in interestingStarts) {
            val visited = HashSet<ObjectId>()
            visited.add(start)
            val stack = ArrayDeque<ObjectId>()
            for (parent in parentsToFollow(start, readCommit(start))) {
                if (parent !in uninteresting) stack.addLast(parent)
            }
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                if (!visited.add(current)) continue
                if (current in uninteresting) continue
                if (current in startSet) ancestors.add(current)
                val commit = readCommit(current)
                for (parent in parentsToFollow(current, commit)) {
                    if (parent !in visited) stack.addLast(parent)
                }
            }
        }
        return ancestors
    }

    private fun buildDateOrder(): List<RevCommit> {
        val result = ArrayList<RevCommit>()
        while (true) {
            result.add(nextByDate() ?: break)
        }
        return result
    }

    private fun buildTopoOrder(): List<RevCommit> {
        val collected = LinkedHashMap<ObjectId, Commit>()
        val stack = ArrayDeque<ObjectId>()
        for (id in starts) {
            if (id !in uninteresting) stack.addLast(id)
        }
        val visited = HashSet<ObjectId>()
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            if (id in uninteresting || !visited.add(id)) continue
            val commit = readCommit(id)
            collected[id] = commit
            for (parent in parentsToFollow(id, commit)) {
                if (parent !in uninteresting && parent !in visited) stack.addLast(parent)
            }
        }

        val childCount = HashMap<ObjectId, Int>()
        for (id in collected.keys) childCount[id] = 0
        for ((id, commit) in collected) {
            for (parent in parentsToFollow(id, commit)) {
                if (parent in collected) {
                    childCount[parent] = (childCount[parent] ?: 0) + 1
                }
            }
        }

        val ready = ArrayList<QueuedCommit>()
        val initialReady = collected.entries
            .filter { childCount[it.key] == 0 }
            .map { RevCommit(it.key, it.value) }
            .sortedWith(COMMIT_ORDER)
        // Git seeds its topo queue in date order and then pushes newly ready
        // parents onto the front. Keeping the initial roots at the bottom of a
        // stack reproduces both rules, including Git's preference for the last
        // parent of a merge (``side`` before ``main`` in `--topo-order`).
        for (commit in initialReady.asReversed()) {
            ready.add(QueuedCommit(commit.id, commit.commit))
        }

        val result = ArrayList<RevCommit>(collected.size)
        val done = HashSet<ObjectId>()
        while (ready.isNotEmpty()) {
            val item = ready.removeAt(ready.lastIndex)
            if (!done.add(item.id)) continue
            result.add(RevCommit(item.id, item.commit))
            for (parent in parentsToFollow(item.id, item.commit)) {
                if (parent !in collected) continue
                val remaining = (childCount[parent] ?: 0) - 1
                childCount[parent] = remaining
                if (remaining <= 0 && parent !in done) {
                    ready.add(QueuedCommit(parent, collected.getValue(parent)))
                }
            }
        }

        // A content-addressed Git graph cannot contain a cycle, but an
        // adversarial ObjectReader can. Emit any leftovers in date order so
        // iteration always terminates instead of looping forever.
        if (result.size < collected.size) {
            val leftovers = collected.entries
                .filter { it.key !in done }
                .map { RevCommit(it.key, it.value) }
                .sortedWith(COMMIT_ORDER)
            result.addAll(leftovers)
        }
        return result
    }

    private fun parentsToFollow(id: ObjectId, commit: Commit): List<ObjectId> {
        // A shallow boundary's parent objects were never fetched. Treat them as
        // absent so log/range walks stop at the boundary like Git does.
        if (id in shallowCommits) return emptyList()
        return if (RevSort.FIRST_PARENT in sorts) {
            listOfNotNull(commit.parents.firstOrNull())
        } else {
            commit.parents
        }
    }

    private fun readCommit(id: ObjectId): Commit {
        commits[id]?.let { return it }
        val objectValue = reader.read(id)
        if (objectValue !is Commit) {
            throw IllegalArgumentException(
                "object ${id.name()} is a ${objectValue.type.label}, not a commit"
            )
        }
        commits[id] = objectValue
        return objectValue
    }

    private fun clearTraversal() {
        dateQueue = null
        scheduled.clear()
        emitted.clear()
        materialized = null
        materializedIndex = 0
        nextQueueOrder = 0L
    }

    private class QueuedCommit(
        val id: ObjectId,
        val commit: Commit,
        val order: Long = 0L
    )

    /** Binary max-heap ordered by committer or author time, then walk insertion order. */
    private class CommitHeap(private val authorDate: Boolean = false) {
        private val items = ArrayList<QueuedCommit>()

        fun isNotEmpty(): Boolean = items.isNotEmpty()

        fun add(item: QueuedCommit) {
            items.add(item)
            var index = items.lastIndex
            while (index > 0) {
                val parent = (index - 1) / 2
                if (!before(items[index], items[parent])) break
                swap(index, parent)
                index = parent
            }
        }

        fun poll(): QueuedCommit? {
            if (items.isEmpty()) return null
            val result = items[0]
            val last = items.removeAt(items.lastIndex)
            if (items.isNotEmpty()) {
                items[0] = last
                var index = 0
                while (true) {
                    val left = index * 2 + 1
                    if (left >= items.size) break
                    val right = left + 1
                    var best = left
                    if (right < items.size && before(items[right], items[left])) best = right
                    if (!before(items[best], items[index])) break
                    swap(index, best)
                    index = best
                }
            }
            return result
        }

        private fun before(left: QueuedCommit, right: QueuedCommit): Boolean {
            val leftTime = if (authorDate) {
                left.commit.author.whenSeconds
            } else {
                left.commit.committer.whenSeconds
            }
            val rightTime = if (authorDate) {
                right.commit.author.whenSeconds
            } else {
                right.commit.committer.whenSeconds
            }
            if (leftTime != rightTime) return leftTime > rightTime
            // Git's date-sorted commit list preserves insertion order for equal
            // dates, so multiple starts and merge parents stay in the order the
            // caller/commit supplied rather than being reordered by object id.
            if (left.order != right.order) return left.order < right.order
            return left.id.name() < right.id.name()
        }

        private fun swap(first: Int, second: Int) {
            val value = items[first]
            items[first] = items[second]
            items[second] = value
        }
    }

    companion object {
        /** Convenience aliases so callers can write `RevWalk.COMMIT_TIME_DESC`. */
        val COMMIT_TIME_DESC: RevSort = RevSort.COMMIT_TIME_DESC
        val AUTHOR_DATE_DESC: RevSort = RevSort.AUTHOR_DATE_DESC
        val TOPO: RevSort = RevSort.TOPO
        val FIRST_PARENT: RevSort = RevSort.FIRST_PARENT
        val REVERSE: RevSort = RevSort.REVERSE

        private val COMMIT_ORDER = Comparator<RevCommit> { left, right ->
            val byTime = right.commit.committer.whenSeconds.compareTo(
                left.commit.committer.whenSeconds
            )
            if (byTime != 0) byTime else left.id.name().compareTo(right.id.name())
        }
    }
}
