package org.kgit.cli

import org.kgit.core.ObjectId

/**
 * ASCII history graph renderer for `log --graph`.
 *
 * This is a Kotlin port of the two-parent subset of Git's `graph.c`: columns
 * hold the next commit of each active branch, `mapping` records where a column
 * has to collapse to, and the output states emit the commit row, merge rows and
 * collapse rows. Octopus merges and Git's visual-root indentation are outside
 * this subset: kGit creates octopus merge commits, but this renderer only draws
 * the first two parents ([update] truncates with `take(2)`), so additional
 * parent edges of a 4+ commit are omitted as a known limitation.
 */
internal class LogGraph {
    private enum class State {
        PADDING,
        COMMIT,
        POST_MERGE,
        COLLAPSING
    }

    private var commit: ObjectId = ObjectId.ZERO
    private var parents: List<ObjectId> = emptyList()
    private var numParents = 0
    private var width = 0
    private var commitIndex = 0
    private var prevCommitIndex = 0
    private var mergeLayout = 0
    private var edgesAdded = 0
    private var prevEdgesAdded = 0
    private var numColumns = 0
    private var numNewColumns = 0
    private var mappingSize = 0
    private var columns = ArrayList<ObjectId>()
    private var newColumns = ArrayList<ObjectId>()
    private var mapping = IntArray(64) { -1 }
    private var oldMapping = IntArray(64) { -1 }
    private var state = State.PADDING
    private var prevState = State.PADDING

    fun update(id: ObjectId, commitParents: List<ObjectId>) {
        commit = id
        parents = commitParents.take(2)
        numParents = parents.size
        prevCommitIndex = commitIndex
        updateColumns()
        state = State.COMMIT
    }

    fun hasPendingLines(): Boolean = state != State.PADDING

    /** The row containing the current commit (state COMMIT). */
    fun commitLine(): String {
        val line = StringBuilder()
        var seenThis = false
        var i = 0
        while (i <= numColumns) {
            val columnCommit = if (i == numColumns) {
                if (seenThis) break
                commit
            } else {
                columns[i]
            }
            if (columnCommit == commit) {
                seenThis = true
                line.append('*')
            } else if (seenThis && edgesAdded > 1) {
                line.append('\\')
            } else if (seenThis && edgesAdded == 1) {
                if (prevState == State.POST_MERGE && prevEdgesAdded > 0 &&
                    prevCommitIndex < i
                ) {
                    line.append('\\')
                } else {
                    line.append('|')
                }
            } else if (prevState == State.COLLAPSING &&
                oldMapping[2 * i + 1] == i &&
                mapping[2 * i] < i
            ) {
                line.append('/')
            } else {
                line.append('|')
            }
            line.append(' ')
            i++
        }
        state = if (numParents > 1) {
            State.POST_MERGE
        } else if (mappingCorrect()) {
            State.PADDING
        } else {
            State.COLLAPSING
        }
        prevState = State.COMMIT
        return pad(line)
    }

    /** The next pending merge/collapse row. */
    fun nextLine(): String {
        val line = StringBuilder()
        when (state) {
            State.PADDING -> return paddingLine()
            State.COMMIT -> return commitLine()
            State.POST_MERGE -> outputPostMergeLine(line)
            State.COLLAPSING -> outputCollapsingLine(line)
        }
        return pad(line)
    }

    /**
     * Padding between commits: the columns that were active before the next
     * commit, padded to that commit's graph width.
     */
    fun separatorLine(): String {
        val line = StringBuilder()
        repeat(columns.size) {
            line.append('|')
            line.append(' ')
        }
        return pad(line)
    }

    /** A vertical branch line for every column, used to indent extra output. */
    fun paddingLine(): String {
        val line = StringBuilder()
        repeat(newColumns.size) {
            line.append('|')
            line.append(' ')
        }
        return pad(line)
    }

    private fun updateColumns() {
        val old = columns
        columns = newColumns
        newColumns = old
        newColumns.clear()
        numColumns = columns.size
        numNewColumns = 0
        val maxNewColumns = numColumns + numParents
        ensureCapacity(2 * maxNewColumns)
        mappingSize = 2 * maxNewColumns
        for (i in 0 until mappingSize) mapping[i] = -1
        width = 0
        prevEdgesAdded = edgesAdded
        edgesAdded = 0
        var seenThis = false
        var isCommitInColumns = true
        var i = 0
        while (i <= numColumns) {
            val columnCommit: ObjectId
            if (i == numColumns) {
                if (seenThis) break
                isCommitInColumns = false
                columnCommit = commit
            } else {
                columnCommit = columns[i]
            }
            if (columnCommit == commit) {
                seenThis = true
                commitIndex = i
                mergeLayout = -1
                for (parent in parents) {
                    insertIntoNewColumns(parent, i)
                }
                if (numParents == 0) width += 2
            } else {
                insertIntoNewColumns(columnCommit, -1)
            }
            i++
        }
        while (mappingSize > 1 && mapping[mappingSize - 1] < 0) mappingSize--
    }

