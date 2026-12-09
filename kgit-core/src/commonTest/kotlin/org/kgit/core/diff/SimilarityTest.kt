package org.kgit.core.diff

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class SimilarityTest {
    @Test
    fun identicalFilesScoreOneHundred() {
        val data = "alpha\nbeta\ngamma\n".encodeToByteArray()
        assertEquals(100, runUnderTest { Similarity.score(data, data) })
    }

    @Test
    fun mostlyCommonRenameScoresHigh() {
        val common = "line\n".repeat(90).encodeToByteArray()
        val source = common + "old\n".repeat(10).encodeToByteArray()
        val destination = common + "new\n".repeat(10).encodeToByteArray()

        val score = runUnderTest { Similarity.score(source, destination) }

        assertTrue(score >= 50, "expected a mostly-common rename to score >= 50, was $score")
        assertTrue(score < 100, "expected a changed file to score below 100, was $score")
    }

    @Test
    fun unrelatedFilesScoreLow() {
        val source = "aaaa\n".repeat(100).encodeToByteArray()
        val destination = "zzzz\n".repeat(100).encodeToByteArray()

        val score = runUnderTest { Similarity.score(source, destination) }

        assertTrue(score < 50, "expected unrelated files to score below 50, was $score")
    }

    @Test
    fun sizeGapBelowMinimumReturnsZeroEarly() {
        val source = "a\n".repeat(10).encodeToByteArray()
        val destination = "a\n".repeat(1000).encodeToByteArray()

        assertEquals(0, runUnderTest { Similarity.score(source, destination) })
    }

    @Test
    fun emptyFilesAndBinaryDetection() {
        assertEquals(0, runUnderTest { Similarity.score(ByteArray(0), ByteArray(0)) })
        assertTrue(runUnderTest { Similarity.isBinary(byteArrayOf(0, 1)) })
        assertFalse(runUnderTest { Similarity.isBinary(byteArrayOf(1, 2, 3)) })
    }
}
