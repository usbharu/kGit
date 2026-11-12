package org.kgit.core.revwalk

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.repo.Repository

/**
 * Computes best common ancestors ("merge bases") and ancestry relationships
 * directly from the commit graph.
 *
 * All traversals carry a visited set, so a hostile reader that reports a cycle
 * cannot make the walk loop forever, and a depth budget turns an implausibly
 * deep ancestry chain into a clear error instead of an unbounded allocation.
 */
object MergeBase {
    /** Maximum number of parent edges followed in one ancestry walk. */
    const val MAX_ANCESTRY_DEPTH: Int = 100_000

    /**
     * Returns the best common ancestors of [a] and [b].
     *
     * A common ancestor is "best" when no other common ancestor is its
     * descendant. For a linear history this is the youngest shared commit; for
     * criss-cross merges it can contain several commits. The result is sorted
     * by committer time descending and then by object id, which makes callers
     * that only use the first base deterministic.
     *
     * An empty result means the histories are unrelated.
     */
    fun findBest(repository: Repository, a: ObjectId, b: ObjectId): List<ObjectId> {
        val best = findBestInTraversalOrder(repository, a, b)
        if (best.size < 2) return best
        val graph = CommitGraph(repository)
        return best.sortedWith(
            Comparator { left, right ->
                val leftTime = graph.commit(left).committer.whenSeconds
                val rightTime = graph.commit(right).committer.whenSeconds
                if (leftTime != rightTime) {
                    rightTime.compareTo(leftTime)
                } else {
                    left.name().compareTo(right.name())
                }
            }
        )
    }

    /**
     * Returns the best common ancestors in the order they are discovered from
     * [a]. This is the ordering `git merge-base --all A B` and
     * `git rev-parse A...B` expose for criss-cross histories.
     */
    fun findBestInTraversalOrder(
        repository: Repository,
        a: ObjectId,
        b: ObjectId
    ): List<ObjectId> {
        val graph = CommitGraph(repository)
        val first = graph.ancestors(a).toHashSet()
        val second = graph.ancestors(b).toHashSet()
        val common = first.filterTo(LinkedHashSet()) { it in second }
        if (common.isEmpty()) return emptyList()

        // Mark every common commit reached from another common commit as a
        // non-best ancestor. Skipping a node that was already marked is safe:
        // the walk that marked it also expanded its parents.
        val removed = HashSet<ObjectId>()
        val expanded = HashSet<ObjectId>()
        for (candidate in common) {
            if (candidate in removed) continue
            graph.markCommonAncestors(candidate, common, removed, expanded)
        }
        return common.filter { it !in removed }
    }

    /** Returns true when [maybeAncestor] is reachable from [descendant] by parents. */
    fun isAncestor(
        repository: Repository,
        maybeAncestor: ObjectId,
        descendant: ObjectId
    ): Boolean {
        val graph = CommitGraph(repository)
        graph.commit(maybeAncestor)
        graph.commit(descendant)
        if (maybeAncestor == descendant) return true
        return graph.shortestDistance(maybeAncestor, descendant) != null
    }

    /**
     * Returns the generation number of [id]: the length of the longest path to
     * a root commit. Roots have generation 0.
     */
    fun generationNumber(repository: Repository, id: ObjectId): Int =
        CommitGraph(repository).generationNumber(id)

    /**
     * Returns the shortest number of parent edges from [descendant] up to
     * [ancestor], or `null` when [ancestor] is not an ancestor.
     */
    fun distance(
        repository: Repository,
        ancestor: ObjectId,
        descendant: ObjectId
    ): Int? {
        val graph = CommitGraph(repository)
        graph.commit(ancestor)
        graph.commit(descendant)
        return graph.shortestDistance(ancestor, descendant)
    }

    /** Reads and validates commits, caching parents for one operation. */
    private class CommitGraph(private val repository: Repository) {
        private val objects = repository.objectDatabase
        private val commits = HashMap<ObjectId, Commit>()

        fun commit(id: ObjectId): Commit {
            commits[id]?.let { return it }
            val raw = objects.readRaw(id)
            if (raw.type != ObjectType.COMMIT) {
                throw IllegalArgumentException(
                    "object ${id.name()} is a ${raw.type.label}, not a commit"
                )
            }
            val parsed = Commit.parse(raw.data)
            commits[id] = parsed
            return parsed
        }

        fun parents(id: ObjectId): List<ObjectId> {
            // Shallow boundaries have no present parents. Stopping here keeps
            // merge-base and ancestry checks from reading objects that the
            // shallow clone never fetched.
            if (id in repository.shallowCommits) return emptyList()
            return commit(id).parents
        }

