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
 * A line-oriented Myers diff.
 *
 * Common prefixes and suffixes are trimmed first. The remaining edit graph is
 * explored with the forward Myers algorithm, keeping one frontier snapshot per
 * edit distance for backtracking. To bound memory on pathological inputs (for
 * example two 10,000-line files with no common line), the trace is capped and a
 * stable delete-all/insert-all script is used once that budget is exceeded.
 * Ordinary edits remain minimal Myers scripts.
 */
class MyersDiff {
    /** Returns the edit script transforming [oldLines] into [newLines]. */
    fun diff(oldLines: List<RawLine>, newLines: List<RawLine>): EditList {
        val result = ArrayList<Edit>()
        var prefix = 0
        val commonLimit = minOf(oldLines.size, newLines.size)
        while (prefix < commonLimit && oldLines[prefix] == newLines[prefix]) prefix++
        if (prefix == oldLines.size && prefix == newLines.size) {
            if (prefix > 0) result.add(equal(0, prefix, 0))
            return EditList(result)
        }

        var suffix = 0
        while (suffix < commonLimit - prefix &&
            oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
        ) {
            suffix++
        }

        val oldEnd = oldLines.size - suffix
        val newEnd = newLines.size - suffix
        if (prefix > 0) result.add(equal(0, prefix, 0))

        val middleOld = oldLines.subList(prefix, oldEnd)
        val middleNew = newLines.subList(prefix, newEnd)
        if (middleOld.isEmpty()) {
            if (middleNew.isNotEmpty()) {
                addEdit(result, EditType.INSERT, prefix, prefix, prefix, prefix + middleNew.size)
            }
        } else if (middleNew.isEmpty()) {
            addEdit(
                result, EditType.DELETE,
                prefix, prefix + middleOld.size,
                prefix, prefix
            )
        } else {
            val middle = myers(middleOld, middleNew)
            var oldIndex = prefix
            var newIndex = prefix
            for (edit in middle) {
                addEdit(
                    result,
                    edit.type,
                    oldIndex,
                    oldIndex + edit.oldLength,
                    newIndex,
                    newIndex + edit.newLength
                )
                oldIndex += edit.oldLength
                newIndex += edit.newLength
            }
        }

        if (suffix > 0) {
            addEdit(
                result,
                EditType.EQUAL,
                oldEnd,
                oldLines.size,
                newEnd,
                newLines.size
            )
        }
        return EditList(result)
    }

    /** Convenience overload over raw byte streams. */
    fun diff(oldData: ByteArray, newData: ByteArray): EditList =
        diff(RawLine.split(oldData), RawLine.split(newData))

    private fun myers(oldLines: List<RawLine>, newLines: List<RawLine>): List<Edit> {
        val n = oldLines.size
        val m = newLines.size
        if (n == 0 && m == 0) return emptyList()
        if (n == 0) {
            return listOf(Edit(EditType.INSERT, 0, 0, 0, m))
        }
        if (m == 0) {
            return listOf(Edit(EditType.DELETE, 0, n, 0, 0))
        }

        val max = n + m
        val offset = max
        val frontier = IntArray(2 * max + 1)
        for (index in frontier.indices) frontier[index] = -1
        frontier[offset + 1] = 0

        val trace = ArrayList<IntArray>()
        var traceInts = 0L
        var foundDistance = -1

        for (distance in 0..max) {
            var k = -distance
            while (k <= distance) {
                val frontierIndex = offset + k
                val x = if (k == -distance ||
                    (k != distance && frontier[frontierIndex - 1] < frontier[frontierIndex + 1])
                ) {
                    frontier[frontierIndex + 1]
                } else {
                    frontier[frontierIndex - 1] + 1
                }
                var xx = x
                var yy = xx - k
                while (xx < n && yy < m && xx >= 0 && yy >= 0 &&
                    oldLines[xx] == newLines[yy]
                ) {
                    xx++
                    yy++
                }
                frontier[frontierIndex] = xx
                if (xx >= n && yy >= m) {
                    foundDistance = distance
                    break
                }
                k += 2
            }

            // Snapshot only the diagonals that are reachable at this distance.
            val snapshot = IntArray(2 * distance + 1)
            for (index in snapshot.indices) {
                snapshot[index] = frontier[offset - distance + index]
            }
            trace.add(snapshot)
            traceInts += snapshot.size
            if (foundDistance >= 0 || traceInts > MAX_TRACE_INTS) break
        }

        if (foundDistance < 0) {
            // The trace budget was exceeded before the search finished. A
            // replace-the-middle script is stable and still linear in input size.
            return listOf(
                Edit(EditType.DELETE, 0, n, 0, 0),
                Edit(EditType.INSERT, n, n, 0, m)
            )
        }

        return backtrack(n, m, foundDistance, trace)
    }

