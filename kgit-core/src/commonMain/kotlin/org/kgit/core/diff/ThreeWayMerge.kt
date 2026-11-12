package org.kgit.core.diff

import org.kgit.core.util.ByteArrayBuilder

/**
 * Result of a line-oriented three-way content merge.
 *
 * [merged] is the complete post-merge byte stream. When [conflicts] is true it
 * contains Git-style conflict markers unless [binary] is also true, in which
 * case the input was not merged at all and [merged] is a copy of `ours`.
 */
data class MergeResult(
    val merged: ByteArray,
    val conflicts: Boolean,
    val conflictCount: Int = if (conflicts) 1 else 0,
    val binary: Boolean = false
) {
    /** Defensive-copy alias for callers that prefer an explicit name. */
    val mergedBytes: ByteArray get() = merged.copyOf()

    /** Short alias for [merged]. */
    val bytes: ByteArray get() = merged.copyOf()

    /** True when at least one conflict marker region was produced. */
    val hasConflicts: Boolean get() = conflicts

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is MergeResult &&
                conflicts == other.conflicts &&
                conflictCount == other.conflictCount &&
                binary == other.binary &&
                merged.contentEquals(other.merged)
            )

    override fun hashCode(): Int {
        var result = merged.contentHashCode()
        result = 31 * result + conflicts.hashCode()
        result = 31 * result + conflictCount
        result = 31 * result + binary.hashCode()
        return result
    }
}

/**
 * How conflicting regions are rendered, mirroring Git's `merge.conflictStyle`.
 *
 * - [MERGE] is Git's classic two-sided conflict.
 * - [DIFF3] adds the merge-base section between `|||||||` and `=======`.
 * - [ZDIFF3] is [DIFF3] with common leading and trailing lines of the two
 *   sides moved outside the conflict, as Git's `--zdiff3` does.
 */
enum class ConflictStyle {
    MERGE,
    DIFF3,
    ZDIFF3
}

/**
 * A Git-compatible three-way line merge.
 *
 * The implementation follows the observable rules of Git's `text` merge
 * driver: changes are computed independently from the common base towards
 * `ours` and `theirs`, and change regions are combined using the same
 * strict-touching boundary rule Git uses. Conflicting regions can be refined
 * by diffing the two postimages, so common lines inside a coarse conflict are
 * printed outside the markers when possible.
 *
 * [mergeFileStyle] additionally performs Git's `merge-file` conflict
 * simplification (short runs without letters or digits between two conflicts
 * are folded into the conflict). `git merge` applies the same simplification,
 * so the tree merge service enables it as well.
 *
 * Binary input (a NUL byte within the first 8000 bytes of any side) is not
 * merged; the result reports [MergeResult.binary] and returns `ours`.
 */
object ThreeWayMerge {
    /**
     * Lets callers keep the `ThreeWayMerge().merge(...)` spelling while the
     * implementation itself is a stateless singleton.
     */
    operator fun invoke(): ThreeWayMerge = this

    fun merge(
        base: ByteArray,
        ours: ByteArray,
        theirs: ByteArray,
        oursLabel: String = "HEAD",
        theirsLabel: String = "theirs",
        mergeFileStyle: Boolean = false,
        conflictStyle: ConflictStyle = ConflictStyle.MERGE,
        baseLabel: String = "base"
    ): MergeResult {
        if (isBinary(base) || isBinary(ours) || isBinary(theirs)) {
            return MergeResult(
                merged = ours.copyOf(),
                conflicts = true,
                conflictCount = 1,
                binary = true
            )
        }
        if (ours.contentEquals(theirs)) {
            return MergeResult(ours.copyOf(), conflicts = false, conflictCount = 0)
        }

        val baseLines = RawLine.split(base)
        val ourLines = RawLine.split(ours)
        val theirLines = RawLine.split(theirs)
        val ourHunks = hunks(baseLines, ourLines)
        val theirHunks = hunks(baseLines, theirLines)

        if (ourHunks.isEmpty()) {
            return MergeResult(theirs.copyOf(), conflicts = false, conflictCount = 0)
        }
        if (theirHunks.isEmpty()) {
            return MergeResult(ours.copyOf(), conflicts = false, conflictCount = 0)
        }

        val records = mergeHunks(
            ourHunks,
            theirHunks,
            baseLines.size,
            ourLines.size,
            theirLines.size
        )
        when (conflictStyle) {
            // diff3 and zdiff3 deliberately skip the postimage refinement:
            // the base section only makes sense while the conflict still
            // covers the original merged region. Git forces its merge level
            // back to EAGER for both styles.
            ConflictStyle.MERGE -> {
                refineConflicts(ourLines, theirLines, records)
                if (mergeFileStyle) simplifyNonConflicts(ourLines, records)
            }
            ConflictStyle.DIFF3 -> Unit
            ConflictStyle.ZDIFF3 -> refineZdiff3Conflicts(ourLines, theirLines, records)
        }

        val conflictCount = records.count { it.mode == CONFLICT }
        val merged = render(
            baseLines,
            ourLines,
            theirLines,
            records,
            oursLabel,
            theirsLabel,
            conflictStyle,
            baseLabel
        )
        return MergeResult(merged, conflicts = conflictCount > 0, conflictCount = conflictCount)
    }

