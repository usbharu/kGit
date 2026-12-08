package org.kgit.core.diff

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class MyersDiffTest {
    private val diff = MyersDiff()

    @Test
    fun computesAMinimalScriptForTheClassicSequence() {
        val old = RawLine.lines("A", "B", "C", "A", "B", "B", "A")
        val new = RawLine.lines("C", "B", "A", "B", "A", "C")

        val edits = runUnderTest { diff.diff(old, new) }
        assertEquals(5, edits.changeCount)
        assertEquals(new, apply(old, new, edits))
        assertContiguous(edits, old.size, new.size)
    }

    @Test
    fun changeCompactionSlidesRepeatedInsertionToGitsPosition() {
        val old = RawLine.lines("a", "b")
        val new = RawLine.lines("b", "a", "b", "b")

        val edits = runUnderTest { diff.diff(old, new) }
        assertEquals(
            listOf(
                Edit(EditType.INSERT, 0, 0, 0, 1),
                Edit(EditType.EQUAL, 0, 2, 1, 3),
                Edit(EditType.INSERT, 2, 2, 3, 4)
            ),
            edits.edits
        )
        assertEquals(new, apply(old, new, edits))
    }

    @Test
    fun indentHeuristicChoosesGitsPreferredBlankLineSplit() {
        val old = RawLine.lines("1", "2", "a", "", "b", "3", "4")
        val new = RawLine.lines("1", "2", "a", "", "b", "a", "", "b", "3", "4")

        assertEquals(
            listOf(
                Edit(EditType.EQUAL, 0, 4, 0, 4),
                Edit(EditType.INSERT, 4, 4, 4, 7),
                Edit(EditType.EQUAL, 4, 7, 7, 10)
            ),
            runUnderTest { diff.diff(old, new) }.edits
        )
        val plainDiff = MyersDiff(indentHeuristic = false)
        assertEquals(
            listOf(
                Edit(EditType.EQUAL, 0, 5, 0, 5),
                Edit(EditType.INSERT, 5, 5, 5, 8),
                Edit(EditType.EQUAL, 5, 7, 8, 10)
            ),
            runUnderTest { plainDiff.diff(old, new) }.edits
        )
    }

    @Test
    fun handlesEmptyPrefixInsertDeleteAndReplace() {
        val empty = emptyList<RawLine>()
        val lines = RawLine.lines("a", "b")

        val insertion = runUnderTest { diff.diff(empty, lines) }
        assertEquals(EditType.INSERT, insertion.edits.single().type)
        assertEquals(lines, apply(empty, lines, insertion))

        val deletion = runUnderTest { diff.diff(lines, empty) }
        assertEquals(EditType.DELETE, deletion.edits.single().type)
        assertEquals(empty, apply(lines, empty, deletion))

        val replacement = runUnderTest { diff.diff(RawLine.lines("a"), RawLine.lines("b")) }
        assertEquals(
            listOf(EditType.DELETE, EditType.INSERT),
            replacement.edits.map { it.type }
        )
        assertEquals(RawLine.lines("b"), apply(RawLine.lines("a"), RawLine.lines("b"), replacement))
    }

    @Test
    fun identicalInputsProduceOneEqualEditAndNoChanges() {
        val lines = RawLine.lines("a", "b", "c")
        val edits = runUnderTest { diff.diff(lines, lines) }
        assertEquals(1, edits.edits.size)
        assertEquals(EditType.EQUAL, edits.edits.single().type)
        assertEquals(0, edits.changeCount)
        assertTrue(edits.isEmpty())
    }

    @Test
    fun allDifferentInputsStillRoundTrip() {
        val old = RawLine.lines("a", "b", "c")
        val new = RawLine.lines("x", "y")
        val edits = runUnderTest { diff.diff(old, new) }
        assertEquals(old.size + new.size, edits.changeCount)
        assertEquals(new, apply(old, new, edits))
        assertContiguous(edits, old.size, new.size)
    }

    @Test
    fun finalNewlinePresenceIsPartOfLineEquality() {
        val withNewline = listOf(RawLine("same".encodeToByteArray(), hasNewline = true))
        val withoutNewline = listOf(RawLine("same".encodeToByteArray(), hasNewline = false))
        val edits = runUnderTest { diff.diff(withNewline, withoutNewline) }
        assertEquals(2, edits.changeCount)
        assertEquals(withoutNewline, apply(withNewline, withoutNewline, edits))
    }

    @Test
    fun crlfBytesArePreservedAndNotNormalized() {
        val old = RawLine.split("one\r\ntwo\r\n".encodeToByteArray())
        val new = RawLine.split("one\r\nTWO\r\n".encodeToByteArray())
        val edits = runUnderTest { diff.diff(old, new) }
        val output = apply(old, new, edits)
        assertEquals(new, output)
        assertEquals(listOf("one\r", "TWO\r"), output.map { it.content.decodeToString() })
    }

    @Test
    fun repeatedCallsAreStable() {
        val old = RawLine.lines("a", "b", "c", "d", "e")
        val new = RawLine.lines("a", "x", "c", "y", "e", "f")
        val first = runUnderTest { diff.diff(old, new) }.edits
        val second = runUnderTest { diff.diff(old, new) }.edits
        assertEquals(first, second)
    }

    @Test
    fun largeIdenticalFilesDoNotBuildAPathologicalTrace() {
        val lines = (0 until 10_000).map { RawLine("line $it".encodeToByteArray(), true) }
        val edits = runUnderTest { diff.diff(lines, lines) }
        assertEquals(0, edits.changeCount)
        assertEquals(10_000, edits.oldLength)
    }

    @Test
    fun largeEntirelyDifferentFilesStillRoundTrip() {
        val old = (0 until 10_000).map { RawLine("old $it".encodeToByteArray(), true) }
        val new = (0 until 10_000).map { RawLine("new $it".encodeToByteArray(), true) }
        val edits = runUnderTest { diff.diff(old, new) }
        assertEquals(20_000, edits.changeCount)
        assertEquals(new, apply(old, new, edits))
        assertContiguous(edits, old.size, new.size)
    }

    @Test
    fun rawLineSplitTreatsTrailingNewlineAsTerminatorNotAnExtraLine() {
        assertEquals(0, runUnderTest { RawLine.split(ByteArray(0)) }.size)
        assertEquals(1, runUnderTest { RawLine.split("\n".encodeToByteArray()) }.size)
        assertEquals(2, runUnderTest { RawLine.split("a\nb".encodeToByteArray()) }.size)
        assertEquals(false, runUnderTest { RawLine.split("a\nb".encodeToByteArray()) }.last().hasNewline)
        assertEquals(true, runUnderTest { RawLine.split("a\nb\n".encodeToByteArray()) }.last().hasNewline)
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
