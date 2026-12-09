package org.kgit.core.diff

/**
 * One logical line from a byte stream.
 *
 * [content] is the bytes before the line feed and therefore keeps CR from a
 * CRLF pair. [hasNewline] records whether the line was terminated by `\n`, so a
 * final unterminated line compares differently from the same text with a
 * newline. The empty file has no lines at all.
 */
class RawLine(content: ByteArray, val hasNewline: Boolean) {
    val content: ByteArray = content.copyOf()

    /** Alias for [content], matching callers that call the payload "bytes". */
    val bytes: ByteArray get() = content.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is RawLine &&
                hasNewline == other.hasNewline &&
                content.contentEquals(other.content)
            )

    override fun hashCode(): Int = 31 * content.contentHashCode() + hasNewline.hashCode()

    override fun toString(): String =
        "RawLine(${content.decodeToString()}, hasNewline=$hasNewline)"

    companion object {
        /** Splits [data] into lines, preserving whether the final line ends in LF. */
        fun split(data: ByteArray): List<RawLine> {
            if (data.isEmpty()) return emptyList()
            val result = ArrayList<RawLine>()
            var start = 0
            var index = 0
            while (index < data.size) {
                if (data[index] == '\n'.code.toByte()) {
                    result.add(RawLine(data.copyOfRange(start, index), hasNewline = true))
                    start = index + 1
                }
                index++
            }
            if (start < data.size) {
                result.add(RawLine(data.copyOfRange(start, data.size), hasNewline = false))
            }
            return result
        }

        /** Convenience for tests: each string is one line terminated by LF. */
        fun lines(vararg values: String): List<RawLine> =
            values.map { RawLine(it.encodeToByteArray(), hasNewline = true) }
    }
}

/** The kind of one edit-script element. */
enum class EditType {
    EQUAL,
    DELETE,
    INSERT
}

/**
 * One contiguous run of equal, deleted or inserted lines.
 *
 * Old ranges address lines in the old input; new ranges address lines in the new
 * input. End offsets are exclusive. A delete has an empty new range and an
 * insert has an empty old range.
 */
data class Edit(
    val type: EditType,
    val oldStart: Int,
    val oldEnd: Int,
    val newStart: Int,
    val newEnd: Int
) {
    init {
        require(oldStart in 0..oldEnd) { "invalid old range: $oldStart..$oldEnd" }
        require(newStart in 0..newEnd) { "invalid new range: $newStart..$newEnd" }
        when (type) {
            EditType.EQUAL -> require(oldEnd - oldStart == newEnd - newStart) {
                "equal edit must consume the same number of old and new lines"
            }
            EditType.DELETE -> require(newStart == newEnd) {
                "delete edit must not consume new lines"
            }
            EditType.INSERT -> require(oldStart == oldEnd) {
                "insert edit must not consume old lines"
            }
        }
    }

    val oldLength: Int get() = oldEnd - oldStart
    val newLength: Int get() = newEnd - newStart
}

/**
 * A stable edit script. Edits are contiguous and cover both inputs completely.
 */
class EditList(edits: List<Edit>) {
    val edits: List<Edit> = edits.toList()

    init {
        var oldPosition = 0
        var newPosition = 0
        for (edit in this.edits) {
            require(edit.oldStart == oldPosition) {
                "edit starts at old line ${edit.oldStart}, expected $oldPosition"
            }
            require(edit.newStart == newPosition) {
                "edit starts at new line ${edit.newStart}, expected $newPosition"
            }
            oldPosition = edit.oldEnd
            newPosition = edit.newEnd
        }
    }

    val oldLength: Int get() = edits.lastOrNull()?.oldEnd ?: 0
    val newLength: Int get() = edits.lastOrNull()?.newEnd ?: 0

    /** Number of insertions plus deletions. */
    val changeCount: Int
        get() = edits.sumOf {
            when (it.type) {
                EditType.EQUAL -> 0
                EditType.DELETE -> it.oldLength
                EditType.INSERT -> it.newLength
            }
        }

    fun isEmpty(): Boolean = edits.isEmpty() || edits.all { it.type == EditType.EQUAL }

    companion object {
        val EMPTY: EditList = EditList(emptyList())
    }
}