    /** One contiguous change relative to the base. */
    private class Hunk(
        val baseStart: Int,
        val baseEnd: Int,
        val replacement: List<RawLine>,
        val postStart: Int
    ) {
        val baseLength: Int get() = baseEnd - baseStart
        val postLength: Int get() = replacement.size
    }

    /**
     * A region of the merge result. [mode] is 0 for a conflict, 1 when only the
     * ours side contributes lines, and 2 when only the theirs side does.
     */
    private class MergeRecord(
        var mode: Int,
        val i0: Int,
        var chg0: Int,
        var i1: Int,
        var chg1: Int,
        var i2: Int,
        var chg2: Int
    )

    /**
     * Merge diffs run with the same options as Git's merge machinery: Myers
     * without the indent heuristic (`git merge-file` passes no diff flags).
     * Change compaction is still applied, exactly as `xdl_merge()` does.
     */
    private val lineDiff = MyersDiff(indentHeuristic = false)

    private fun hunks(base: List<RawLine>, side: List<RawLine>): List<Hunk> {
        val edits = lineDiff.diff(base, side).edits
        val result = ArrayList<Hunk>()
        var index = 0
        while (index < edits.size) {
            if (edits[index].type == EditType.EQUAL) {
                index++
                continue
            }
            val first = edits[index]
            var last = first
            while (index + 1 < edits.size && edits[index + 1].type != EditType.EQUAL) {
                index++
                last = edits[index]
            }
            val postStart = first.newStart
            val postEnd = last.newEnd
            result.add(
                Hunk(
                    baseStart = first.oldStart,
                    baseEnd = last.oldEnd,
                    replacement = side.subList(postStart, postEnd).toList(),
                    postStart = postStart
                )
            )
            index++
        }
        return result
    }

    private fun mergeHunks(
        ourHunks: List<Hunk>,
        theirHunks: List<Hunk>,
        baseSize: Int,
        ourSize: Int,
        theirSize: Int
    ): MutableList<MergeRecord> {
        val records = ArrayList<MergeRecord>()
        var ours = 0
        var theirs = 0
        while (ours < ourHunks.size && theirs < theirHunks.size) {
            val first = ourHunks[ours]
            val second = theirHunks[theirs]
            if (first.baseEnd < second.baseStart) {
                append(
                    records,
                    mode = 1,
                    i0 = first.baseStart,
                    chg0 = first.baseLength,
                    i1 = first.postStart,
                    chg1 = first.postLength,
                    i2 = second.postStart - second.baseStart + first.baseStart,
                    chg2 = first.baseLength
                )
                ours++
                continue
            }
            if (second.baseEnd < first.baseStart) {
                append(
                    records,
                    mode = 2,
                    i0 = second.baseStart,
                    chg0 = second.baseLength,
                    i1 = first.postStart - first.baseStart + second.baseStart,
                    chg1 = second.baseLength,
                    i2 = second.postStart,
                    chg2 = second.postLength
                )
                theirs++
                continue
            }

            val identical = first.baseStart == second.baseStart &&
                first.baseLength == second.baseLength &&
                first.postLength == second.postLength &&
                sameLines(first.replacement, second.replacement)
            if (!identical) {
                // The two change regions touch or overlap. Their union is the
                // conflict region; offset arithmetic mirrors the one Git uses
                // when one side starts earlier or changes a different number of
                // base lines.
                val offset = first.baseStart - second.baseStart
                val endOffset = offset + first.baseLength - second.baseLength
                var i0 = first.baseStart
                var i1 = first.postStart
                var i2 = second.postStart
                if (offset > 0) {
                    i0 -= offset
                    i1 -= offset
                } else {
                    i2 += offset
                }
                var chg0 = first.baseStart + first.baseLength - i0
                var chg1 = first.postStart + first.postLength - i1
                var chg2 = second.postStart + second.postLength - i2
                if (endOffset < 0) {
                    chg0 -= endOffset
                    chg1 -= endOffset
                } else {
                    chg2 += endOffset
                }
                append(records, CONFLICT, i0, chg0, i1, chg1, i2, chg2)
            }

            val firstEnd = first.baseEnd
            val secondEnd = second.baseEnd
            if (firstEnd >= secondEnd) theirs++
            if (secondEnd >= firstEnd) ours++
        }

        while (ours < ourHunks.size) {
            val hunk = ourHunks[ours]
            append(
                records,
                mode = 1,
                i0 = hunk.baseStart,
                chg0 = hunk.baseLength,
                i1 = hunk.postStart,
                chg1 = hunk.postLength,
                i2 = hunk.baseStart + (theirSize - baseSize),
                chg2 = hunk.baseLength
            )
            ours++
        }
        while (theirs < theirHunks.size) {
            val hunk = theirHunks[theirs]
            append(
                records,
                mode = 2,
                i0 = hunk.baseStart,
                chg0 = hunk.baseLength,
                i1 = hunk.baseStart + (ourSize - baseSize),
                chg1 = hunk.baseLength,
                i2 = hunk.postStart,
                chg2 = hunk.postLength
            )
            theirs++
        }
        return records
    }

