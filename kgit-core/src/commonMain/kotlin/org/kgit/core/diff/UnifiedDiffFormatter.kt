package org.kgit.core.diff

import org.kgit.core.ObjectId
import org.kgit.core.objects.FileMode
import org.kgit.core.storage.ObjectReader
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
    val indentHeuristic: Boolean = true,
    /**
     * Minimum hex length for object ids in `index` headers (Git default 7).
     * Git rejects lengths below 4 because its object lookup accepts at least
     * four hex characters.
     */
    val abbreviationLength: Int = ObjectId.DEFAULT_ABBREVIATION,
    /**
     * Optional object database used to extend an abbreviation when the
     * minimum prefix is ambiguous, matching Git's collision handling.
     */
    val objectReader: ObjectReader? = null
) {
    init {
        require(contextLines >= 0) { "contextLines must not be negative: $contextLines" }
        require(abbreviationLength in 4..ObjectId.HEX_CHARS) {
            "abbreviationLength must be in 4..${ObjectId.HEX_CHARS}, " +
                "was $abbreviationLength"
        }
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
            if (entry.status == DiffStatus.RENAMED) {
                builder.writeAscii(
                    "R" + (entry.similarity ?: 100).toString().padStart(3, '0') + "\t"
                )
                builder.write(
                    GitPathQuote.quote(
                        entry.oldPathBytes ?: entry.pathBytes,
                        options.quotePaths
                    )
                )
                builder.writeByte('\t'.code)
            } else {
                builder.writeByte(entry.status.letter.code)
                builder.writeByte('\t'.code)
            }
            builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
            builder.writeByte('\n'.code)
        }
        return builder.toByteArray()
    }

    /**
     * Reproduces Git's default 80-column `diff --stat` layout, including the
     * 5/8 filename / 3/8 graph split, filename truncation with `...`, linear
     * bar scaling that keeps at least one column for a non-zero side, and
     * `Unmerged` rows that are excluded from the file summary.
     */
    private fun formatStat(entries: List<DiffEntry>): ByteArray {
        if (entries.isEmpty()) return ByteArray(0)
        val rows = ArrayList<StatRow>()
        for (entry in entries) {
            if (entry.unmerged) {
                rows.add(StatRow(entry, StatCounts(0, 0, binary = false), unmergedRow = true))
                // `git diff --stat` (worktree) also prints the normal diff
                // between stage 2 and the marker-filled worktree file. The
                // unmerged row itself is still excluded from the summary.
                if (entry.combined && entry.stage2Data != null && entry.newData != null) {
                    rows.add(
                        StatRow(
                            entry,
                            statCounts(entry.stage2Data, entry.newData, binary = false)
                        )
                    )
                }
            } else {
                rows.add(StatRow(entry, statCounts(entry)))
            }
        }
        val hasBinary = rows.any { it.counts.binary }
        val maxChange = rows.filter { !it.counts.binary && !it.unmergedRow }
            .maxOfOrNull { it.counts.insertions + it.counts.deletions } ?: 0
        var binWidth = 0
        for (row in rows) {
            if (row.unmergedRow) {
                binWidth = maxOf(binWidth, 8)
            } else if (row.counts.binary) {
                val width = if (showBinarySizes(row.entry)) {
                    14 +
                        decimalWidth(row.entry.oldData?.size ?: 0) +
                        decimalWidth(row.entry.newData?.size ?: 0)
                } else {
                    3
                }
                binWidth = maxOf(binWidth, width)
            }
        }
        var numberWidth = if (hasBinary) 3 else 0
        numberWidth = maxOf(numberWidth, decimalWidth(maxChange))

        var width = STAT_WIDTH
        if (width < 16 + 6 + numberWidth) width = 16 + 6 + numberWidth
        var graphWidth = if (maxChange + 4 > binWidth) maxChange else binWidth - 4
        var nameWidth = rows.maxOf { displayWidth(quotedPath(it.entry)) }
        if (nameWidth + numberWidth + 6 + graphWidth > width) {
            if (graphWidth > width * 3 / 8 - numberWidth - 6) {
                graphWidth = width * 3 / 8 - numberWidth - 6
                if (graphWidth < 6) graphWidth = 6
            }
            if (nameWidth > width - numberWidth - 6 - graphWidth) {
                nameWidth = width - numberWidth - 6 - graphWidth
            } else {
                graphWidth = width - numberWidth - 6 - nameWidth
            }
        }

        val builder = ByteArrayBuilder()
        for (row in rows) {
            val name = statName(row.entry, nameWidth)
            builder.writeByte(' '.code)
            builder.write(name.prefix)
            builder.write(name.name)
            repeat(name.padding) { builder.writeByte(' '.code) }
            builder.writeAscii(" | ")
            if (row.unmergedRow) {
                builder.writeAscii("Unmerged".padStart(numberWidth, ' '))
                builder.writeByte('\n'.code)
                continue
            }
            if (row.counts.binary) {
                builder.writeAscii("Bin".padStart(numberWidth, ' '))
                if (showBinarySizes(row.entry)) {
                    builder.writeByte(' '.code)
                    builder.writeAscii((row.entry.oldData?.size ?: 0).toString())
                    builder.writeAscii(" -> ")
                    builder.writeAscii((row.entry.newData?.size ?: 0).toString())
                    builder.writeAscii(" bytes")
                }
                builder.writeByte('\n'.code)
                continue
            }
            val count = row.counts.insertions + row.counts.deletions
            builder.writeAscii(count.toString().padStart(numberWidth, ' '))
            if (count > 0) {
                builder.writeByte(' '.code)
                builder.writeAscii(
                    scaleBars(
                        row.counts.insertions,
                        row.counts.deletions,
                        graphWidth,
                        maxChange
                    )
                )
            }
            builder.writeByte('\n'.code)
        }

        val totalFiles = rows.count { !it.unmergedRow }
        val insertions = rows.sumOf { it.counts.insertions }
        val deletions = rows.sumOf { it.counts.deletions }
        builder.writeByte(' '.code)
        if (totalFiles == 0) {
            builder.writeAscii("0 files changed\n")
            return builder.toByteArray()
        }
        builder.writeAscii(totalFiles.toString())
        builder.writeAscii(if (totalFiles == 1) " file changed" else " files changed")
        if (insertions > 0 || deletions == 0) {
            builder.writeAscii(", $insertions ")
            builder.writeAscii(if (insertions == 1) "insertion(+)" else "insertions(+)")
        }
        if (deletions > 0 || insertions == 0) {
            builder.writeAscii(", $deletions ")
            builder.writeAscii(if (deletions == 1) "deletion(-)" else "deletions(-)")
        }
        builder.writeByte('\n'.code)
        return builder.toByteArray()
    }

    /**
     * Truncates a stat filename the way Git does: keep the tail, prefix `...`,
     * and then start at the next path separator so the shown suffix is a whole
     * path component when possible.
     */
    private fun statName(entry: DiffEntry, nameWidth: Int): StatName {
        val bytes = quotedPath(entry)
        val fullWidth = displayWidth(bytes)
        if (fullWidth <= nameWidth) {
            return StatName(ByteArray(0), bytes, nameWidth - fullWidth)
        }
        var available = nameWidth - 3
        if (available < 0) available = 0
        var start = suffixStart(bytes, available)
        var slash = start
        while (slash < bytes.size && bytes[slash] != '/'.code.toByte()) slash++
        if (slash < bytes.size) start = slash
        val name = bytes.copyOfRange(start, bytes.size)
        val padding = available - displayWidth(name)
        return StatName("...".encodeToByteArray(), name, if (padding < 0) 0 else padding)
    }

    /** Byte offset after dropping whole code points from the front. */
    private fun suffixStart(bytes: ByteArray, maxWidth: Int): Int {
        var total = 0
        var index = 0
        while (index < bytes.size) {
            val codePoint = nextCodePoint(bytes, index)
            total += codePoint.width
            index += codePoint.length
        }
        var start = 0
        while (total > maxWidth && start < bytes.size) {
            val codePoint = nextCodePoint(bytes, start)
            total -= codePoint.width
            start += codePoint.length
        }
        return start
    }

    private fun nextCodePoint(bytes: ByteArray, index: Int): CodePoint {
        val first = bytes[index].toInt() and 0xFF
        if (first < 0x80) return CodePoint(1, codePointWidth(first))
        val expected = when {
            first and 0xE0 == 0xC0 -> 2
            first and 0xF0 == 0xE0 -> 3
            first and 0xF8 == 0xF0 -> 4
            else -> return CodePoint(1, 1)
        }
        if (index + expected > bytes.size) return CodePoint(1, 1)
        var codePoint = when (expected) {
            2 -> first and 0x1F
            3 -> first and 0x0F
            else -> first and 0x07
        }
        for (offset in 1 until expected) {
            val next = bytes[index + offset].toInt() and 0xFF
            if (next and 0xC0 != 0x80) return CodePoint(1, 1)
            codePoint = (codePoint shl 6) or (next and 0x3F)
        }
        return CodePoint(expected, codePointWidth(codePoint))
    }

    private fun codePointWidth(codePoint: Int): Int = when {
        isZeroWidthCodePoint(codePoint) -> 0
        isWideCodePoint(codePoint) -> 2
        else -> 1
    }

    private fun decimalWidth(value: Int): Int = value.toString().length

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
            if (entry.status == DiffStatus.RENAMED) {
                emitRename(builder, entry)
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

    private fun emitRename(builder: ByteArrayBuilder, entry: DiffEntry) {
        val oldPath = entry.oldPathBytes ?: entry.pathBytes
        builder.writeAscii("diff --git ")
        builder.write(quotedWithPrefix("a/", oldPath))
        builder.writeByte(' '.code)
        builder.write(quotedWithPrefix("b/", entry.pathBytes))
        builder.writeByte('\n'.code)
        if (entry.oldMode != null && entry.newMode != null &&
            entry.oldMode != entry.newMode
        ) {
            builder.writeAscii("old mode ${modeText(entry.oldMode)}\n")
            builder.writeAscii("new mode ${modeText(entry.newMode)}\n")
        }
        builder.writeAscii("similarity index ${entry.similarity ?: 100}%\n")
        builder.writeAscii("rename from ")
        builder.write(GitPathQuote.quote(oldPath, options.quotePaths))
        builder.writeByte('\n'.code)
        builder.writeAscii("rename to ")
        builder.write(GitPathQuote.quote(entry.pathBytes, options.quotePaths))
        builder.writeByte('\n'.code)

        val oldData = entry.oldData
        val newData = entry.newData
        val idsDiffer = idOrZero(entry.oldId) != idOrZero(entry.newId)
        val binary = entry.binary ||
            (oldData != null && containsNul(oldData)) ||
            (newData != null && containsNul(newData))
        if (binary) {
            if (idsDiffer) {
                writeIndexLine(
                    builder,
                    entry.oldId,
                    entry.newId,
                    entry.oldMode,
                    entry.newMode
                )
                builder.writeAscii("Binary files ")
                builder.write(quotedWithPrefix("a/", oldPath))
                builder.writeAscii(" and ")
                builder.write(quotedWithPrefix("b/", entry.pathBytes))
                builder.writeAscii(" differ\n")
            }
            return
        }
        if ((entry.similarity ?: 100) >= 100 || oldData == null || newData == null) return
        if (idsDiffer) {
            writeIndexLine(
                builder,
                entry.oldId,
                entry.newId,
                entry.oldMode,
                entry.newMode
            )
        }
        val oldLines = oldData.takeIf { it.isNotEmpty() }?.let { RawLine.split(it) }
            ?: emptyList()
        val newLines = newData.takeIf { it.isNotEmpty() }?.let { RawLine.split(it) }
            ?: emptyList()
        val edits = MyersDiff(options.indentHeuristic).diff(oldLines, newLines)
        if (edits.isEmpty()) return
        writeFileHeader(builder, "--- ", "a/", oldPath, entry.oldMode)
        writeFileHeader(builder, "+++ ", "b/", entry.pathBytes, entry.newMode)
        writeHunks(builder, edits, oldLines, newLines)
    }

    private fun writeIndexLine(
        builder: ByteArrayBuilder,
        oldId: ObjectId?,
        newId: ObjectId?,
        oldMode: FileMode?,
        newMode: FileMode?
    ) {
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

    private fun quotedPath(entry: DiffEntry): ByteArray {
        val oldPath = entry.oldPathBytes
        if (entry.status == DiffStatus.RENAMED && oldPath != null) {
            return GitPathQuote.quote(
                renameStatPath(oldPath.decodeToString(), entry.path)
                    .encodeToByteArray(),
                options.quotePaths
            )
        }
        return GitPathQuote.quote(entry.pathBytes, options.quotePaths)
    }

    /** Git's `dir/{old => new}` / `{a => b}/file` stat spelling for renames. */
    private fun renameStatPath(oldPath: String, newPath: String): String {
        val oldParts = oldPath.split('/')
        val newParts = newPath.split('/')
        var prefix = 0
        while (prefix < oldParts.size && prefix < newParts.size &&
            oldParts[prefix] == newParts[prefix]
        ) {
            prefix++
        }
        var suffix = 0
        while (suffix < oldParts.size - prefix && suffix < newParts.size - prefix &&
            oldParts[oldParts.size - 1 - suffix] == newParts[newParts.size - 1 - suffix]
        ) {
            suffix++
        }
        val oldMiddle = oldParts.subList(prefix, oldParts.size - suffix).joinToString("/")
        val newMiddle = newParts.subList(prefix, newParts.size - suffix).joinToString("/")
        if (prefix == 0 && suffix == 0) return "$oldPath => $newPath"
        if (oldMiddle.isEmpty() || newMiddle.isEmpty()) return "$oldPath => $newPath"
        return buildString {
            if (prefix > 0) append(oldParts.take(prefix).joinToString("/")).append('/')
            append('{').append(oldMiddle).append(" => ").append(newMiddle).append('}')
            if (suffix > 0) {
                append('/')
                append(oldParts.takeLast(suffix).joinToString("/"))
            }
        }
    }

    private fun quotedWithPrefix(prefix: String, pathBytes: ByteArray): ByteArray =
        GitPathQuote.quote(prefix.encodeToByteArray() + pathBytes, options.quotePaths)

    private fun modeText(mode: FileMode): String =
        mode.toString().padStart(6, '0')

    private fun abbreviate(id: ObjectId?): String {
        val minimum = options.abbreviationLength
        if (id == null) return "0".repeat(minimum)
        val hex = id.name()
        var length = minimum
        val reader = options.objectReader
        if (reader != null) {
            while (length < hex.length) {
                val matches = try {
                    reader.resolveAbbrev(hex.substring(0, length))
                } catch (_: Exception) {
                    emptyList()
                }
                if (matches.size <= 1) break
                length++
            }
        }
        return hex.substring(0, length)
    }

    private fun idOrZero(id: ObjectId?): ObjectId = id ?: ObjectId.ZERO

    /**
     * Git omits the byte counts for a binary mode-only change when both sides
     * come from trees or the index (the blob object id is unchanged). A
     * working-tree side keeps the counts because Git compares the file's
     * current size.
     */
    private fun showBinarySizes(entry: DiffEntry): Boolean =
        entry.oldId == null || entry.newId == null ||
            entry.oldId != entry.newId || entry.newFromWorktree

    private fun statCounts(entry: DiffEntry): StatCounts {
        if (entry.binary) return StatCounts(0, 0, binary = true)
        return statCounts(entry.oldData, entry.newData, binary = false)
    }

    private fun statCounts(
        oldData: ByteArray?,
        newData: ByteArray?,
        binary: Boolean
    ): StatCounts {
        if (binary) return StatCounts(0, 0, binary = true)
        val oldLines = oldData?.let { RawLine.split(it) } ?: emptyList()
        val newLines = newData?.let { RawLine.split(it) } ?: emptyList()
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

    private fun scaleBars(
        insertions: Int,
        deletions: Int,
        graphWidth: Int,
        maxChange: Int
    ): String {
        if (insertions + deletions == 0) return ""
        var add = insertions
        var del = deletions
        if (graphWidth <= maxChange) {
            var total = scaleLinear(insertions + deletions, graphWidth, maxChange)
            // Git always shows at least one column for each non-zero side.
            if (total < 2 && insertions > 0 && deletions > 0) total = 2
            if (insertions < deletions) {
                add = scaleLinear(insertions, graphWidth, maxChange)
                del = total - add
            } else {
                del = scaleLinear(deletions, graphWidth, maxChange)
                add = total - del
            }
        }
        // A very narrow graph can make one rounded side negative; keep the
        // total stable instead of emitting a negative repeat count.
        if (add < 0) add = 0
        if (del < 0) del = 0
        return "+".repeat(add) + "-".repeat(del)
    }

    /** Git's `scale_linear`: reserve one column per non-zero side. */
    private fun scaleLinear(value: Int, width: Int, maxChange: Int): Int {
        if (value <= 0) return 0
        if (width <= 0 || maxChange <= 0) return 1
        return 1 + (value.toLong() * (width - 1) / maxChange).toInt()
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
            if (isZeroWidthCodePoint(firstCode)) {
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

    private fun isZeroWidthCodePoint(codePoint: Int): Boolean = when {
        codePoint in 0x0300..0x036F -> true
        codePoint in 0x1AB0..0x1AFF -> true
        codePoint in 0x1DC0..0x1DFF -> true
        codePoint in 0x20D0..0x20FF -> true
        codePoint in 0xFE20..0xFE2F -> true
        else -> false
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

    private data class StatRow(
        val entry: DiffEntry,
        val counts: StatCounts,
        val unmergedRow: Boolean = false
    )

    private data class StatName(
        val prefix: ByteArray,
        val name: ByteArray,
        val padding: Int
    )

    private data class CodePoint(val length: Int, val width: Int)

    private data class LineOp(val kind: Int)

    private companion object {
        const val EQUAL_OP = 0
        const val DELETE_OP = 1
        const val INSERT_OP = 2

        /** Git's DEFAULT_TERM_WIDTH. */
        const val STAT_WIDTH = 80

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