        fun ancestors(start: ObjectId): Set<ObjectId> {
            commit(start)
            val visited = LinkedHashSet<ObjectId>()
            val queue = ArrayDeque<Pair<ObjectId, Int>>()
            queue.addLast(start to 0)
            while (queue.isNotEmpty()) {
                val (id, depth) = queue.removeFirst()
                if (!visited.add(id)) continue
                if (depth > MAX_ANCESTRY_DEPTH) {
                    throw IllegalStateException(
                        "commit ancestry exceeds the depth limit of $MAX_ANCESTRY_DEPTH " +
                            "at ${id.name()}"
                    )
                }
                for (parent in parents(id)) {
                    if (parent !in visited) queue.addLast(parent to depth + 1)
                }
            }
            return visited
        }

        fun markCommonAncestors(
            start: ObjectId,
            common: Set<ObjectId>,
            removed: MutableSet<ObjectId>,
            expanded: MutableSet<ObjectId>
        ) {
            val stack = ArrayDeque<Pair<ObjectId, Int>>()
            for (parent in parents(start)) stack.addLast(parent to 1)
            while (stack.isNotEmpty()) {
                val (id, depth) = stack.removeLast()
                if (depth > MAX_ANCESTRY_DEPTH) {
                    throw IllegalStateException(
                        "commit ancestry exceeds the depth limit of $MAX_ANCESTRY_DEPTH " +
                            "at ${id.name()}"
                    )
                }
                if (!expanded.add(id)) continue
                if (id in common && !removed.add(id)) {
                    // This commit was already identified as a non-best ancestor
                    // during an earlier walk, which also expanded its parents.
                    continue
                }
                for (parent in parents(id)) {
                    if (parent !in expanded) stack.addLast(parent to depth + 1)
                }
            }
        }

        /** Breadth-first search; BFS yields the shortest parent distance. */
        fun shortestDistance(ancestor: ObjectId, descendant: ObjectId): Int? {
            val visited = HashSet<ObjectId>()
            val queue = ArrayDeque<Pair<ObjectId, Int>>()
            queue.addLast(descendant to 0)
            while (queue.isNotEmpty()) {
                val (id, depth) = queue.removeFirst()
                if (!visited.add(id)) continue
                if (id == ancestor) return depth
                if (depth > MAX_ANCESTRY_DEPTH) {
                    throw IllegalStateException(
                        "commit ancestry exceeds the depth limit of $MAX_ANCESTRY_DEPTH " +
                            "at ${id.name()}"
                    )
                }
                for (parent in parents(id)) {
                    if (parent !in visited) queue.addLast(parent to depth + 1)
                }
            }
            return null
        }

        /**
         * Longest path to a root, computed with Kahn's algorithm over the
         * reachable ancestor subgraph. An iterative topological pass avoids
         * both deep call stacks and the false cycle reports that a naive DFS
         * can produce for cross edges in a DAG.
         */
        fun generationNumber(start: ObjectId): Int {
            commit(start)
            val nodes = LinkedHashMap<ObjectId, Int>()
            val children = HashMap<ObjectId, MutableList<ObjectId>>()
            val queue = ArrayDeque<ObjectId>()
            nodes[start] = 0
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                for (parent in parents(id)) {
                    nodes[id] = (nodes[id] ?: 0) + 1
                    children.getOrPut(parent) { ArrayList() }.add(id)
                    if (parent !in nodes) {
                        nodes[parent] = 0
                        queue.addLast(parent)
                    }
                }
            }
            if (nodes.size > MAX_ANCESTRY_DEPTH) {
                throw IllegalStateException(
                    "commit ancestry exceeds the limit of $MAX_ANCESTRY_DEPTH commits"
                )
            }

            val generation = HashMap<ObjectId, Int>(nodes.size)
            val ready = ArrayDeque<ObjectId>()
            for ((id, parentCount) in nodes) {
                if (parentCount == 0) ready.addLast(id)
            }
            var processed = 0
            while (ready.isNotEmpty()) {
                val id = ready.removeFirst()
                processed++
                val value = generation[id] ?: 0
                for (child in children[id].orEmpty()) {
                    val childValue = generation[child] ?: 0
                    if (value + 1 > childValue) generation[child] = value + 1
                    val remaining = (nodes[child] ?: 0) - 1
                    nodes[child] = remaining
                    if (remaining == 0) ready.addLast(child)
                }
            }
            if (processed != nodes.size) {
                throw IllegalStateException("commit graph contains a cycle")
            }
            return generation[start] ?: 0
        }
    }
}
