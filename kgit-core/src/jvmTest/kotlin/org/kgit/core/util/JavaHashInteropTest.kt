package org.kgit.core.util

import java.security.MessageDigest
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertEquals

/** Cross-checks the pure Kotlin hashes against the JDK implementations. */
class JavaHashInteropTest {
    @Test
    fun sha1MatchesMessageDigestForRandomData() {
        for (size in listOf(0, 1, 2, 3, 55, 56, 63, 64, 65, 127, 128, 1000, 100_000)) {
            val data = randomBytes(size)
            assertEquals(
                Hex.encode(MessageDigest.getInstance("SHA-1").digest(data)),
                Hex.encode(Sha1.digest(data)),
                "size=$size"
            )
        }
    }

    @Test
    fun streamingSha1MatchesMessageDigest() {
        val data = randomBytes(50_000)
        val expected = MessageDigest.getInstance("SHA-1").digest(data)
        val digest = Sha1Digest()
        var position = 0
        var chunk = 1
        while (position < data.size) {
            val size = minOf(chunk, data.size - position)
            digest.update(data, position, size)
            position += size
            chunk = chunk * 3 + 1
        }
        assertEquals(Hex.encode(expected), Hex.encode(digest.digest()))
    }

    @Test
    fun crc32MatchesJdkForOffsetsAndIncrementalUpdates() {
        val data = randomBytes(10_000)
        val jdk = CRC32()
        jdk.update(data)
        assertEquals(jdk.value.toInt(), Crc32.crc32(data))

        for (offset in listOf(0, 1, 17, 100)) {
            if (offset > data.size) continue
            val length = data.size - offset
            val partial = CRC32()
            partial.update(data, offset, length)
            assertEquals(partial.value.toInt(), Crc32.crc32(data, offset, length))
        }

        var crc = 0
        val incremental = CRC32()
        var position = 0
        val chunkSizes = intArrayOf(1, 7, 13, 4096)
        var index = 0
        while (position < data.size) {
            val size = minOf(chunkSizes[index % chunkSizes.size], data.size - position)
            crc = Crc32.update(crc, data, position, size)
            incremental.update(data, position, size)
            position += size
            index++
        }
        assertEquals(incremental.value.toInt(), crc)
    }

    private fun randomBytes(size: Int): ByteArray {
        val result = ByteArray(size)
        var state = 0x1BADB002
        for (index in 0 until size) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            result[index] = (state ushr 16).toByte()
        }
        return result
    }
}