    /**
     * Appends a record, coalescing it with the previous one when their postimage
     * ranges touch. Coalescing a different mode turns the combined region into
     * a conflict, exactly as Git's merge change list does.
     */
    private fun append(
        records: MutableList<MergeRecord>,
        mode: Int,
        i0: Int,
        chg0: Int,
        i1: Int,
        chg1: Int,
        i2: Int,
        chg2: Int
    ) {
        val previous = records.lastOrNull()
        if (previous != null &&
            (i1 <= previous.i1 + previous.chg1 || i2 <= previous.i2 + previous.chg2)
        ) {
            if (mode != previous.mode) previous.mode = CONFLICT
            previous.chg0 = i0 + chg0 - previous.i0
            previous.chg1 = i1 + chg1 - previous.i1
            previous.chg2 = i2 + chg2 - previous.i2
        } else {
            records.add(MergeRecord(mode, i0, chg0, i1, chg1, i2, chg2))
        }
    }

    /**
     * Reduces each conflict to the lines that actually differ between the two
     * postimages. Git does the same before printing markers, which is why a
     * shared prefix or suffix of a coarse conflict appears outside the markers.
     */
    private fun refineConflicts(
        ourLines: List<RawLine>,
        theirLines: List<RawLine>,
        records: MutableList<MergeRecord>
    ) {
        var index = 0
        while (index < records.size) {
            val record = records[index]
            if (record.mode != CONFLICT || record.chg1 == 0 || record.chg2 == 0) {
                index++
                continue
            }
            val ourChunkStart = record.i1
            val theirChunkStart = record.i2
            val ourChunk = ourLines.subList(record.i1, record.i1 + record.chg1)
            val theirChunk = theirLines.subList(record.i2, record.i2 + record.chg2)
            val edits = lineDiff.diff(ourChunk, theirChunk).edits
            val parts = hunksFromEdits(ourChunk, theirChunk, edits)
            if (parts.isEmpty()) {
                // The postimages are identical; keeping one copy is safe and
                // avoids dropping content that the coarse record covered.
                record.mode = 1
                index++
                continue
            }

            val first = parts.first()
            setRecordRange(record, first, ourChunkStart, theirChunkStart)
            var insertAt = index + 1
            for (part in parts.drop(1)) {
                records.add(
                    insertAt++,
                    MergeRecord(
                        mode = CONFLICT,
                        i0 = record.i0,
                        chg0 = record.chg0,
                        i1 = ourChunkStart + part.baseStart,
                        chg1 = part.baseLength,
                        i2 = theirChunkStart + part.postStart,
                        chg2 = part.postLength
                    )
                )
            }
            index = insertAt
        }
    }