    private fun insertIntoNewColumns(parent: ObjectId, index: Int) {
        var target = newColumns.indexOf(parent)
        if (target < 0) {
            target = newColumns.size
            newColumns.add(parent)
        }
        if (numParents > 1 && index > -1 && mergeLayout == -1) {
            val distance = index - target
            val shift = if (distance > 1) 2 * distance - 3 else 1
            mergeLayout = if (distance > 0) 0 else 1
            edgesAdded = numParents + mergeLayout - 2
            val mappingIndex = width + (mergeLayout - 1) * shift
            width += 2 * mergeLayout
            mapping[mappingIndex] = target
        } else if (edgesAdded > 0 && width >= 2 && target == mapping[width - 2]) {
            mapping[width - 2] = target
            edgesAdded = -1
        } else {
            mapping[width] = target
            width += 2
        }
    }

    private fun outputPostMergeLine(line: StringBuilder) {
        var seenThis = false
        var parentColumn: ObjectId? = null
        val firstParent = parents.firstOrNull()
        var i = 0
        while (i <= numColumns) {
            val columnCommit = if (i == numColumns) {
                if (seenThis) break
                commit
            } else {
                columns[i]
            }
            if (columnCommit == commit) {
                seenThis = true
                var layout = mergeLayout
                for ((index, parent) in parents.withIndex()) {
                    val parentColumnIndex = newColumns.indexOf(parent)
                    line.append(
                        when (layout) {
                            0 -> '/'
                            1 -> '|'
                            else -> '\\'
                        }
                    )
                    if (layout == 2) {
                        if (edgesAdded > 0 || index < parents.size - 1) line.append(' ')
                    } else {
                        layout++
                    }
                }
                if (edgesAdded == 0) line.append(' ')
            } else if (seenThis) {
                line.append(if (edgesAdded > 0) '\\' else '|')
                line.append(' ')
            } else {
                line.append('|')
                if (mergeLayout != 0 || i != commitIndex - 1) {
                    if (parentColumn != null) line.append('_') else line.append(' ')
                }
            }
            if (columnCommit == firstParent) parentColumn = columnCommit
            i++
        }
        state = if (mappingCorrect()) State.PADDING else State.COLLAPSING
        prevState = State.POST_MERGE
    }

    private fun outputCollapsingLine(line: StringBuilder) {
        val swap = oldMapping
        oldMapping = mapping
        mapping = swap
        for (i in 0 until mappingSize) mapping[i] = -1
        var horizontalEdge = -1
        var horizontalEdgeTarget = -1
        for (i in 0 until mappingSize) {
            val target = oldMapping[i]
            if (target < 0) continue
            if (target * 2 == i) {
                mapping[i] = target
            } else if (i > 0 && mapping[i - 1] < 0) {
                mapping[i - 1] = target
                if (horizontalEdge == -1) {
                    horizontalEdge = i
                    horizontalEdgeTarget = target
                    var j = target * 2 + 3
                    while (j < i - 2) {
                        mapping[j] = target
                        j += 2
                    }
                }
            } else if (i > 0 && mapping[i - 1] == target) {
                // Already connected to the branch line on our left.
            } else {
                mapping[i - 2] = target
                if (horizontalEdge == -1) {
                    horizontalEdgeTarget = target
                    horizontalEdge = i - 1
                    var j = target * 2 + 3
                    while (j < i - 2) {
                        mapping[j] = target
                        j += 2
                    }
                }
            }
        }
        oldMapping = mapping.copyOf()
        if (mappingSize > 1 && mapping[mappingSize - 1] < 0) mappingSize--
        var usedHorizontal = false
        for (i in 0 until mappingSize) {
            val target = mapping[i]
            when {
                target < 0 -> line.append(' ')
                target * 2 == i -> line.append('|')
                target == horizontalEdgeTarget && i != horizontalEdge - 1 -> {
                    if (i != target * 2 + 3) mapping[i] = -1
                    usedHorizontal = true
                    line.append('_')
                }
                else -> {
                    if (usedHorizontal && i < horizontalEdge) mapping[i] = -1
                    line.append('/')
                }
            }
        }
        state = if (mappingCorrect()) State.PADDING else State.COLLAPSING
        prevState = State.COLLAPSING
    }

    private fun mappingCorrect(): Boolean {
        for (i in 0 until mappingSize) {
            val target = mapping[i]
            if (target < 0) continue
            if (target != i / 2) return false
        }
        return true
    }

    private fun pad(line: StringBuilder): String {
        while (line.length < width) line.append(' ')
        return line.toString()
    }

    private fun ensureCapacity(size: Int) {
        if (mapping.size >= size) return
        var capacity = mapping.size
        while (capacity < size) capacity *= 2
        mapping = mapping.copyOf(capacity)
        oldMapping = oldMapping.copyOf(capacity)
    }
}
