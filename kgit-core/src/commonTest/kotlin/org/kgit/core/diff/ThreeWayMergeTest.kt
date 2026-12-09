package org.kgit.core.diff

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class ThreeWayMergeTest {
    private val merge = ThreeWayMerge()

    private fun text(value: String): ByteArray = value.encodeToByteArray()

    private fun assertMerged(expected: String, base: String, ours: String, theirs: String) {
        val result = runUnderTest {
            merge.merge(text(base), text(ours), text(theirs), theirsLabel = "side")
        }
        assertFalse(result.conflicts, result.merged.decodeToString())
        assertEquals(0, result.conflictCount)
        assertContentEquals(text(expected), result.merged, result.merged.decodeToString())
    }

    @Test
    fun supportsBothSingletonAndCallStyleEntryPoints() {
        val base = text("a\nb\nc\n")
        val ours = text("a\nX\nc\n")
        val theirs = text("a\nY\nc\n")
        val direct = runUnderTest {
            ThreeWayMerge.merge(base, ours, theirs, theirsLabel = "side")
        }
        val callMerge = ThreeWayMerge()
        val callStyle = runUnderTest {
            callMerge.merge(base, ours, theirs, theirsLabel = "side")
        }
        assertEquals(direct, callStyle)
        assertTrue(direct.conflicts)
    }

    @Test
    fun mergesIndependentEditsFromBothSides() {
        assertMerged(
            "A\nb\nc\nd\nE\n",
            "a\nb\nc\nd\ne\n",
            "A\nb\nc\nd\ne\n",
            "a\nb\nc\nd\nE\n"
        )
    }

    @Test
    fun acceptsTheSameEditOnBothSides() {
        assertMerged("a\nX\nc\n", "a\nb\nc\n", "a\nX\nc\n", "a\nX\nc\n")
    }

    @Test
    fun acceptsIdenticalInsertionsAtTheSamePosition() {
        assertMerged("a\nX\nb\n", "a\nb\n", "a\nX\nb\n", "a\nX\nb\n")
    }

    @Test
    fun mergesInsertionsAtDifferentPositions() {
        assertMerged(
            "a\nX\nb\nY\nc\n",
            "a\nb\nc\n",
            "a\nX\nb\nc\n",
            "a\nb\nY\nc\n"
        )
    }

    @Test
    fun conflictingEditsUseGitMergeStyleMarkers() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\n"),
                text("a\nB1\nc\n"),
                text("a\nB2\nc\n"),
                oursLabel = "HEAD",
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertEquals(1, result.conflictCount)
        assertContentEquals(
            text("a\n<<<<<<< HEAD\nB1\n=======\nB2\n>>>>>>> side\nc\n"),
            result.merged
        )
    }

    @Test
    fun differentInsertionsAtTheSamePositionConflict() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\n"),
                text("a\nX\nb\n"),
                text("a\nY\nb\n"),
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertContentEquals(
            text("a\n<<<<<<< HEAD\nX\n=======\nY\n>>>>>>> side\nb\n"),
            result.merged
        )
    }

    @Test
    fun deleteVersusModifyConflictsWithAnEmptyOursSide() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\n"),
                text("a\nc\n"),
                text("a\nB\nc\n"),
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertContentEquals(
            text("a\n<<<<<<< HEAD\n=======\nB\n>>>>>>> side\nc\n"),
            result.merged
        )
    }

    @Test
    fun bothSidesDeletingTheSameLineIsClean() {
        assertMerged("a\nc\n", "a\nb\nc\n", "a\nc\n", "a\nc\n")
    }

    @Test
    fun addAddUsesAnEmptyBaseAndStillProducesMarkers() {
        val result = runUnderTest {
            merge.merge(
                ByteArray(0),
                text("ours\n"),
                text("theirs\n"),
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertContentEquals(
            text("<<<<<<< HEAD\nours\n=======\ntheirs\n>>>>>>> side\n"),
            result.merged
        )
    }

    @Test
    fun preservesAMissingFinalNewlineForCleanMerges() {
        assertMerged("A\nb\nC", "a\nb\nc", "A\nb\nc", "a\nb\nC")
    }

    @Test
    fun conflictMarkersAlwaysEndTheirLinesEvenWithoutAFinalNewline() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb"),
                text("a\nX"),
                text("a\nY"),
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertContentEquals(
            text("a\n<<<<<<< HEAD\nX\n=======\nY\n>>>>>>> side\n"),
            result.merged
        )
    }

    @Test
    fun crlfInputsGetCrlfConflictMarkers() {
        val result = runUnderTest {
            merge.merge(
                text("a\r\nb\r\nc\r\n"),
                text("a\r\nX\r\nc\r\n"),
                text("a\r\nY\r\nc\r\n"),
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertContentEquals(
            text("a\r\n<<<<<<< HEAD\r\nX\r\n=======\r\nY\r\n>>>>>>> side\r\nc\r\n"),
            result.merged
        )
    }

    @Test
    fun refinesCoarseConflictsByKeepingSharedPostimageLinesOutsideMarkers() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\n"),
                text("a\nX\nc\n"),
                text("a\nX\nZ\nc\n"),
                theirsLabel = "side"
            )
        }
        assertTrue(result.conflicts)
        assertContentEquals(
            text("a\nX\n<<<<<<< HEAD\n=======\nZ\n>>>>>>> side\nc\n"),
            result.merged
        )
    }

    @Test
    fun diff3ShowsTheBaseSectionWithItsLabel() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\n"),
                text("a\nMAIN\nc\n"),
                text("a\nSIDE\nc\n"),
                oursLabel = "HEAD",
                theirsLabel = "side",
                conflictStyle = ConflictStyle.DIFF3,
                baseLabel = "abc1234"
            )
        }
        assertTrue(result.conflicts)
        assertEquals(1, result.conflictCount)
        assertContentEquals(
            text(
                "a\n<<<<<<< HEAD\nMAIN\n||||||| abc1234\nb\n" +
                    "=======\nSIDE\n>>>>>>> side\nc\n"
            ),
            result.merged
        )
    }

    @Test
    fun diff3KeepsSharedPostimageLinesInsideTheConflict() {
        // 2-way refinement would split this into two conflicts around S2/S3;
        // diff3 deliberately shows the original merged region against the base.
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\nd\ne\n"),
                text("a\nM1\nS2\nS3\nM4\ne\n"),
                text("a\nS1\nS2\nS3\nS4\ne\n"),
                theirsLabel = "side",
                conflictStyle = ConflictStyle.DIFF3,
                baseLabel = "base"
            )
        }
        assertEquals(1, result.conflictCount)
        assertContentEquals(
            text(
                "a\n<<<<<<< HEAD\nM1\nS2\nS3\nM4\n||||||| base\nb\nc\nd\n" +
                    "=======\nS1\nS2\nS3\nS4\n>>>>>>> side\ne\n"
            ),
            result.merged
        )
    }

    @Test
    fun zdiff3MovesCommonPrefixAndSuffixLinesOutsideTheConflict() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\nd\n"),
                text("a\nPREFIX\nMAIN\nSUFFIX\nc\nd\n"),
                text("a\nPREFIX\nSIDE\nSUFFIX\nc\nd\n"),
                oursLabel = "HEAD",
                theirsLabel = "side",
                conflictStyle = ConflictStyle.ZDIFF3,
                baseLabel = "base"
            )
        }
        assertTrue(result.conflicts)
        assertEquals(1, result.conflictCount)
        assertContentEquals(
            text(
                "a\nPREFIX\n<<<<<<< HEAD\nMAIN\n||||||| base\nb\n" +
                    "=======\nSIDE\n>>>>>>> side\nSUFFIX\nc\nd\n"
            ),
            result.merged
        )
    }

    @Test
    fun zdiff3KeepsCommonLinesBetweenDifferencesInsideTheConflict() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\nd\n"),
                text("a\nMAIN1\nCOMMON\nMAIN2\nc\nd\n"),
                text("a\nSIDE1\nCOMMON\nSIDE2\nc\nd\n"),
                theirsLabel = "side",
                conflictStyle = ConflictStyle.ZDIFF3,
                baseLabel = "base"
            )
        }
        assertEquals(1, result.conflictCount)
        assertContentEquals(
            text(
                "a\n<<<<<<< HEAD\nMAIN1\nCOMMON\nMAIN2\n||||||| base\nb\n" +
                    "=======\nSIDE1\nCOMMON\nSIDE2\n>>>>>>> side\nc\nd\n"
            ),
            result.merged
        )
    }

    @Test
    fun mergeStyleIgnoresTheBaseLabelAndKeepsTwoSidedMarkers() {
        val result = runUnderTest {
            merge.merge(
                text("a\nb\nc\n"),
                text("a\nMAIN\nc\n"),
                text("a\nSIDE\nc\n"),
                theirsLabel = "side",
                conflictStyle = ConflictStyle.MERGE,
                baseLabel = "unused"
            )
        }
        assertContentEquals(
            text("a\n<<<<<<< HEAD\nMAIN\n=======\nSIDE\n>>>>>>> side\nc\n"),
            result.merged
        )
    }

    @Test
    fun binaryInputIsNotMergedWithMarkers() {
        val ours = byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte())
        val result = runUnderTest {
            merge.merge(
                byteArrayOf('a'.code.toByte(), 0, 'c'.code.toByte()),
                ours,
                byteArrayOf('a'.code.toByte(), 0, 'd'.code.toByte())
            )
        }
        assertTrue(result.conflicts)
        assertTrue(result.binary)
        assertContentEquals(ours, result.merged)
    }

    @Test
    fun largeInputsMergeWithoutLosingContent() {
        val base = (0 until 20_000).joinToString("") { "line $it\n" }
        val ours = base.replace("line 100\n", "ours 100\n")
        val theirs = base.replace("line 19900\n", "theirs 19900\n")
        val result = runUnderTest { merge.merge(text(base), text(ours), text(theirs)) }
        assertFalse(result.conflicts)
        val expected = base
            .replace("line 100\n", "ours 100\n")
            .replace("line 19900\n", "theirs 19900\n")
        assertContentEquals(text(expected), result.merged)
    }
}