    /**
     * Git's zdiff3 refinement: move lines that are common to the leading or
     * trailing edge of both sides outside the conflict. Unlike diff3's
     * two-sided refinement the base range is left untouched, because the base
     * section continues to describe the whole merged region.
     */
    private fun refineZdiff3Conflicts(
        ourLines: List<RawLine>,
        theirLines: List<RawLine>,
        records: MutableList<MergeRecord>
    ) {
        for (record in records) {
            if (record.mode != CONFLICT) continue
            var i1 = record.i1
            var i2 = record.i2
            var chg1 = record.chg1
            var chg2 = record.chg2
            while (chg1 > 0 && chg2 > 0 && ourLines[i1] == theirLines[i2]) {
                chg1--
                chg2--
                i1++
                i2++
            }
            while (chg1 > 0 && chg2 > 0 &&
                ourLines[i1 + chg1 - 1] == theirLines[i2 + chg2 - 1]
            ) {
                chg1--
                chg2--
            }
            record.i1 = i1
            record.i2 = i2
            record.chg1 = chg1
            record.chg2 = chg2
        }
    }

    private fun setRecordRange(
        record: MergeRecord,
        part: Hunk,
        ourChunkStart: Int,
        theirChunkStart: Int
    ) {
        record.i1 = ourChunkStart + part.baseStart
        record.chg1 = part.baseLength
        record.i2 = theirChunkStart + part.postStart
        record.chg2 = part.postLength
    }

    /** Builds hunks from an existing edit list, used by conflict refinement. */
    private fun hunksFromEdits(
        old: List<RawLine>,
        new: List<RawLine>,
        edits: List<Edit>
    ): List<Hunk> {
        val result = ArrayList<Hunk>()
        var index = 0
        while (index < edits.size) {
            if (edits[index].type == EditType.EQUAL) {
                index++
                continue
            }
            val first = edits[index]
            var last = first
            while (index + 1 < edits.size && edits[index + 1].type != EditType.EQUAL) {
                index++
                last = edits[index]
            }
            result.add(
                Hunk(
                    baseStart = first.oldStart,
                    baseEnd = last.oldEnd,
                    replacement = new.subList(first.newStart, last.newEnd).toList(),
                    postStart = first.newStart
                )
            )
            index++
        }
        return result
    }

    /**
     * Git's `merge-file` style simplification: two conflicts with at most three
     * non-conflicting lines between them (or only non-alphanumeric lines) are
     * reported as one conflict.
     */
    private fun simplifyNonConflicts(
        ourLines: List<RawLine>,
        records: MutableList<MergeRecord>
    ) {
        var index = 0
        while (index + 1 < records.size) {
            val first = records[index]
            val second = records[index + 1]
            if (first.mode == CONFLICT && second.mode == CONFLICT) {
                val begin = first.i1 + first.chg1
                val end = second.i1
                val gap = end - begin
                val containsAlnum = begin < end && linesContainAlnum(ourLines, begin, end)
                if (gap <= 3 || !containsAlnum) {
                    first.chg1 = second.i1 + second.chg1 - first.i1
                    first.chg2 = second.i2 + second.chg2 - first.i2
                    records.removeAt(index + 1)
                    continue
                }
            }
            index++
        }
    }

