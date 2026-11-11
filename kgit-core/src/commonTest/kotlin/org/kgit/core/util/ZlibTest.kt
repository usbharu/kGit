package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ZlibTest {
    private val sizes = listOf(0, 1, 2, 3, 100, 65_535, 65_536, 200_000)
    private val levels = listOf(0, 1, 6, 9)

    @Test
    fun roundTripRandomDataAtAllSizesAndLevels() {
        for (size in sizes) {
            val input = randomBytes(size)
            for (level in levels) {
                val compressed = Zlib.deflate(input, level)
                assertContentEquals(input, Zlib.inflate(compressed), "size=$size level=$level")
            }
        }
    }

    @Test
    fun roundTripRepetitiveDataAtAllSizesAndLevels() {
        for (size in sizes) {
            val input = repetitiveBytes(size)
            for (level in levels) {
                val compressed = Zlib.deflate(input, level)
                assertContentEquals(input, Zlib.inflate(compressed), "size=$size level=$level")
            }
        }
    }

    @Test
    fun roundTripAllZeroDataAtAllSizesAndLevels() {
        for (size in sizes) {
            val input = ByteArray(size)
            for (level in levels) {
                val compressed = Zlib.deflate(input, level)
                assertContentEquals(input, Zlib.inflate(compressed), "size=$size level=$level")
            }
        }
    }

    @Test
    fun compressesRepetitiveInputSubstantially() {
        val input = "abcabcabcabc".repeat(10_000).encodeToByteArray()
        val compressed = Zlib.deflate(input, 6)
        assertTrue(compressed.size < input.size / 10, "expected real compression, got ${compressed.size} bytes")
        assertContentEquals(input, Zlib.inflate(compressed))
    }

    @Test
    fun randomDataDoesNotExpandPathologically() {
        val input = randomBytes(200_000)
        val compressed = Zlib.deflate(input, 6)
        assertTrue(compressed.size < input.size * 12 / 10 + 100, "unexpected expansion: ${compressed.size}")
    }

    @Test
    fun levelZeroUsesStoredBlocksWithAValidHeader() {
        val input = repetitiveBytes(200_000)
        val compressed = Zlib.deflate(input, 0)
        assertEquals(0x78, compressed[0].toInt() and 0xFF)
        assertEquals(0x01, compressed[1].toInt() and 0xFF)
        // The first block is stored (BTYPE = 00).
        assertEquals(0, (compressed[2].toInt() ushr 1) and 0x03)
        assertContentEquals(input, Zlib.inflate(compressed))
    }

    @Test
    fun inflateWithOffsetReportsOnlyTheStreamBytesConsumed() {
        val input = "offset test payload ".repeat(100).encodeToByteArray()
        val stream = Zlib.deflate(input, 6)
        val prefix = byteArrayOf(9, 8, 7, 6)
        val suffix = byteArrayOf(5, 4, 3, 2, 1, 0)
        val buffer = prefix + stream + suffix

        val result = Zlib.inflate(buffer, prefix.size, stream.size + suffix.size)
        assertContentEquals(input, result.data)
        assertEquals(stream.size, result.bytesConsumed)

        val exact = Zlib.inflate(buffer, prefix.size, stream.size)
        assertContentEquals(input, exact.data)
        assertEquals(stream.size, exact.bytesConsumed)
    }

    @Test
    fun emptyStreamRoundTrips() {
        val compressed = Zlib.deflate(ByteArray(0))
        assertContentEquals(ByteArray(0), Zlib.inflate(compressed))
        assertEquals(compressed.size, Zlib.inflate(compressed, 0, compressed.size).bytesConsumed)
    }

    @Test
    fun rejectsInvalidHeaders() {
        val stream = Zlib.deflate("header check".encodeToByteArray())

        val badFcheck = stream.copyOf()
        badFcheck[1] = (badFcheck[1].toInt() xor 1).toByte()
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(badFcheck) }

        val badMethod = stream.copyOf()
        badMethod[0] = 0x79
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(badMethod) }

        val badWindow = stream.copyOf()
        badWindow[0] = 0x88.toByte() // CINFO = 8 is invalid
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(badWindow) }

        val presetDictionary = zlibHeaderWithPresetDictionary()
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(presetDictionary + stream.copyOfRange(2, stream.size)) }
    }

    @Test
    fun rejectsAdler32Mismatch() {
        val stream = Zlib.deflate("checksum".encodeToByteArray())
        val corrupted = stream.copyOf()
        corrupted[corrupted.lastIndex] = (corrupted[corrupted.lastIndex].toInt() xor 0x40).toByte()
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(corrupted) }
    }

    @Test
    fun rejectsTruncatedStreamsWithoutHanging() {
        val stream = Zlib.deflate("truncation ".repeat(300).encodeToByteArray(), 6)
        val cuts = listOf(0, 1, 2, 3, stream.size / 3, stream.size / 2, stream.size - 2, stream.size - 1)
        for (cut in cuts) {
            assertFails("cut=$cut") { Zlib.inflate(stream.copyOf(cut)) }
        }
    }

    @Test
    fun rejectsGarbageAndInvalidBlockType() {
        assertFails { Zlib.inflate(byteArrayOf(0x78, 0x9C.toByte(), 0x07, 0x00)) }
        assertFails { Zlib.inflate(ByteArray(32) { 0x55 }) }
    }

    @Test
    fun deflateRejectsInvalidLevel() {
        assertFailsWith<IllegalArgumentException> { Zlib.deflate(ByteArray(1), -1) }
        assertFailsWith<IllegalArgumentException> { Zlib.deflate(ByteArray(1), 10) }
    }

    @Test
    fun inflateRejectsInvalidRanges() {
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(ByteArray(2), -1, 2) }
        assertFailsWith<IllegalArgumentException> { Zlib.inflate(ByteArray(2), 0, 3) }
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
