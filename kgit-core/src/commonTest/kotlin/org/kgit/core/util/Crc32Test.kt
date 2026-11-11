package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertEquals

class Crc32Test {
    @Test
    fun knownVector() {
        assertEquals(0xCBF43926.toInt(), Crc32.crc32("123456789".encodeToByteArray()))
    }

    @Test
    fun emptyInputIsZero() {
        assertEquals(0, Crc32.crc32(ByteArray(0)))
    }

    @Test
    fun incrementalEqualsOneShot() {
        val data = ByteArray(10_000) { index -> (index * 131 + 7).toByte() }
        val expected = Crc32.crc32(data)
        var crc = 0
        var position = 0
        val chunkSizes = listOf(1, 2, 3, 5, 7, 11, 13, 17, 1024)
        var index = 0
        while (position < data.size) {
            val size = minOf(chunkSizes[index % chunkSizes.size], data.size - position)
            crc = Crc32.update(crc, data, position, size)
            position += size
            index++
        }
        assertEquals(expected, crc)
    }

    @Test
    fun offsetAndLengthLimitTheComputedRange() {
        val payload = "123456789".encodeToByteArray()
        val buffer = byteArrayOf(0, 0) + payload + byteArrayOf(0, 0)
        assertEquals(0xCBF43926.toInt(), Crc32.crc32(buffer, 2, payload.size))
        assertEquals(
            Crc32.crc32(payload),
            Crc32.update(0, buffer, 2, payload.size)
        )
    }
}