    private fun linesContainAlnum(lines: List<RawLine>, start: Int, end: Int): Boolean {
        for (index in start until end) {
            val content = lines[index].content
            for (byte in content) {
                val value = byte.toInt() and 0xFF
                if (value in 'a'.code..'z'.code ||
                    value in 'A'.code..'Z'.code ||
                    value in '0'.code..'9'.code
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun render(
        baseLines: List<RawLine>,
        ourLines: List<RawLine>,
        theirLines: List<RawLine>,
        records: List<MergeRecord>,
        oursLabel: String,
        theirsLabel: String,
        conflictStyle: ConflictStyle,
        baseLabel: String
    ): ByteArray {
        val out = ByteArrayBuilder(maxOf(ourLines.size * 16, 32))
        var position = 0
        for (record in records) {
            when (record.mode) {
                CONFLICT -> {
                    writeLines(out, ourLines, position, record.i1, addNewline = false, crlf = false)
                    val crlf = needsCrLf(baseLines, ourLines, theirLines, record)
                    writeMarker(out, '<', oursLabel, crlf)
                    writeLines(
                        out,
                        ourLines,
                        record.i1,
                        record.i1 + record.chg1,
                        addNewline = true,
                        crlf = crlf
                    )
                    if (conflictStyle != ConflictStyle.MERGE) {
                        writeMarker(out, '|', baseLabel, crlf)
                        writeLines(
                            out,
                            baseLines,
                            record.i0,
                            record.i0 + record.chg0,
                            addNewline = true,
                            crlf = crlf
                        )
                    }
                    writeMarker(out, '=', "", crlf)
                    writeLines(
                        out,
                        theirLines,
                        record.i2,
                        record.i2 + record.chg2,
                        addNewline = true,
                        crlf = crlf
                    )
                    writeMarker(out, '>', theirsLabel, crlf)
                    position = record.i1 + record.chg1
                }
                1 -> {
                    writeLines(
                        out,
                        ourLines,
                        position,
                        record.i1,
                        addNewline = false,
                        crlf = false
                    )
                    writeLines(
                        out,
                        ourLines,
                        record.i1,
                        record.i1 + record.chg1,
                        addNewline = false,
                        crlf = false
                    )
                    position = record.i1 + record.chg1
                }
                2 -> {
                    writeLines(
                        out,
                        ourLines,
                        position,
                        record.i1,
                        addNewline = false,
                        crlf = false
                    )
                    writeLines(
                        out,
                        theirLines,
                        record.i2,
                        record.i2 + record.chg2,
                        addNewline = false,
                        crlf = false
                    )
                    position = record.i1 + record.chg1
                }
            }
        }
        writeLines(
            out,
            ourLines,
            position,
            ourLines.size,
            addNewline = false,
            crlf = false
        )
        return out.toByteArray()
    }

    private fun writeMarker(
        out: ByteArrayBuilder,
        character: Char,
        label: String,
        crlf: Boolean
    ) {
        repeat(7) { out.writeByte(character.code) }
        if (label.isNotEmpty()) {
            out.writeByte(' '.code)
            out.writeUtf8(label)
        }
        if (crlf) out.writeByte('\r'.code)
        out.writeByte('\n'.code)
    }

    private fun writeLines(
        out: ByteArrayBuilder,
        lines: List<RawLine>,
        start: Int,
        end: Int,
        addNewline: Boolean,
        crlf: Boolean
    ) {
        for (index in start until end) {
            val line = lines[index]
            out.write(line.content)
            if (line.hasNewline) {
                out.writeByte('\n'.code)
            } else if (addNewline) {
                if (crlf) out.writeByte('\r'.code)
                out.writeByte('\n'.code)
            }
        }
    }

    /**
     * Mirrors Git's CRLF detection for conflict markers. It only turns on CRLF
     * markers when the lines surrounding the conflict and the first base line
     * all use CRLF.
     */
    private fun needsCrLf(
        baseLines: List<RawLine>,
        ourLines: List<RawLine>,
        theirLines: List<RawLine>,
        record: MergeRecord
    ): Boolean {
        var needs = eolCrLf(ourLines, if (record.i1 > 0) record.i1 - 1 else 0)
        if (needs != 0) {
            needs = eolCrLf(theirLines, if (record.i2 > 0) record.i2 - 1 else 0)
        }
        if (needs != 0) {
            needs = eolCrLf(baseLines, 0)
        }
        return needs > 0
    }

    /** 1 for CRLF, 0 for LF-only, -1 when the style cannot be determined. */
    private fun eolCrLf(lines: List<RawLine>, index: Int): Int {
        if (lines.isEmpty()) return -1
        if (index !in lines.indices) return -1
        val line = lines[index]
        if (index < lines.size - 1) {
            val content = line.content
            return if (line.hasNewline && content.size >= 1 &&
                content[content.size - 1] == '\r'.code.toByte()
            ) {
                1
            } else {
                0
            }
        }
        val content = line.content
        if (content.isNotEmpty() && line.hasNewline) {
            return if (content[content.size - 1] == '\r'.code.toByte()) 1 else 0
        }
        if (index == 0) return -1
        val previous = lines[index - 1]
        val previousContent = previous.content
        return if (previous.hasNewline && previousContent.isNotEmpty() &&
            previousContent[previousContent.size - 1] == '\r'.code.toByte()
        ) {
            1
        } else {
            0
        }
    }

    private fun sameLines(left: List<RawLine>, right: List<RawLine>): Boolean {
        if (left.size != right.size) return false
        for (index in left.indices) {
            if (left[index] != right[index]) return false
        }
        return true
    }

    private fun isBinary(data: ByteArray): Boolean {
        val limit = minOf(data.size, BINARY_PROBE_BYTES)
        for (index in 0 until limit) {
            if (data[index] == 0.toByte()) return true
        }
        return false
    }

    private const val CONFLICT: Int = 0
    private const val BINARY_PROBE_BYTES: Int = 8000
}