    private fun backtrack(
        n: Int,
        m: Int,
        distance: Int,
        trace: List<IntArray>
    ): List<Edit> {
        val reversed = ArrayList<EditType>()
        var x = n
        var y = m
        var d = distance
        while (d > 0) {
            val previous = trace[d - 1]
            val k = x - y
            val previousK: Int
            val previousX: Int
            if (k == -d || (k != d && value(previous, d - 1, k - 1) <
                    value(previous, d - 1, k + 1))
            ) {
                previousK = k + 1
                previousX = value(previous, d - 1, previousK)
            } else {
                previousK = k - 1
                previousX = value(previous, d - 1, previousK)
            }
            val previousY = previousX - previousK
            while (x > previousX && y > previousY) {
                reversed.add(EditType.EQUAL)
                x--
                y--
            }
            if (x == previousX) {
                reversed.add(EditType.INSERT)
                y--
            } else {
                reversed.add(EditType.DELETE)
                x--
            }
            d--
        }

        // Remaining lines are the common diagonal found at distance zero.
        while (x > 0 && y > 0) {
            reversed.add(EditType.EQUAL)
            x--
            y--
        }
        while (x > 0) {
            reversed.add(EditType.DELETE)
            x--
        }
        while (y > 0) {
            reversed.add(EditType.INSERT)
            y--
        }

        val edits = ArrayList<Edit>()
        var oldIndex = 0
        var newIndex = 0
        var runStart = 0
        while (runStart < reversed.size) {
            val type = reversed[reversed.size - 1 - runStart]
            var runEnd = runStart + 1
            while (runEnd < reversed.size &&
                reversed[reversed.size - 1 - runEnd] == type
            ) {
                runEnd++
            }
            val oldLength = when (type) {
                EditType.EQUAL, EditType.DELETE -> runEnd - runStart
                EditType.INSERT -> 0
            }
            val newLength = when (type) {
                EditType.EQUAL, EditType.INSERT -> runEnd - runStart
                EditType.DELETE -> 0
            }
            edits.add(
                Edit(
                    type,
                    oldIndex,
                    oldIndex + oldLength,
                    newIndex,
                    newIndex + newLength
                )
            )
            oldIndex += oldLength
            newIndex += newLength
            runStart = runEnd
        }
        return normalizeReplaceOrder(edits)
    }

    /**
     * Myers backtracking can reconstruct a replacement as insert-then-delete.
     * Git (and conventional unified diffs) prints deletions before insertions
     * at the same location, so swap those adjacent runs.
     */
    private fun normalizeReplaceOrder(edits: List<Edit>): List<Edit> {
        if (edits.size < 2) return edits
        val result = ArrayList<Edit>(edits.size)
        var index = 0
        while (index < edits.size) {
            val first = edits[index]
            val second = edits.getOrNull(index + 1)
            if (second != null &&
                first.type == EditType.INSERT &&
                second.type == EditType.DELETE &&
                first.oldStart == second.oldStart &&
                first.newEnd == second.newStart
            ) {
                result.add(
                    Edit(
                        EditType.DELETE,
                        second.oldStart,
                        second.oldEnd,
                        first.newStart,
                        first.newStart
                    )
                )
                result.add(
                    Edit(
                        EditType.INSERT,
                        second.oldEnd,
                        second.oldEnd,
                        first.newStart,
                        first.newEnd
                    )
                )
                index += 2
            } else {
                result.add(first)
                index++
            }
        }
        return result
    }

    /** Looks up diagonal [k] in a snapshot that belongs to distance [distance]. */
    private fun value(snapshot: IntArray, distance: Int, k: Int): Int {
        val index = k + distance
        if (index < 0 || index >= snapshot.size) {
            return -1
        }
        return snapshot[index]
    }

    private fun equal(oldStart: Int, oldEnd: Int, newStart: Int): Edit =
        Edit(EditType.EQUAL, oldStart, oldEnd, newStart, newStart + (oldEnd - oldStart))

    private fun addEdit(
        target: MutableList<Edit>,
        type: EditType,
        oldStart: Int,
        oldEnd: Int,
        newStart: Int,
        newEnd: Int
    ) {
        if (oldStart == oldEnd && newStart == newEnd) return
        val previous = target.lastOrNull()
        if (previous != null &&
            previous.type == type &&
            previous.oldEnd == oldStart &&
            previous.newEnd == newStart
        ) {
            target[target.lastIndex] = Edit(
                type,
                previous.oldStart,
                oldEnd,
                previous.newStart,
                newEnd
            )
        } else {
            target.add(Edit(type, oldStart, oldEnd, newStart, newEnd))
        }
    }

    private companion object {
        /**
         * Roughly 16 MiB of Int storage. A trace this large allows a few
         * thousand differences before the linear fallback takes over, which is
         * far beyond the representative diffs this implementation targets.
         */
        const val MAX_TRACE_INTS: Long = 4_000_000L
    }
}
