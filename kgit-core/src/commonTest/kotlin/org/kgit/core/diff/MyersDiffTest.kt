package org.kgit.core.diff

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MyersDiffTest {
    private val diff = MyersDiff()

    @Test
    fun computesAMinimalScriptForTheClassicSequence() {
        val old = RawLine.lines("A", "B", "C", "A", "B", "B", "A")
        val new = RawLine.lines("C", "B", "A", "B", "A", "C")

        val edits = diff.diff(old, new)
        assertEquals(5, edits.changeCount)
        assertEquals(new, apply(old, new, edits))
        assertContiguous(edits, old.size, new.size)
    }

    @Test
    fun handlesEmptyPrefixInsertDeleteAndReplace() {
        val empty = emptyList<RawLine>()
        val lines = RawLine.lines("a", "b")

        val insertion = diff.diff(empty, lines)
        assertEquals(EditType.INSERT, insertion.edits.single().type)
        assertEquals(lines, apply(empty, lines, insertion))

        val deletion = diff.diff(lines, empty)
        assertEquals(EditType.DELETE, deletion.edits.single().type)
        assertEquals(empty, apply(lines, empty, deletion))

        val replacement = diff.diff(RawLine.lines("a"), RawLine.lines("b"))
        assertEquals(
            listOf(EditType.DELETE, EditType.INSERT),
            replacement.edits.map { it.type }
        )
        assertEquals(RawLine.lines("b"), apply(RawLine.lines("a"), RawLine.lines("b"), replacement))
    }

    @Test
    fun identicalInputsProduceOneEqualEditAndNoChanges() {
        val lines = RawLine.lines("a", "b", "c")
        val edits = diff.diff(lines, lines)
        assertEquals(1, edits.edits.size)
        assertEquals(EditType.EQUAL, edits.edits.single().type)
        assertEquals(0, edits.changeCount)
        assertTrue(edits.isEmpty())
    }

    @Test
    fun allDifferentInputsStillRoundTrip() {
        val old = RawLine.lines("a", "b", "c")
        val new = RawLine.lines("x", "y")
        val edits = diff.diff(old, new)
        assertEquals(old.size + new.size, edits.changeCount)
        assertEquals(new, apply(old, new, edits))
        assertContiguous(edits, old.size, new.size)
    }

    @Test
    fun finalNewlinePresenceIsPartOfLineEquality() {
        val withNewline = listOf(RawLine("same".encodeToByteArray(), hasNewline = true))
        val withoutNewline = listOf(RawLine("same".encodeToByteArray(), hasNewline = false))
        val edits = diff.diff(withNewline, withoutNewline)
        assertEquals(2, edits.changeCount)
        assertEquals(withoutNewline, apply(withNewline, withoutNewline, edits))
    }

    @Test
    fun crlfBytesArePreservedAndNotNormalized() {
        val old = RawLine.split("one\r\ntwo\r\n".encodeToByteArray())
        val new = RawLine.split("one\r\nTWO\r\n".encodeToByteArray())
        val edits = diff.diff(old, new)
        val output = apply(old, new, edits)
        assertEquals(new, output)
        assertEquals(listOf("one\r", "TWO\r"), output.map { it.content.decodeToString() })
    }

    @Test
    fun repeatedCallsAreStable() {
        val old = RawLine.lines("a", "b", "c", "d", "e")
        val new = RawLine.lines("a", "x", "c", "y", "e", "f")
        val first = diff.diff(old, new).edits
        val second = diff.diff(old, new).edits
        assertEquals(first, second)
    }

    @Test
    fun largeIdenticalFilesDoNotBuildAPathologicalTrace() {
        val lines = (0 until 10_000).map { RawLine("line $it".encodeToByteArray(), true) }
        val edits = diff.diff(lines, lines)
        assertEquals(0, edits.changeCount)
        assertEquals(10_000, edits.oldLength)
    }

    @Test
    fun largeEntirelyDifferentFilesUseTheBoundedFallback() {
        val old = (0 until 10_000).map { RawLine("old $it".encodeToByteArray(), true) }
        val new = (0 until 10_000).map { RawLine("new $it".encodeToByteArray(), true) }
        val edits = diff.diff(old, new)
        assertEquals(20_000, edits.changeCount)
        assertEquals(new, apply(old, new, edits))
        assertContiguous(edits, old.size, new.size)
    }

    @Test
    fun rawLineSplitTreatsTrailingNewlineAsTerminatorNotAnExtraLine() {
        assertEquals(0, RawLine.split(ByteArray(0)).size)
        assertEquals(1, RawLine.split("\n".encodeToByteArray()).size)
        assertEquals(2, RawLine.split("a\nb".encodeToByteArray()).size)
        assertEquals(false, RawLine.split("a\nb".encodeToByteArray()).last().hasNewline)
        assertEquals(true, RawLine.split("a\nb\n".encodeToByteArray()).last().hasNewline)
    }

    private fun apply(
        old: List<RawLine>,
        new: List<RawLine>,
        edits: EditList
    ): List<RawLine> {
        val result = ArrayList<RawLine>()
        for (edit in edits.edits) {
            when (edit.type) {
                EditType.EQUAL -> result.addAll(old.subList(edit.oldStart, edit.oldEnd))
                EditType.DELETE -> Unit
                EditType.INSERT -> result.addAll(new.subList(edit.newStart, edit.newEnd))
            }
        }
        return result
    }

    private fun assertContiguous(edits: EditList, oldSize: Int, newSize: Int) {
        var old = 0
        var nextNew = 0
        for (edit in edits.edits) {
            assertEquals(old, edit.oldStart)
            assertEquals(nextNew, edit.newStart)
            old = edit.oldEnd
            nextNew = edit.newEnd
        }
        assertEquals(oldSize, old)
        assertEquals(newSize, nextNew)
    }
}