/**
 * A line-oriented diff that follows Git's xdiff.
 *
 * The pipeline mirrors Git: common prefixes and suffixes are trimmed, lines
 * that cannot match the other file are marked changed up front, the remaining
 * candidates are searched with Git's divide-and-conquer Myers split, and the
 * resulting change groups are compacted. [compactChanges] ports
 * `xdl_change_compact()`: it slides each change group across the repeated
 * lines that surround it, optionally applying Git's indent heuristic. This is
 * what makes kGit's line placement (and therefore its hunks and merges) agree
 * with Git's xdiff.
 *
 * @param indentHeuristic match `git diff` (which enables the indent heuristic
 *   by default). Merges pass `false`, matching `git merge-file` and the merge
 *   machinery, which do not enable it.
 */
class MyersDiff(
    private val indentHeuristic: Boolean = true
) {
    /** Returns the edit script transforming [oldLines] into [newLines]. */
    fun diff(oldLines: List<RawLine>, newLines: List<RawLine>): EditList {
        val script = rawDiff(oldLines, newLines)
        if (script.edits.isEmpty() || script.isEmpty()) return script
        return compactChanges(script, oldLines, newLines)
    }

    /**
     * Port of Git's line diff pipeline: classify records, mark lines that have
     * no match in the other file as changed, trim the common prefix/suffix,
     * and run the divide-and-conquer Myers search over the remaining
     * candidates. [diff] compacts the resulting change groups afterwards.
     */
    private fun rawDiff(oldLines: List<RawLine>, newLines: List<RawLine>): EditList {
        val oldChanged = BooleanArray(oldLines.size)
        val newChanged = BooleanArray(newLines.size)
        if (oldLines.isEmpty()) {
            for (index in newLines.indices) newChanged[index] = true
            return buildScript(oldChanged, newChanged)
        }
        if (newLines.isEmpty()) {
            for (index in oldLines.indices) oldChanged[index] = true
            return buildScript(oldChanged, newChanged)
        }

        val oldCounts = countLines(oldLines)
        val newCounts = countLines(newLines)

        // xdl_trim_ends(): common prefix and suffix stay unchanged and are not
        // part of the record cleanup window.
        val commonLimit = minOf(oldLines.size, newLines.size)
        var dstart = 0
        while (dstart < commonLimit && oldLines[dstart] == newLines[dstart]) dstart++
        var suffix = 0
        while (suffix < commonLimit - dstart &&
            oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
        ) {
            suffix++
        }
        val oldDend = oldLines.size - suffix - 1
        val newDend = newLines.size - suffix - 1

        val oldRefs = cleanupRecords(oldLines, newCounts, dstart, oldDend, oldChanged)
        val newRefs = cleanupRecords(newLines, oldCounts, dstart, newDend, newChanged)

        if (oldRefs.isNotEmpty() && newRefs.isNotEmpty()) {
            val ndiags = oldRefs.size + newRefs.size + 3
            val env = XdlEnv(
                oldLines = oldLines,
                oldRefs = oldRefs,
                newLines = newLines,
                newRefs = newRefs,
                oldChanged = oldChanged,
                newChanged = newChanged,
                forward = IntArray(ndiags),
                backward = IntArray(ndiags),
                offset = newRefs.size + 1,
                maxCost = maxOf(bogosqrt(ndiags), XDL_MAX_COST_MIN)
            )
            xdlRecsCmp(env, 0, oldRefs.size, 0, newRefs.size, needMinimal = false)
        } else {
            for (reference in oldRefs) oldChanged[reference] = true
            for (reference in newRefs) newChanged[reference] = true
        }

        return buildScript(oldChanged, newChanged)
    }

    /** Git's integer square root approximation from `xdl_bogosqrt()`. */
    private fun bogosqrt(value: Int): Int {
        var result = 1
        var remaining = value
        while (remaining > 0) {
            remaining = remaining shr 2
            result = result shl 1
        }
        return result
    }

    private fun countLines(lines: List<RawLine>): HashMap<RawLine, Int> {
        val counts = HashMap<RawLine, Int>(lines.size * 2)
        for (line in lines) {
            counts[line] = (counts[line] ?: 0) + 1
        }
        return counts
    }

    /**
     * Port of `xdl_cleanup_records()`: discard lines that cannot match the
     * other file, keep lines with few matches, and investigate lines that
     * match too often. Discarded lines are changed; the returned array holds
     * the original indices of the records that still take part in Myers.
     */
    private fun cleanupRecords(
        lines: List<RawLine>,
        otherCounts: Map<RawLine, Int>,
        start: Int,
        endInclusive: Int,
        changed: BooleanArray
    ): IntArray {
        val length = endInclusive - start + 1
        if (length <= 0) return IntArray(0)

        val matchLimit = minOf(bogosqrt(lines.size), XDL_MAX_EQLIMIT)
        val action = ByteArray(length)
        for (index in 0 until length) {
            val count = otherCounts[lines[start + index]] ?: 0
            action[index] = when {
                count == 0 -> ACTION_DISCARD
                count < matchLimit -> ACTION_KEEP
                else -> ACTION_INVESTIGATE
            }
        }

        val references = IntArray(length)
        var count = 0
        for (index in 0 until length) {
            var resolved = action[index]
            if (resolved == ACTION_INVESTIGATE) {
                resolved = if (cleanMultimatch(action, index, length)) {
                    ACTION_DISCARD
                } else {
                    ACTION_KEEP
                }
            }
            if (resolved == ACTION_KEEP) {
                references[count++] = start + index
            } else {
                changed[start + index] = true
            }
        }
        return references.copyOf(count)
    }

    /**
     * Port of `xdl_clean_mmatch()`: a line with many matches is still discarded
     * when it sits inside a run of unmatched lines.
     */
    private fun cleanMultimatch(action: ByteArray, index: Int, length: Int): Boolean {
        var windowStart = 0
        var windowEnd = length - 1
        if (index - windowStart > XDL_SIMSCAN_WINDOW) {
            windowStart = index - XDL_SIMSCAN_WINDOW
        }
        if (windowEnd - index > XDL_SIMSCAN_WINDOW) {
            windowEnd = index + XDL_SIMSCAN_WINDOW
        }

        var discardedBefore = 0
        var investigatedBefore = 1
        var distance = 1
        while (index - distance >= windowStart) {
            when (action[index - distance]) {
                ACTION_DISCARD -> discardedBefore++
                ACTION_INVESTIGATE -> investigatedBefore++
                else -> break
            }
            distance++
        }
        if (discardedBefore == 0) return false

        var discardedAfter = 0
        var investigatedAfter = 1
        distance = 1
        while (index + distance <= windowEnd) {
            when (action[index + distance]) {
                ACTION_DISCARD -> discardedAfter++
                ACTION_INVESTIGATE -> investigatedAfter++
                else -> break
            }
            distance++
        }
        if (discardedAfter == 0) return false

        discardedAfter += discardedBefore
        investigatedAfter += investigatedBefore
        return investigatedAfter * XDL_KPDIS_RUN < (investigatedAfter + discardedAfter)
    }

    /** Candidate records and Myers state for one xdl_split()/xdl_recs_cmp() run. */
    private class XdlEnv(
        val oldLines: List<RawLine>,
        val oldRefs: IntArray,
        val newLines: List<RawLine>,
        val newRefs: IntArray,
        val oldChanged: BooleanArray,
        val newChanged: BooleanArray,
        val forward: IntArray,
        val backward: IntArray,
        val offset: Int,
        val maxCost: Int
    ) {
        fun matches(oldIndex: Int, newIndex: Int): Boolean =
            oldLines[oldRefs[oldIndex]] == newLines[newRefs[newIndex]]
    }

    private class Split(
        val i1: Int,
        val i2: Int,
        val minLo: Boolean,
        val minHi: Boolean
    )

    /** Port of `xdl_recs_cmp()`, using an explicit stack instead of recursion. */
    private fun xdlRecsCmp(
        env: XdlEnv,
        off1: Int,
        lim1: Int,
        off2: Int,
        lim2: Int,
        needMinimal: Boolean
    ) {
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(off1, lim1, off2, lim2, if (needMinimal) 1 else 0))
        while (stack.isNotEmpty()) {
            val box = stack.removeLast()
            var start1 = box[0]
            var end1 = box[1]
            var start2 = box[2]
            var end2 = box[3]
            val minimal = box[4] != 0

            while (start1 < end1 && start2 < end2 && env.matches(start1, start2)) {
                start1++
                start2++
            }
            while (start1 < end1 && start2 < end2 && env.matches(end1 - 1, end2 - 1)) {
                end1--
                end2--
            }

            if (start1 == end1) {
                for (index in start2 until end2) {
                    env.newChanged[env.newRefs[index]] = true
                }
            } else if (start2 == end2) {
                for (index in start1 until end1) {
                    env.oldChanged[env.oldRefs[index]] = true
                }
            } else {
                val split = xdlSplit(env, start1, end1, start2, end2, minimal)
                stack.addLast(
                    intArrayOf(
                        split.i1,
                        end1,
                        split.i2,
                        end2,
                        if (split.minHi) 1 else 0
                    )
                )
                stack.addLast(
                    intArrayOf(
                        start1,
                        split.i1,
                        start2,
                        split.i2,
                        if (split.minLo) 1 else 0
                    )
                )
            }
        }
    }

    /** Port of `xdl_split()` from Git's xdiff. */
    private fun xdlSplit(
        env: XdlEnv,
        off1: Int,
        lim1: Int,
        off2: Int,
        lim2: Int,
        needMinimal: Boolean
    ): Split {
        val dmin = off1 - lim2
        val dmax = lim1 - off2
        val fmid = off1 - off2
        val bmid = lim1 - lim2
        val odd = (fmid - bmid) and 1
        var fmin = fmid
        var fmax = fmid
        var bmin = bmid
        var bmax = bmid
        val forward = env.forward
        val backward = env.backward
        val offset = env.offset

        forward[offset + fmid] = off1
        backward[offset + bmid] = lim1

        var ec = 1
        while (true) {
            var gotSnake = false

            if (fmin > dmin) {
                fmin--
                forward[offset + fmin - 1] = -1
            } else {
                fmin++
            }
            if (fmax < dmax) {
                fmax++
                forward[offset + fmax + 1] = -1
            } else {
                fmax--
            }

            var d = fmax
            while (d >= fmin) { // mutflow:ignore mutating the search bounds makes the diff non-terminating
                val i1 = if (forward[offset + d - 1] >= forward[offset + d + 1]) {
                    forward[offset + d - 1] + 1
                } else {
                    forward[offset + d + 1]
                }
                val previous = i1
                var x = i1
                var y = x - d
                while (
                    x < lim1 &&
                    y < lim2 &&
                    env.matches(x, y) // mutflow:ignore inverting the snake predicate breaks termination
                ) {
                    x++
                    y++
                }
                if (x - previous > XDL_SNAKE_CNT) gotSnake = true
                forward[offset + d] = x
                if (
                    odd != 0 &&
                    bmin <= d && // mutflow:ignore this bound mutation makes the search non-terminating
                    d <= bmax && // mutflow:ignore this bound mutation makes the search non-terminating
                    backward[offset + d] <= x
                ) {
                    return Split(x, y, minLo = true, minHi = true)
                }
                d -= 2
            }

            if (bmin > dmin) { // mutflow:ignore mutating the backward-search bounds makes the diff non-terminating
                bmin--
                backward[offset + bmin - 1] = XDL_LINE_MAX
            } else {
                bmin++
            }
            if (bmax < dmax) { // mutflow:ignore mutating the backward-search bounds makes the diff non-terminating
                bmax++
                backward[offset + bmax + 1] = XDL_LINE_MAX // mutflow:ignore index arithmetic mutation breaks search termination
            } else {
                bmax--
            }

            d = bmax
            while (d >= bmin) { // mutflow:ignore mutating the backward-search bound makes the diff non-terminating
                val i1 = if (backward[offset + d - 1] < backward[offset + d + 1]) {
                    backward[offset + d - 1] // mutflow:ignore index arithmetic mutation breaks search termination
                } else {
                    backward[offset + d + 1] - 1
                }
                val previous = i1
                var x = i1
                var y = x - d
                while (x > off1 && y > off2 && env.matches(x - 1, y - 1)) {
                    x--
                    y--
                }
                if (previous - x > XDL_SNAKE_CNT) gotSnake = true
                backward[offset + d] = x
                if (odd == 0 && fmin <= d && d <= fmax &&
                    x <= forward[offset + d]
                ) {
                    return Split(x, y, minLo = true, minHi = true)
                }
                d -= 2
            }

            if (!needMinimal) {
                if (gotSnake && ec > XDL_HEUR_MIN_COST) {
                    var best = 0
                    var bestI1 = 0
                    var bestI2 = 0
                    d = fmax
                    while (d >= fmin) {
                        val distance = if (d > fmid) d - fmid else fmid - d
                        val i1 = forward[offset + d]
                        val i2 = i1 - d
                        val value = (i1 - off1) + (i2 - off2) - distance
                        if (value > XDL_K_HEUR * ec && value > best &&
                            off1 + XDL_SNAKE_CNT <= i1 && i1 < lim1 &&
                            off2 + XDL_SNAKE_CNT <= i2 && i2 < lim2
                        ) {
                            var k = 1
                            while (env.matches(i1 - k, i2 - k)) {
                                if (k == XDL_SNAKE_CNT) {
                                    best = value
                                    bestI1 = i1
                                    bestI2 = i2
                                    break
                                }
                                k++
                            }
                        }
                        d -= 2
                    }
                    if (best > 0) {
                        return Split(bestI1, bestI2, minLo = true, minHi = false)
                    }

                    best = 0
                    d = bmax
                    while (d >= bmin) {
                        val distance = if (d > bmid) d - bmid else bmid - d
                        val i1 = backward[offset + d]
                        val i2 = i1 - d
                        val value = (lim1 - i1) + (lim2 - i2) - distance
                        if (value > XDL_K_HEUR * ec && value > best &&
                            off1 < i1 && i1 <= lim1 - XDL_SNAKE_CNT &&
                            off2 < i2 && i2 <= lim2 - XDL_SNAKE_CNT
                        ) {
                            var k = 0
                            while (env.matches(i1 + k, i2 + k)) {
                                if (k == XDL_SNAKE_CNT - 1) {
                                    best = value
                                    bestI1 = i1
                                    bestI2 = i2
                                    break
                                }
                                k++
                            }
                        }
                        d -= 2
                    }
                    if (best > 0) {
                        return Split(bestI1, bestI2, minLo = false, minHi = true)
                    }
                }

                if (ec >= env.maxCost) {
                    var bestValue = -1
                    var bestI1 = -1
                    d = fmax
                    while (d >= fmin) {
                        var i1 = minOf(forward[offset + d], lim1)
                        var i2 = i1 - d
                        if (lim2 < i2) {
                            i1 = lim2 + d
                            i2 = lim2
                        }
                        if (bestValue < i1 + i2) {
                            bestValue = i1 + i2
                            bestI1 = i1
                        }
                        d -= 2
                    }

                    var bestBackValue = XDL_LINE_MAX
                    var bestBackI1 = XDL_LINE_MAX
                    d = bmax
                    while (d >= bmin) {
                        var i1 = maxOf(off1, backward[offset + d])
                        var i2 = i1 - d
                        if (i2 < off2) {
                            i1 = off2 + d
                            i2 = off2
                        }
                        if (i1 + i2 < bestBackValue) {
                            bestBackValue = i1 + i2
                            bestBackI1 = i1
                        }
                        d -= 2
                    }

                    return if ((lim1 + lim2) - bestBackValue < bestValue - (off1 + off2)) {
                        Split(bestI1, bestValue - bestI1, minLo = true, minHi = false)
                    } else {
                        Split(
                            bestBackI1,
                            bestBackValue - bestBackI1,
                            minLo = false,
                            minHi = true
                        )
                    }
                }
            }

            ec++
        }
    }

    /** Convenience overload over raw byte streams. */
    fun diff(oldData: ByteArray, newData: ByteArray): EditList =
        diff(RawLine.split(oldData), RawLine.split(newData))

    /**
     * Port of Git's `xdl_change_compact()` from `xdiff/xdiffi.c`.
     *
     * A change group can slide while its first line equals the line after the
     * group (down) or its last line equals the line before it (up). Git slides
     * each group as far up and then as far down as possible, prefers to line it
     * up with a change in the other file, and otherwise uses the indent
     * heuristic (when enabled) to choose an aesthetically better position.
     */
    private fun compactChanges(
        script: EditList,
        oldLines: List<RawLine>,
        newLines: List<RawLine>
    ): EditList {
        val oldChanged = BooleanArray(oldLines.size)
        val newChanged = BooleanArray(newLines.size)
        for (edit in script.edits) {
            when (edit.type) {
                EditType.EQUAL -> Unit
                EditType.DELETE -> for (index in edit.oldStart until edit.oldEnd) {
                    oldChanged[index] = true
                }
                EditType.INSERT -> for (index in edit.newStart until edit.newEnd) {
                    newChanged[index] = true
                }
            }
        }

        // Git compacts the old side first, then the new side, against the
        // already-compacted flags of the other side.
        compact(oldChanged, oldLines, newChanged, newLines)
        compact(newChanged, newLines, oldChanged, oldLines)
        return buildScript(oldChanged, newChanged)
    }

    private class Group(var start: Int, var end: Int)

    private fun groupInit(changed: BooleanArray): Group {
        var end = 0
        while (end < changed.size && changed[end]) end++
        return Group(0, end)
    }

    private fun groupNext(changed: BooleanArray, group: Group): Boolean {
        if (group.end == changed.size) return false
        group.start = group.end + 1
        group.end = group.start
        while (group.end < changed.size && changed[group.end]) group.end++
        return true
    }

    private fun groupPrevious(changed: BooleanArray, group: Group): Boolean {
        if (group.start == 0) return false
        group.end = group.start - 1
        group.start = group.end
        while (group.start > 0 && changed[group.start - 1]) group.start--
        return true
    }

    private fun groupSlideDown(
        lines: List<RawLine>,
        changed: BooleanArray,
        group: Group
    ): Boolean {
        if (group.end < lines.size && lines[group.start] == lines[group.end]) {
            changed[group.start++] = false
            changed[group.end++] = true
            while (group.end < changed.size && changed[group.end]) group.end++
            return true
        }
        return false
    }

    private fun groupSlideUp(
        lines: List<RawLine>,
        changed: BooleanArray,
        group: Group
    ): Boolean {
        if (group.start > 0 && lines[group.start - 1] == lines[group.end - 1]) {
            changed[--group.start] = true
            changed[--group.end] = false
            while (group.start > 0 && changed[group.start - 1]) group.start--
            return true
        }
        return false
    }

    private fun compact(
        changed: BooleanArray,
        lines: List<RawLine>,
        otherChanged: BooleanArray,
        otherLines: List<RawLine>
    ) {
        val group = groupInit(changed)
        val other = groupInit(otherChanged)

        while (true) {
            if (group.end != group.start) {
                var groupsize: Int
                var earliestEnd: Int
                var endMatchingOther: Int
                do {
                    groupsize = group.end - group.start
                    endMatchingOther = -1

                    // Shift the group backward as much as possible.
                    while (groupSlideUp(lines, changed, group)) {
                        check(groupPrevious(otherChanged, other)) {
                            "group sync broken sliding up"
                        }
                    }
                    earliestEnd = group.end
                    if (other.end > other.start) endMatchingOther = group.end

                    // Now shift it forward as far as possible.
                    while (true) {
                        if (!groupSlideDown(lines, changed, group)) break
                        check(groupNext(otherChanged, other)) {
                            "group sync broken sliding down"
                        }
                        if (other.end > other.start) endMatchingOther = group.end
                    }
                } while (groupsize != group.end - group.start)

                if (group.end == earliestEnd) {
                    // No shifting was possible.
                } else if (endMatchingOther != -1) {
                    // Line the group up with the last change group from the
                    // other file that it can align with.
                    while (other.end == other.start) {
                        check(groupSlideUp(lines, changed, group)) {
                            "matching group disappeared"
                        }
                        check(groupPrevious(otherChanged, other)) {
                            "group sync broken sliding to match"
                        }
                    }
                } else if (indentHeuristic) {
                    var shift = earliestEnd
                    if (group.end - groupsize - 1 > shift) {
                        shift = group.end - groupsize - 1
                    }
                    if (group.end - INDENT_HEURISTIC_MAX_SLIDING > shift) {
                        shift = group.end - INDENT_HEURISTIC_MAX_SLIDING
                    }
                    var bestShift = -1
                    var bestScore = SplitScore()
                    while (shift <= group.end) {
                        val score = SplitScore()
                        addSplitScore(measureSplit(lines, shift), score)
                        addSplitScore(measureSplit(lines, shift - groupsize), score)
                        if (bestShift == -1 || compareScores(score, bestScore) <= 0) {
                            bestScore = score
                            bestShift = shift
                        }
                        shift++
                    }

                    while (group.end > bestShift) {
                        check(groupSlideUp(lines, changed, group)) {
                            "best shift unreached"
                        }
                        check(groupPrevious(otherChanged, other)) {
                            "group sync broken sliding to blank line"
                        }
                    }
                }
            }

            if (!groupNext(changed, group)) break
            check(groupNext(otherChanged, other)) {
                "group sync broken moving to next group"
            }
        }

        check(!groupNext(otherChanged, other)) {
            "group sync broken at end of file"
        }
    }

    private class SplitMeasurement {
        var endOfFile = false
        var indent = 0
        var preBlank = 0
        var preIndent = -1
        var postBlank = 0
        var postIndent = -1
    }

    private class SplitScore(
        var effectiveIndent: Int = 0,
        var penalty: Int = 0
    )

    /** Mirrors Git's `get_indent()`: tabs advance to the next eight columns. */
    private fun getIndent(line: RawLine): Int {
        var result = 0
        for (byte in line.content) {
            val value = byte.toInt() and 0xFF
            if (!isSpace(value)) return result
            if (value == ' '.code) {
                result += 1
            } else if (value == '\t'.code) {
                result += 8 - result % 8
            }
            if (result >= MAX_INDENT) return MAX_INDENT
        }
        // The line contains only whitespace.
        return -1
    }

    private fun isSpace(value: Int): Boolean =
        value == ' '.code || value == '\t'.code || value == '\n'.code ||
            value == '\r'.code || value == 0x0B || value == 0x0C

    private fun measureSplit(lines: List<RawLine>, split: Int): SplitMeasurement {
        val measurement = SplitMeasurement()
        if (split >= lines.size) {
            measurement.endOfFile = true
            measurement.indent = -1
        } else {
            measurement.endOfFile = false
            measurement.indent = getIndent(lines[split])
        }

        measurement.preBlank = 0
        measurement.preIndent = -1
        var index = split - 1
        while (index >= 0) {
            measurement.preIndent = getIndent(lines[index])
            if (measurement.preIndent != -1) break
            measurement.preBlank += 1
            if (measurement.preBlank == MAX_BLANKS) {
                measurement.preIndent = 0
                break
            }
            index--
        }

        measurement.postBlank = 0
        measurement.postIndent = -1
        index = split + 1
        while (index < lines.size) {
            measurement.postIndent = getIndent(lines[index])
            if (measurement.postIndent != -1) break
            measurement.postBlank += 1
            if (measurement.postBlank == MAX_BLANKS) {
                measurement.postIndent = 0
                break
            }
            index++
        }
        return measurement
    }

    /** Mirrors Git's `score_add_split()`. */
    private fun addSplitScore(measurement: SplitMeasurement, score: SplitScore) {
        if (measurement.preIndent == -1 && measurement.preBlank == 0) {
            score.penalty += START_OF_FILE_PENALTY
        }
        if (measurement.endOfFile) score.penalty += END_OF_FILE_PENALTY

        val postBlank = if (measurement.indent == -1) 1 + measurement.postBlank else 0
        val totalBlank = measurement.preBlank + postBlank
        score.penalty += TOTAL_BLANK_WEIGHT * totalBlank
        score.penalty += POST_BLANK_WEIGHT * postBlank

        val indent = if (measurement.indent != -1) {
            measurement.indent
        } else {
            measurement.postIndent
        }
        val anyBlanks = totalBlank != 0
        score.effectiveIndent += indent

        if (indent == -1) {
            // No additional adjustments.
        } else if (measurement.preIndent == -1) {
            // No additional adjustments.
        } else if (indent > measurement.preIndent) {
            score.penalty += if (anyBlanks) {
                RELATIVE_INDENT_WITH_BLANK_PENALTY
            } else {
                RELATIVE_INDENT_PENALTY
            }
        } else if (indent == measurement.preIndent) {
            // Same indentation as the previous line.
        } else if (measurement.postIndent != -1 && measurement.postIndent > indent) {
            score.penalty += if (anyBlanks) {
                RELATIVE_OUTDENT_WITH_BLANK_PENALTY
            } else {
                RELATIVE_OUTDENT_PENALTY
            }
        } else {
            score.penalty += if (anyBlanks) {
                RELATIVE_DEDENT_WITH_BLANK_PENALTY
            } else {
                RELATIVE_DEDENT_PENALTY
            }
        }
    }

    /** Mirrors Git's `score_cmp()`: negative when [first] is preferred. */
    private fun compareScores(first: SplitScore, second: SplitScore): Int {
        val indentComparison =
            (if (first.effectiveIndent > second.effectiveIndent) 1 else 0) -
                (if (first.effectiveIndent < second.effectiveIndent) 1 else 0)
        return INDENT_WEIGHT * indentComparison + (first.penalty - second.penalty)
    }

    /**
     * Rebuilds an edit list from Git's changed flags, in the same order as
     * `xdl_build_script()`. A change touching both files is emitted as a delete
     * followed by an insert, which is how unified diffs print replacements.
     */
    private fun buildScript(
        oldChanged: BooleanArray,
        newChanged: BooleanArray
    ): EditList {
        val edits = ArrayList<Edit>()
        var oldIndex = 0
        var newIndex = 0
        var equalStartOld = 0
        var equalStartNew = 0
        while (oldIndex < oldChanged.size || newIndex < newChanged.size) {
            if (oldIndex < oldChanged.size && newIndex < newChanged.size &&
                !oldChanged[oldIndex] && !newChanged[newIndex]
            ) {
                oldIndex++
                newIndex++
                continue
            }

            if (oldIndex > equalStartOld) {
                edits.add(
                    Edit(
                        EditType.EQUAL,
                        equalStartOld,
                        oldIndex,
                        equalStartNew,
                        equalStartNew + (oldIndex - equalStartOld)
                    )
                )
            }

            val changeOldStart = oldIndex
            val changeNewStart = newIndex
            while (oldIndex < oldChanged.size && oldChanged[oldIndex]) oldIndex++
            while (newIndex < newChanged.size && newChanged[newIndex]) newIndex++
            if (oldIndex > changeOldStart) {
                edits.add(Edit(EditType.DELETE, changeOldStart, oldIndex, changeNewStart, changeNewStart))
            }
            if (newIndex > changeNewStart) {
                edits.add(Edit(EditType.INSERT, oldIndex, oldIndex, changeNewStart, newIndex))
            }
            equalStartOld = oldIndex
            equalStartNew = newIndex
        }

        if (oldIndex > equalStartOld) {
            edits.add(
                Edit(
                    EditType.EQUAL,
                    equalStartOld,
                    oldIndex,
                    equalStartNew,
                    equalStartNew + (oldIndex - equalStartOld)
                )
            )
        }
        return EditList(edits)
    }

    private companion object {
        // Record cleanup and Myers values from Git's xdiff.
        const val XDL_MAX_EQLIMIT = 1024
        const val XDL_SIMSCAN_WINDOW = 100
        const val XDL_KPDIS_RUN = 4
        const val XDL_MAX_COST_MIN = 256
        const val XDL_HEUR_MIN_COST = 256
        const val XDL_SNAKE_CNT = 20
        const val XDL_K_HEUR = 4
        const val XDL_LINE_MAX = Int.MAX_VALUE

        const val ACTION_DISCARD: Byte = 0
        const val ACTION_KEEP: Byte = 1
        const val ACTION_INVESTIGATE: Byte = 2

        // Indent heuristic values from Git's xdiff/xdiffi.c.
        const val MAX_INDENT = 200
        const val MAX_BLANKS = 20
        const val START_OF_FILE_PENALTY = 1
        const val END_OF_FILE_PENALTY = 21
        const val TOTAL_BLANK_WEIGHT = -30
        const val POST_BLANK_WEIGHT = 6
        const val RELATIVE_INDENT_PENALTY = -4
        const val RELATIVE_INDENT_WITH_BLANK_PENALTY = 10
        const val RELATIVE_OUTDENT_PENALTY = 24
        const val RELATIVE_OUTDENT_WITH_BLANK_PENALTY = 17
        const val RELATIVE_DEDENT_PENALTY = 23
        const val RELATIVE_DEDENT_WITH_BLANK_PENALTY = 17
        const val INDENT_WEIGHT = 60
        const val INDENT_HEURISTIC_MAX_SLIDING = 100
    }
}
