package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertEquals
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class Sha1Test {
    private val knownVectors = listOf(
        "" to "da39a3ee5e6b4b0d3255bfef95601890afd80709",
        "abc" to "a9993e364706816aba3e25717850c26c9cd0d89d",
        "The quick brown fox jumps over the lazy dog" to
            "2fd4e1c67a2d28fced849ee1bb76e7391b93eb12",
        "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq" to
            "84983e441c3bd26ebaae4aa1f95129e5e54670f1",
        "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmn" +
            "hijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu" to
            "a49b2446a02c645bf419f995b67091253a04a259",
        "a".repeat(55) to "c1c8bbdc22796e28c0e15163d20899b65621d65a",
        "a".repeat(56) to "c2db330f6083854c99d4b5bfb6e8f29f201be699",
        "a".repeat(63) to "03f09f5b158a7a8cdad920bddc29b81c18a551f5",
        "a".repeat(64) to "0098ba824b5c16427bd7a1122a5a442a25ec644d"
    )

    @Test
    fun knownVectorsMatchFipsExamples() {
        for ((input, expected) in knownVectors) {
            val actual = runUnderTest { Sha1.digest(input.encodeToByteArray()) }
            assertEquals(expected, Hex.encode(actual), "input length ${input.length}")
        }
    }

    @Test
    fun oneMillionAs() {
        val million = ByteArray(1_000_000) { 'a'.code.toByte() }
        val actual = runUnderTest { Sha1.digest(million) }
        assertEquals("34aa973cd4c4daa4f61eeb2bdbad27316534016f", Hex.encode(actual))
    }

    @Test
    fun streamingMatchesOneShotAtEverySplitPoint() {
        val data = ByteArray(300) { index -> (index * 37 + 11).toByte() }
        val expected = Sha1.digest(data)
        for (split in 0..data.size) {
            val actual = runUnderTest {
                val digest = Sha1Digest()
                digest.update(data, 0, split)
                digest.update(data, split, data.size - split)
                digest.digest()
            }
            assertEquals(Hex.encode(expected), Hex.encode(actual), "split at $split")
        }
    }

    @Test
    fun streamingByteAtATime() {
        val data = "streaming byte at a time ".repeat(20).encodeToByteArray()
        val expected = Sha1.digest(data)
        val actual = runUnderTest {
            val digest = Sha1Digest()
            for (byte in data) digest.update(byteArrayOf(byte))
            digest.digest()
        }
        assertEquals(Hex.encode(expected), Hex.encode(actual))
    }

    @Test
    fun digestDoesNotDestroyState() {
        val (first, second, afterUpdate) = runUnderTest {
            val digest = Sha1Digest()
            digest.update("abc".encodeToByteArray())
            val first = digest.digest()
            val second = digest.digest()
            digest.update("def".encodeToByteArray())
            Triple(first, second, digest.digest())
        }
        assertEquals(Hex.encode(first), Hex.encode(second))
        assertEquals(
            "1f8ac10f23c5b5bc1167bda84b833e5c057a77d2",
            Hex.encode(afterUpdate)
        )
    }

    @Test
    fun offsetDigestIgnoresSurroundingBytes() {
        val payload = "abc".encodeToByteArray()
        val buffer = byteArrayOf(1, 2, 3) + payload + byteArrayOf(4, 5)
        val actual = runUnderTest { Sha1.digest(buffer, 3, payload.size) }
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            Hex.encode(actual)
        )
    }

    @Test
    fun varargDigestConcatenatesParts() {
        val first = "hello ".encodeToByteArray()
        val second = "world".encodeToByteArray()
        val expected = Hex.encode(Sha1.digest("hello world".encodeToByteArray()))
        val actual = runUnderTest { Sha1.digest(first, second) }
        assertEquals(expected, Hex.encode(actual))
    }
}
