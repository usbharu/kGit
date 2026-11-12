package org.kgit.core.util

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cross-implementation tests: streams produced by java.util.zip must be readable by
 * the pure Kotlin inflater, and vice versa.
 */
class ZlibJavaInteropTest {
    private val storedFixtureHex =
        "7801013500caff73746f72656420626c6f636b20646174612073746f72656420626c6f636b20646174612073746f72656420626c6f636b2064617461172b13a3"
    private val fixedFixtureHex =
        "7801cb48cdc9c95728cf2fca4951c8c0ce0600ef930d55"
    private val dynamicFixtureHex =
        "780125ccd10903310c04d156b6802395a409c512c78265fb2ca9ff18ee7b78f39ddb1c5c510e9d7d6e0413e29617da1c612d2d6b43948bd1386e58e789617a008c153e1569be0ee668546a8d4425bafcce1e96efdae0720f81743e259f3f125d2d87"

    @Test
    fun inflatesJavaStoredBlockFixture() {
        val compressed = Hex.decode(storedFixtureHex)
        assertEquals(0, blockType(compressed))
        assertEquals(
            "stored block data stored block data stored block data",
            Zlib.inflate(compressed).decodeToString()
        )
    }

    @Test
    fun inflatesJavaFixedHuffmanFixture() {
        val compressed = Hex.decode(fixedFixtureHex)
        assertEquals(1, blockType(compressed))
        assertEquals(
            "hello world hello world hello world",
            Zlib.inflate(compressed).decodeToString()
        )
    }

    @Test
    fun inflatesJavaDynamicHuffmanFixture() {
        val compressed = Hex.decode(dynamicFixtureHex)
        assertEquals(2, blockType(compressed))
        assertEquals(
            "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod " +
                "tempor incididunt ut labore et dolore magna aliqua.",
            Zlib.inflate(compressed).decodeToString()
        )
    }

    @Test
    fun fixtureWithPrefixAndSuffixReportsConsumedBytes() {
        val compressed = Hex.decode(dynamicFixtureHex)
        val prefix = byteArrayOf(1, 2, 3, 4, 5)
        val suffix = byteArrayOf(6, 7, 8)
        val buffer = prefix + compressed + suffix
        val result = Zlib.inflate(buffer, prefix.size, compressed.size + suffix.size)
        assertEquals(
            "Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod " +
                "tempor incididunt ut labore et dolore magna aliqua.",
            result.data.decodeToString()
        )
        assertEquals(compressed.size, result.bytesConsumed)
    }

    @Test
    fun javaDeflaterStreamsInflateAtEveryLevelAndSize() {
        val sizes = listOf(0, 1, 2, 100, 65_535, 65_536, 200_000)
        for (level in 0..9) {
            for (size in sizes) {
                for (input in listOf(randomBytes(size), repetitiveBytes(size), ByteArray(size))) {
                    val compressed = javaDeflate(input, level)
                    assertContentEquals(
                        input,
                        Zlib.inflate(compressed),
                        "java level=$level size=$size"
                    )
                }
            }
        }
    }

    @Test
    fun kotlinDeflaterStreamsInflateWithJava() {
        val sizes = listOf(0, 1, 2, 100, 65_535, 65_536, 200_000)
        for (level in listOf(0, 1, 6, 9)) {
            for (size in sizes) {
                for (input in listOf(randomBytes(size), repetitiveBytes(size), ByteArray(size))) {
                    val compressed = Zlib.deflate(input, level)
                    assertContentEquals(
                        input,
                        javaInflate(compressed),
                        "kotlin level=$level size=$size"
                    )
                }
            }
        }
    }

    @Test
    fun inflatesJavaStreamsProducedWithAllDeflaterStrategies() {
        val inputs = listOf(
            "strategy test ".repeat(500).encodeToByteArray(),
            randomBytes(10_000),
            ByteArray(10_000)
        )
        for (strategy in listOf(
            Deflater.DEFAULT_STRATEGY,
            Deflater.FILTERED,
            Deflater.HUFFMAN_ONLY
        )) {
            for (level in listOf(1, 6, 9)) {
                for (input in inputs) {
                    val compressed = javaDeflate(input, level, strategy)
                    assertContentEquals(
                        input,
                        Zlib.inflate(compressed),
                        "strategy=$strategy level=$level size=${input.size}"
                    )
                }
            }
        }
    }

    @Test
    fun javaCanReadLargeRepetitiveKotlinStream() {
        val input = "kgit-compression-check-".repeat(20_000).encodeToByteArray()
        val compressed = Zlib.deflate(input, 6)
        assertContentEquals(input, javaInflate(compressed))
        assertContentEquals(input, Zlib.inflate(compressed))
    }

    @Test
    fun javaReadsLargeIncompressibleKotlinStream() {
        val input = randomBytes(4_900_000)
        val compressed = Zlib.deflate(input, 6)
        assertEquals(0, blockType(compressed))
        assertTrue(
            compressed.size.toLong() <= Zlib.maxDeflatedSize(input.size.toLong()),
            "unexpected expansion: ${compressed.size} bytes for ${input.size} bytes"
        )
        assertContentEquals(input, javaInflate(compressed))
        assertContentEquals(input, Zlib.inflate(compressed))
    }

    @Test
    fun javaDeflaterCanReadEmptyKotlinStream() {
        val compressed = Zlib.deflate(ByteArray(0), 6)
        assertContentEquals(ByteArray(0), javaInflate(compressed))
    }

    private fun blockType(zlib: ByteArray): Int =
        (zlib[2].toInt() ushr 1) and 0x03

    private fun javaDeflate(
        input: ByteArray,
        level: Int,
        strategy: Int = Deflater.DEFAULT_STRATEGY
    ): ByteArray {
        val deflater = Deflater(level)
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        try {
            deflater.setStrategy(strategy)
            deflater.setInput(input)
            deflater.finish()
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                output.write(buffer, 0, count)
            }
        } finally {
            deflater.end()
        }
        return output.toByteArray()
    }

    private fun javaInflate(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        try {
            inflater.setInput(compressed)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    if (inflater.finished()) break
                    if (inflater.needsDictionary()) error("unexpected preset dictionary")
                    if (inflater.needsInput()) error("truncated stream")
                    error("Inflater made no progress")
                }
                output.write(buffer, 0, count)
            }
        } finally {
            inflater.end()
        }
        return output.toByteArray()
    }

    private fun randomBytes(size: Int): ByteArray {
        val result = ByteArray(size)
        var state = 0x13572468
        for (index in 0 until size) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            result[index] = (state ushr 8).toByte()
        }
        return result
    }

    private fun repetitiveBytes(size: Int): ByteArray =
        ByteArray(size) { index -> ((index % 97) + 32).toByte() }
}
