package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.errors.ObjectTooLargeException
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class ZlibTest {
    private val sizes = listOf(0, 1, 2, 3, 100, 65_535, 65_536, 200_000)
    private val levels = listOf(0, 1, 6, 9)

    private val DYNAMIC_BLOCK_STREAM_HEX =
        "78daedcab10d80200004c05558ed85104d046d2cd8decade012eb9f2b2d57c4a5b33e3a8657f7a1f99e5ce3aafb412499224" +
            "4992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
            "2449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449" +
            "9224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224" +
            "4992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
            "2449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449" +
            "9224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224" +
            "4992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
            "2449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449" +
            "9224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224" +
            "4992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
            "2449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449" +
            "9224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224" +
            "4992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
            "2449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449" +
            "9224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224499224" +
            "4992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992244992" +
            "2449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449922449" +
            "92244992244992fea41748764042"

    @Test
    fun roundTripRandomDataAtAllSizesAndLevels() {
        for (size in sizes) {
            val input = randomBytes(size)
            for (level in levels) {
                val actual = runUnderTest { Zlib.inflate(Zlib.deflate(input, level)) }
                assertContentEquals(input, actual, "size=$size level=$level")
            }
        }
    }

    @Test
    fun roundTripRepetitiveDataAtAllSizesAndLevels() {
        for (size in sizes) {
            val input = repetitiveBytes(size)
            for (level in levels) {
                val actual = runUnderTest { Zlib.inflate(Zlib.deflate(input, level)) }
                assertContentEquals(input, actual, "size=$size level=$level")
            }
        }
    }

    @Test
    fun roundTripAllZeroDataAtAllSizesAndLevels() {
        for (size in sizes) {
            val input = ByteArray(size)
            for (level in levels) {
                val actual = runUnderTest { Zlib.inflate(Zlib.deflate(input, level)) }
                assertContentEquals(input, actual, "size=$size level=$level")
            }
        }
    }

    @Test
    fun compressesRepetitiveInputSubstantially() {
        val input = "abcabcabcabc".repeat(10_000).encodeToByteArray()
        val compressed = runUnderTest { Zlib.deflate(input, 6) }
        assertTrue(compressed.size < input.size / 10, "expected real compression, got ${compressed.size} bytes")
        val actual = runUnderTest { Zlib.inflate(compressed) }
        assertContentEquals(input, actual)
    }

    @Test
    fun randomDataDoesNotExpandPathologically() {
        val input = randomBytes(200_000)
        val compressed = runUnderTest { Zlib.deflate(input, 6) }
        assertTrue(compressed.size < input.size * 12 / 10 + 100, "unexpected expansion: ${compressed.size}")
    }

    @Test
    fun incompressibleLargeInputFallsBackToStoredBlocks() {
        val input = randomBytes(4_900_000)
        val compressed = runUnderTest { Zlib.deflate(input, 6) }
        // The first deflate block must be stored (BTYPE = 00), not fixed Huffman.
        assertEquals(0, (compressed[2].toInt() ushr 1) and 0x03)
        val maxDeflatedSize = runUnderTest { Zlib.maxDeflatedSize(input.size.toLong()) }
        assertTrue(
            compressed.size.toLong() <= maxDeflatedSize,
            "stored fallback expanded ${input.size} bytes to ${compressed.size}"
        )
        val actual = runUnderTest { Zlib.inflate(compressed) }
        assertContentEquals(input, actual)
    }

    @Test
    fun storedFallbackHandlesCompressionBoundaries() {
        val empty = runUnderTest { Zlib.deflate(ByteArray(0), 6) }
        val emptyRoundTrip = runUnderTest { Zlib.inflate(empty) }
        assertContentEquals(ByteArray(0), emptyRoundTrip)

        val zeros = ByteArray(4_900_000)
        val compressed = runUnderTest { Zlib.deflate(zeros, 6) }
        val actual = runUnderTest { Zlib.inflate(compressed) }
        assertContentEquals(zeros, actual)
        assertTrue(compressed.size < 100_000, "all-zero input should still compress, got ${compressed.size}")
    }

    @Test
    fun levelZeroUsesStoredBlocksWithAValidHeader() {
        val input = repetitiveBytes(200_000)
        val compressed = runUnderTest { Zlib.deflate(input, 0) }
        assertEquals(0x78, compressed[0].toInt() and 0xFF)
        assertEquals(0x01, compressed[1].toInt() and 0xFF)
        // The first block is stored (BTYPE = 00).
        assertEquals(0, (compressed[2].toInt() ushr 1) and 0x03)
        val actual = runUnderTest { Zlib.inflate(compressed) }
        assertContentEquals(input, actual)
    }

    @Test
    fun inflateWithOffsetReportsOnlyTheStreamBytesConsumed() {
        val input = "offset test payload ".repeat(100).encodeToByteArray()
        val stream = Zlib.deflate(input, 6)
        val prefix = byteArrayOf(9, 8, 7, 6)
        val suffix = byteArrayOf(5, 4, 3, 2, 1, 0)
        val buffer = prefix + stream + suffix

        val result = runUnderTest { Zlib.inflate(buffer, prefix.size, stream.size + suffix.size) }
        assertContentEquals(input, result.data)
        assertEquals(stream.size, result.bytesConsumed)

        val exact = runUnderTest { Zlib.inflate(buffer, prefix.size, stream.size) }
        assertContentEquals(input, exact.data)
        assertEquals(stream.size, exact.bytesConsumed)
    }

    @Test
    fun maxOutputSizeIsEnforcedForStoredAndFixedBlocks() {
        val input = repetitiveBytes(100_000)
        for (level in listOf(0, 6)) {
            val stream = Zlib.deflate(input, level)
            assertFailsWith<ObjectTooLargeException>("level=$level") {
                runUnderTest { Zlib.inflate(stream, 1_000) }
            }
            assertFailsWith<ObjectTooLargeException>("level=$level") {
                runUnderTest { Zlib.inflate(stream, input.size - 1) }
            }
            val exact = runUnderTest { Zlib.inflate(stream, input.size) }
            assertContentEquals(input, exact)
            val result = runUnderTest { Zlib.inflate(stream, 0, stream.size, input.size) }
            assertContentEquals(input, result.data)
            assertEquals(stream.size, result.bytesConsumed)
        }
    }

    @Test
    fun maxOutputSizeIsEnforcedForDynamicHuffmanBlocks() {
        // Generated with Python's zlib at level 9 from 296_000 bytes of a
        // repeating pattern. The first deflate block uses BTYPE=2 (dynamic).
        val stream = Hex.decode(DYNAMIC_BLOCK_STREAM_HEX)
        assertEquals(2, (stream[2].toInt() ushr 1) and 0x03)
        val full = runUnderTest { Zlib.inflate(stream) }
        assertEquals(296_000, full.size)
        assertFailsWith<ObjectTooLargeException> { runUnderTest { Zlib.inflate(stream, 1_000) } }
        assertFailsWith<ObjectTooLargeException> { runUnderTest { Zlib.inflate(stream, 295_999) } }
        val bounded = runUnderTest { Zlib.inflate(stream, 296_000) }
        assertEquals(296_000, bounded.size)
    }

    @Test
    fun emptyStreamRoundTrips() {
        val compressed = runUnderTest { Zlib.deflate(ByteArray(0)) }
        val actual = runUnderTest { Zlib.inflate(compressed) }
        assertContentEquals(ByteArray(0), actual)
        val result = runUnderTest { Zlib.inflate(compressed, 0, compressed.size) }
        assertEquals(compressed.size, result.bytesConsumed)
    }

    @Test
    fun rejectsInvalidHeaders() {
        val stream = Zlib.deflate("header check".encodeToByteArray())

        val badFcheck = stream.copyOf()
        badFcheck[1] = (badFcheck[1].toInt() xor 1).toByte()
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.inflate(badFcheck) } }

        val badMethod = stream.copyOf()
        badMethod[0] = 0x79
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.inflate(badMethod) } }

        val badWindow = stream.copyOf()
        badWindow[0] = 0x88.toByte() // CINFO = 8 is invalid
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.inflate(badWindow) } }

        val presetDictionary = zlibHeaderWithPresetDictionary()
        val presetDictionaryStream = presetDictionary + stream.copyOfRange(2, stream.size)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Zlib.inflate(presetDictionaryStream) }
        }
    }

    @Test
    fun rejectsAdler32Mismatch() {
        val stream = Zlib.deflate("checksum".encodeToByteArray())
        val corrupted = stream.copyOf()
        corrupted[corrupted.lastIndex] = (corrupted[corrupted.lastIndex].toInt() xor 0x40).toByte()
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.inflate(corrupted) } }
    }

    @Test
    fun rejectsTruncatedStreamsWithoutHanging() {
        val stream = Zlib.deflate("truncation ".repeat(300).encodeToByteArray(), 6)
        val cuts = listOf(0, 1, 2, 3, stream.size / 3, stream.size / 2, stream.size - 2, stream.size - 1)
        for (cut in cuts) {
            val truncated = stream.copyOf(cut)
            assertFails("cut=$cut") { runUnderTest { Zlib.inflate(truncated) } }
        }
    }

    @Test
    fun rejectsGarbageAndInvalidBlockType() {
        assertFails { runUnderTest { Zlib.inflate(byteArrayOf(0x78, 0x9C.toByte(), 0x07, 0x00)) } }
        assertFails { runUnderTest { Zlib.inflate(ByteArray(32) { 0x55 }) } }
    }

    @Test
    fun deflateRejectsInvalidLevel() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.deflate(ByteArray(1), -1) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.deflate(ByteArray(1), 10) } }
    }

    @Test
    fun inflateRejectsInvalidRanges() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.inflate(ByteArray(2), -1, 2) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { Zlib.inflate(ByteArray(2), 0, 3) } }
    }

    private fun zlibHeaderWithPresetDictionary(): ByteArray {
        for (fcheck in 0..31) {
            val flg = 0x20 or fcheck
            if (((0x78 shl 8) or flg) % 31 == 0) {
                return byteArrayOf(0x78, flg.toByte(), 0, 0, 0, 0)
            }
        }
        error("could not construct FDICT header")
    }

    private fun randomBytes(size: Int): ByteArray {
        val result = ByteArray(size)
        var state = 0x12345678
        for (index in 0 until size) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            result[index] = (state ushr 16).toByte()
        }
        return result
    }

    private fun repetitiveBytes(size: Int): ByteArray =
        ByteArray(size) { index -> ('A'.code + (index % 23)).toByte() }
}
