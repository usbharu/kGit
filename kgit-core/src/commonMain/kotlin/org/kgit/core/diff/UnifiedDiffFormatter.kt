package org.kgit.core.diff

import org.kgit.core.ObjectId
import org.kgit.core.objects.FileMode
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.GitPathQuote

/** Output selection and unified-diff context options. */
data class UnifiedDiffOptions(
    val contextLines: Int = 3,
    val nameOnly: Boolean = false,
    val nameStatus: Boolean = false,
    val stat: Boolean = false,
    val quotePaths: Boolean = true,
    /** Match `git diff`'s default indent heuristic; `--no-indent-heuristic` turns it off. */
    val indentHeuristic: Boolean = true
) {
    init {
        require(contextLines >= 0) { "contextLines must not be negative: $contextLines" }
    }
}

/**
 * Formats [DiffEntry] values like `git diff --no-color`.
 *
 * The unified output reproduces Git's headers, mode lines, index abbreviations,
 * C-quoted paths, three-line context and `\ No newline at end of file` markers.
 * Name-only, name-status and stat modes are also supported. Stat bar scaling is
 * intentionally simple for very large changes; paths, counts and summaries are
 * still Git-compatible.
 */
class UnifiedDiffFormatter(
    private val options: UnifiedDiffOptions = UnifiedDiffOptions()
) {
    fun format(entries: List<DiffEntry>): ByteArray {
        val sorted = entries.sortedWith(ENTRY_ORDER)
        return when {
            options.nameOnly -> formatNameOnly(sorted)
            options.nameStatus -> formatNameStatus(sorted)
            options.stat -> formatStat(sorted)
            else -> formatUnified(sorted)
        }
    }

    /** Formats a list of entries into a UTF-8 string, for tests and diagnostics. */
    fun formatToString(entries: List<DiffEntry>): String = format(entries).decodeToString()

    private fun formatNameOnly(entries: List<DiffEntry>): ByteArray {
        val builder = ByteArrayBuilder()
        for (entry in entries) {
            builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
            builder.writeByte('\n'.code)
        }
        return builder.toByteArray()
    }

    private fun formatNameStatus(entries: List<DiffEntry>): ByteArray {
        val builder = ByteArrayBuilder()
        for (entry in entries) {
            builder.writeByte(entry.status.letter.code)
            builder.writeByte('\t'.code)
            builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
            builder.writeByte('\n'.code)
        }
        return builder.toByteArray()
    }

    private fun formatStat(entries: List<DiffEntry>): ByteArray {
        if (entries.isEmpty()) return ByteArray(0)
        val rows = entries.map { StatRow(it, statCounts(it)) }
        val pathWidth = rows.maxOf { displayWidth(quotedPath(it.entry)) }
        val hasBinary = rows.any { it.counts.binary }
        val maxTextCount = rows.filter { !it.counts.binary }
            .maxOfOrNull { it.counts.insertions + it.counts.deletions } ?: 0
        val numberWidth = maxOf(
            if (hasBinary) 3 else 1,
            maxTextCount.toString().length
        )
        val graphWidth = maxOf(0, 74 - pathWidth - numberWidth)

        val builder = ByteArrayBuilder()
        for (row in rows) {
            val path = quotedPath(row.entry)
            builder.writeByte(' '.code)
            builder.write(path)
            repeat(pathWidth - displayWidth(path)) { builder.writeByte(' '.code) }
            builder.writeAscii(" | ")
            if (row.counts.binary) {
                builder.writeAscii("Bin ")
                builder.writeAscii((row.entry.oldData?.size ?: 0).toString())
                builder.writeAscii(" -> ")
                builder.writeAscii((row.entry.newData?.size ?: 0).toString())
                builder.writeAscii(" bytes")
            } else {
                val count = row.counts.insertions + row.counts.deletions
                val number = count.toString().padStart(numberWidth, ' ')
                builder.writeAscii(number)
                val bars = scaleBars(
                    row.counts.insertions,
                    row.counts.deletions,
                    graphWidth
                )
                if (bars.isNotEmpty()) {
                    builder.writeByte(' '.code)
                    builder.writeAscii(bars)
                }
            }
            builder.writeByte('\n'.code)
        }

        val insertions = rows.sumOf { it.counts.insertions }
        val deletions = rows.sumOf { it.counts.deletions }
        builder.writeByte(' '.code)
        builder.writeAscii(rows.size.toString())
        builder.writeAscii(if (rows.size == 1) " file changed" else " files changed")
        if (insertions == 0 && deletions == 0) {
            builder.writeAscii(", 0 insertions(+), 0 deletions(-)")
        } else {
            if (insertions > 0) {
                builder.writeAscii(", $insertions ")
                builder.writeAscii(if (insertions == 1) "insertion(+)" else "insertions(+)")
            }
            if (deletions > 0) {
                builder.writeAscii(", $deletions ")
                builder.writeAscii(if (deletions == 1) "deletion(-)" else "deletions(-)")
            }
        }
        builder.writeByte('\n'.code)
        return builder.toByteArray()
    }

    private fun formatUnified(entries: List<DiffEntry>): ByteArray {
        val builder = ByteArrayBuilder()
        // Git prints combined diffs first, then plain `Unmerged path:` lines for
        // shapes it cannot represent as a combined diff.
        val ordered = if (entries.any { it.unmerged }) {
            entries.filter { it.unmerged && it.combined } +
                entries.filter { it.unmerged && !it.combined } +
                entries.filter { !it.unmerged }
        } else {
            entries
        }
        for (entry in ordered) {
            if (entry.unmerged) {
                if (entry.combined) {
                    emitCombined(builder, entry)
                } else {
                    builder.writeAscii("* Unmerged path ")
                    builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
                    builder.writeByte('\n'.code)
                }
                continue
            }
            if (entry.status == DiffStatus.TYPE_CHANGED) {
                // A type change is two independent half-diffs. Whether one
                // side is binary says nothing about the other, so each side
                // decides from its own data (binary file -> symlink keeps the
                // symlink target hunk).
                emitSingle(
                    builder,
                    entry.pathBytes,
                    oldMode = entry.oldMode,
                    newMode = null,
                    oldId = entry.oldId,
                    newId = null,
                    oldData = entry.oldData,
                    newData = null
                )
                emitSingle(
                    builder,
                    entry.pathBytes,
                    oldMode = null,
                    newMode = entry.newMode,
                    oldId = null,
                    newId = entry.newId,
                    oldData = null,
                    newData = entry.newData
                )
            } else {
                emitSingle(
                    builder,
                    entry.pathBytes,
                    entry.oldMode,
                    entry.newMode,
                    entry.oldId,
                    entry.newId,
                    entry.oldData,
                    entry.newData,
                    entry.binary
                )
            }
        }
        return builder.toByteArray()
    }

    /**
     * Emits Git's two-parent combined diff for a conflicted worktree file.
     *
     * Only the common conflict-marker shape is handled: every line of both
     * index stages appears in the worktree, so no parent-only deletion lines
     * need to be interleaved. Other shapes fall back to `Unmerged path: ...`
     * in [formatUnified].
     */
    private fun emitCombined(builder: ByteArrayBuilder, entry: DiffEntry) {
        val stage2Data = entry.stage2Data
        val stage3Data = entry.stage3Data
        val worktreeData = entry.newData
        val stage2Id = entry.stage2Id
        val stage3Id = entry.stage3Id
        if (stage2Data == null || stage3Data == null || worktreeData == null ||
            stage2Id == null || stage3Id == null
        ) {
            builder.writeAscii("* Unmerged path ")
            builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
            builder.writeByte('\n'.code)
            return
        }

        val ours = RawLine.split(stage2Data)
        val theirs = RawLine.split(stage3Data)
        val result = RawLine.split(worktreeData)
        val oursMap = matchParent(ours, result)
        val theirsMap = matchParent(theirs, result)
        if (oursMap == null || theirsMap == null) {
            builder.writeAscii("* Unmerged path ")
            builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
            builder.writeByte('\n'.code)
            return
        }

        builder.writeAscii("diff --cc ")
        builder.write(quotedPath(entry))
        builder.writeByte('\n'.code)
        builder.writeAscii("index ")
        builder.writeAscii(abbreviate(stage2Id))
        builder.writeByte(','.code)
        builder.writeAscii(abbreviate(stage3Id))
        builder.writeAscii("..0000000\n")
        builder.writeAscii("--- ")
        builder.write(quotedWithPrefix("a/", entry.pathBytes))
        builder.writeByte('\n'.code)
        builder.writeAscii("+++ ")
        builder.write(quotedWithPrefix("b/", entry.pathBytes))
        builder.writeByte('\n'.code)

        val changed = result.indices.filter { oursMap[it] < 0 || theirsMap[it] < 0 }
        if (changed.isEmpty()) return
        var change = 0
        while (change < changed.size) {
            val first = changed[change]
            var start = maxOf(0, first - options.contextLines)
            var end = minOf(result.size, first + 1 + options.contextLines)
            change++
            while (change < changed.size) {
                val next = changed[change]
                val nextStart = maxOf(0, next - options.contextLines)
                if (nextStart > end) break
                end = maxOf(end, minOf(result.size, next + 1 + options.contextLines))
                change++
            }

            val oursRange = parentRange(oursMap, start, end)
            val theirsRange = parentRange(theirsMap, start, end)
            builder.writeAscii("@@@ -")
            builder.writeAscii(combinedRange(oursRange.first, oursRange.second))
            builder.writeAscii(" -")
            builder.writeAscii(combinedRange(theirsRange.first, theirsRange.second))
            builder.writeAscii(" +")
            builder.writeAscii(combinedRange(start + 1, end - start))
            builder.writeAscii(" @@@\n")

            for (index in start until end) {
                // Git's columns are (ours/stage 2, theirs/stage 3). A space
                // marks a line present in that parent; '+' an insertion.
                builder.writeByte(if (oursMap[index] >= 0) ' '.code else '+'.code)
                builder.writeByte(if (theirsMap[index] >= 0) ' '.code else '+'.code)
                val line = result[index]
                builder.write(line.content)
                builder.writeByte('\n'.code)
                if (!line.hasNewline) {
                    builder.writeAscii("\\ No newline at end of file\n")
                }
            }
        }
    }

    private fun matchParent(parent: List<RawLine>, result: List<RawLine>): IntArray? {
        val mapping = IntArray(result.size) { -1 }
        var parentIndex = 0
        for (index in result.indices) {
            if (parentIndex < parent.size && parent[parentIndex] == result[index]) {
                mapping[index] = parentIndex
                parentIndex++
            }
        }
        return if (parentIndex == parent.size) mapping else null
    }

    private fun parentRange(mapping: IntArray, start: Int, end: Int): Pair<Int, Int> {
        var count = 0
        var first = -1
        for (index in start until end) {
            if (mapping[index] >= 0) {
                if (first < 0) first = mapping[index]
                count++
            }
        }
        return if (count == 0) {
            var before = 0
            for (index in 0 until start) if (mapping[index] >= 0) before++
            before to 0
        } else {
            (first + 1) to count
        }
    }

    private fun emitSingle(
        builder: ByteArrayBuilder,
        pathBytes: ByteArray,
        oldMode: FileMode?,
        newMode: FileMode?,
        oldId: ObjectId?,
        newId: ObjectId?,
        oldData: ByteArray?,
        newData: ByteArray?,
        declaredBinary: Boolean = false
    ) {
        val oldPath = quotedWithPrefix("a/", pathBytes)
        val newPath = quotedWithPrefix("b/", pathBytes)
        builder.writeAscii("diff --git ")
        builder.write(oldPath)
        builder.writeByte(' '.code)
        builder.write(newPath)
        builder.writeByte('\n'.code)

        when {
            oldMode == null && newMode != null ->
                builder.writeAscii("new file mode ${modeText(newMode)}\n")
            oldMode != null && newMode == null ->
                builder.writeAscii("deleted file mode ${modeText(oldMode)}\n")
            oldMode != null && newMode != null && oldMode != newMode -> {
                builder.writeAscii("old mode ${modeText(oldMode)}\n")
                builder.writeAscii("new mode ${modeText(newMode)}\n")
            }
        }

        val oldBinary = oldData != null && containsNul(oldData)
        val newBinary = newData != null && containsNul(newData)
        val binary = declaredBinary || oldBinary || newBinary ||
            (oldData == null && oldMode?.isGitlink == true) ||
            (newData == null && newMode?.isGitlink == true)

        val idsDiffer = idOrZero(oldId) != idOrZero(newId)
        if (idsDiffer) {
            builder.writeAscii("index ")
            builder.writeAscii(abbreviate(oldId))
            builder.writeAscii("..")
            builder.writeAscii(abbreviate(newId))
            if (oldMode != null && newMode != null && oldMode == newMode) {
                builder.writeByte(' '.code)
                builder.writeAscii(modeText(oldMode))
            }
            builder.writeByte('\n'.code)
        }

        if (binary) {
            if (idsDiffer) {
                builder.writeAscii("Binary files ")
                if (oldMode == null) {
                    builder.writeAscii("/dev/null")
                } else {
                    builder.write(oldPath)
                }
                builder.writeAscii(" and ")
                if (newMode == null) {
                    builder.writeAscii("/dev/null")
                } else {
                    builder.write(newPath)
                }
                builder.writeAscii(" differ\n")
            }
            return
        }

        val oldLines = oldData?.takeIf { it.isNotEmpty() }?.let { RawLine.split(it) }
            ?: emptyList()
        val newLines = newData?.takeIf { it.isNotEmpty() }?.let { RawLine.split(it) }
            ?: emptyList()
        if (oldLines.isEmpty() && newLines.isEmpty()) return
        val edits = MyersDiff(options.indentHeuristic).diff(oldLines, newLines)
        if (edits.isEmpty()) return

        writeFileHeader(builder, "--- ", "a/", pathBytes, oldMode)
        writeFileHeader(builder, "+++ ", "b/", pathBytes, newMode)
        writeHunks(builder, edits, oldLines, newLines)
    }

    private fun writeFileHeader(
        builder: ByteArrayBuilder,
        marker: String,
        prefix: String,
        pathBytes: ByteArray,
        mode: FileMode?
    ) {
        builder.writeAscii(marker)
        if (mode == null) {
            builder.writeAscii("/dev/null")
        } else {
            val raw = prefix.encodeToByteArray() + pathBytes
            val quoted = GitPathQuote.quote(raw, options.quotePaths)
            builder.write(quoted)
            val startsQuoted = quoted.isNotEmpty() && quoted[0] == '"'.code.toByte()
            if (!startsQuoted && raw.any { (it.toInt() and 0xFF) <= 0x20 }) {
                builder.writeByte('\t'.code)
            }
        }
        builder.writeByte('\n'.code)
    }

    private fun writeHunks(
        builder: ByteArrayBuilder,
        edits: EditList,
        oldLines: List<RawLine>,
        newLines: List<RawLine>
    ) {
        val ops = ArrayList<LineOp>()
        for (edit in edits.edits) {
            when (edit.type) {
                EditType.EQUAL -> repeat(edit.oldLength) { ops.add(LineOp(EQUAL_OP)) }
                EditType.DELETE -> repeat(edit.oldLength) { ops.add(LineOp(DELETE_OP)) }
                EditType.INSERT -> repeat(edit.newLength) { ops.add(LineOp(INSERT_OP)) }
            }
        }
        if (ops.none { it.kind != EQUAL_OP }) return

        val oldPrefix = IntArray(ops.size + 1)
        val newPrefix = IntArray(ops.size + 1)
        for (index in ops.indices) {
            oldPrefix[index + 1] = oldPrefix[index] + if (ops[index].kind == INSERT_OP) 0 else 1
            newPrefix[index + 1] = newPrefix[index] + if (ops[index].kind == DELETE_OP) 0 else 1
        }

        val changes = ops.indices.filter { ops[it].kind != EQUAL_OP }
        var change = 0
        while (change < changes.size) {
            val first = changes[change]
            var groupStart = maxOf(0, first - options.contextLines)
            var groupEnd = minOf(ops.size, first + 1 + options.contextLines)
            change++
            while (change < changes.size) {
                val next = changes[change]
                val nextStart = maxOf(0, next - options.contextLines)
                if (nextStart > groupEnd) break
                groupEnd = maxOf(groupEnd, minOf(ops.size, next + 1 + options.contextLines))
                change++
            }

            val oldCount = oldPrefix[groupEnd] - oldPrefix[groupStart]
            val newCount = newPrefix[groupEnd] - newPrefix[groupStart]
            val oldStart = if (oldCount == 0) oldPrefix[groupStart] else oldPrefix[groupStart] + 1
            val newStart = if (newCount == 0) newPrefix[groupStart] else newPrefix[groupStart] + 1

            builder.writeAscii("@@ -")
            builder.writeAscii(formatRange(oldStart, oldCount))
            builder.writeAscii(" +")
            builder.writeAscii(formatRange(newStart, newCount))
            builder.writeAscii(" @@")
            findHeading(oldStart, oldCount, oldLines)?.let {
                builder.writeByte(' '.code)
                builder.write(it)
            }
            builder.writeByte('\n'.code)

            for (index in groupStart until groupEnd) {
                val kind = ops[index].kind
                val prefix = when (kind) {
                    EQUAL_OP -> ' '
                    DELETE_OP -> '-'
                    else -> '+'
                }
                builder.writeByte(prefix.code)
                val lineIndex = when (kind) {
                    EQUAL_OP -> oldPrefix[index]
                    DELETE_OP -> oldPrefix[index]
                    else -> newPrefix[index]
                }
                val line = when (kind) {
                    INSERT_OP -> newLines[lineIndex]
                    else -> oldLines[lineIndex]
                }
                builder.write(line.content)
                builder.writeByte('\n'.code)
                if (!line.hasNewline) {
                    builder.writeAscii("\\ No newline at end of file\n")
                }
            }
        }
    }

    /**
     * Git's default hunk heading heuristic: walk backwards from the line before
     * the hunk and use the first line starting with an ASCII letter, `_` or `$`,
     * with trailing whitespace removed.
     */
    private fun findHeading(
        oldStart: Int,
        oldCount: Int,
        oldLines: List<RawLine>
    ): ByteArray? {
        if (oldLines.isEmpty()) return null
        var index = if (oldCount == 0) oldStart - 1 else oldStart - 2
        if (index >= oldLines.size) index = oldLines.size - 1
        while (index >= 0) {
            val content = oldLines[index].content
            if (content.isNotEmpty()) {
                val first = content[0].toInt() and 0xFF
                val isIdentifierStart = first in 'a'.code..'z'.code ||
                    first in 'A'.code..'Z'.code ||
                    first == '_'.code ||
                    first == '$'.code
                if (isIdentifierStart) {
                    var end = content.size
                    while (end > 0 && (content[end - 1].toInt() and 0xFF) <= 0x20) end--
                    if (end > 0) return content.copyOfRange(0, end)
                }
            }
            index--
        }
        return null
    }

    private fun formatRange(start: Int, count: Int): String =
        if (count == 1) start.toString() else "$start,$count"

    private fun combinedRange(start: Int, count: Int): String = "$start,$count"

    private fun quotedPath(entry: DiffEntry): ByteArray =
        GitPathQuote.quote(entry.pathBytes, options.quotePaths)

    private fun quotedWithPrefix(prefix: String, pathBytes: ByteArray): ByteArray =
        GitPathQuote.quote(prefix.encodeToByteArray() + pathBytes, options.quotePaths)

    private fun modeText(mode: FileMode): String =
        mode.toString().padStart(6, '0')

    private fun abbreviate(id: ObjectId?): String =
        if (id == null) "0000000" else id.name().substring(0, 7)

    private fun idOrZero(id: ObjectId?): ObjectId = id ?: ObjectId.ZERO

    private fun statCounts(entry: DiffEntry): StatCounts {
        if (entry.binary) return StatCounts(0, 0, binary = true)
        val oldLines = entry.oldData?.let { RawLine.split(it) } ?: emptyList()
        val newLines = entry.newData?.let { RawLine.split(it) } ?: emptyList()
        val edits = MyersDiff().diff(oldLines, newLines)
        var insertions = 0
        var deletions = 0
        for (edit in edits.edits) {
            when (edit.type) {
                EditType.INSERT -> insertions += edit.newLength
                EditType.DELETE -> deletions += edit.oldLength
                EditType.EQUAL -> Unit
            }
        }
        return StatCounts(insertions, deletions, binary = false)
    }

    private fun scaleBars(insertions: Int, deletions: Int, graphWidth: Int): String {
        val total = insertions + deletions
        if (total == 0 || graphWidth <= 0) return ""
        if (total <= graphWidth) {
            return "+".repeat(insertions) + "-".repeat(deletions)
        }
        val plus = (insertions.toLong() * graphWidth / total).toInt()
        val minus = (deletions.toLong() * graphWidth / total).toInt()
        return "+".repeat(plus) + "-".repeat(minus)
    }

    private fun containsNul(data: ByteArray): Boolean {
        val limit = minOf(data.size, 8000)
        for (index in 0 until limit) {
            if (data[index] == 0.toByte()) return true
        }
        return false
    }

    /**
     * Terminal columns used by Git's stat alignment. Valid UTF-8 is measured by
     * code point with East Asian wide characters counting as two columns; raw
     * escape sequences in quoted paths therefore count as their ASCII length.
     */
    private fun displayWidth(bytes: ByteArray): Int {
        val text = bytes.decodeToString()
        var width = 0
        var index = 0
        while (index < text.length) {
            val first = text[index]
            val firstCode = first.code
            if (firstCode in 0x0300..0x036F ||
                firstCode in 0x1AB0..0x1AFF ||
                firstCode in 0x1DC0..0x1DFF ||
                firstCode in 0x20D0..0x20FF ||
                firstCode in 0xFE20..0xFE2F
            ) {
                index++
                continue
            }
            if (first.isHighSurrogate() &&
                index + 1 < text.length &&
                text[index + 1].isLowSurrogate()
            ) {
                val low = text[index + 1].code
                val codePoint = 0x10000 + ((firstCode - 0xD800) shl 10) +
                    (low - 0xDC00)
                width += if (isWideCodePoint(codePoint)) 2 else 1
                index += 2
                continue
            }
            width += if (isWideCodePoint(firstCode)) 2 else 1
            index++
        }
        return width
    }

    private fun isWideCodePoint(codePoint: Int): Boolean = when {
        codePoint in 0x1100..0x115F -> true
        codePoint in 0x2329..0x232A -> true
        codePoint in 0x2E80..0xA4CF && codePoint != 0x303F -> true
        codePoint in 0xAC00..0xD7A3 -> true
        codePoint in 0xF900..0xFAFF -> true
        codePoint in 0xFE10..0xFE19 -> true
        codePoint in 0xFE30..0xFE6F -> true
        codePoint in 0xFF00..0xFF60 -> true
        codePoint in 0xFFE0..0xFFE6 -> true
        codePoint in 0x1F300..0x1F64F -> true
        codePoint in 0x1F900..0x1F9FF -> true
        codePoint in 0x20000..0x3FFFD -> true
        else -> false
    }

    private data class StatCounts(
        val insertions: Int,
        val deletions: Int,
        val binary: Boolean
    )

    private data class StatRow(val entry: DiffEntry, val counts: StatCounts)

    private data class LineOp(val kind: Int)

    private companion object {
        const val EQUAL_OP = 0
        const val DELETE_OP = 1
        const val INSERT_OP = 2

        val ENTRY_ORDER = Comparator<DiffEntry> { left, right ->
            val common = minOf(left.pathBytes.size, right.pathBytes.size)
            var index = 0
            while (index < common) {
                val a = left.pathBytes[index].toInt() and 0xFF
                val b = right.pathBytes[index].toInt() and 0xFF
                if (a != b) return@Comparator a - b
                index++
            }
            left.pathBytes.size - right.pathBytes.size
        }
    }
}
