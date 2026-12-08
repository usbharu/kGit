package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class Crc32Test {
    @Test
    fun knownVector() {
        val actual = runUnderTest { Crc32.crc32("123456789".encodeToByteArray()) }
        assertEquals(0xCBF43926.toInt(), actual)
    }

    @Test
    fun emptyInputIsZero() {
        val actual = runUnderTest { Crc32.crc32(ByteArray(0)) }
        assertEquals(0, actual)
    }

    @Test
    fun incrementalEqualsOneShot() {
        val data = ByteArray(10_000) { index -> (index * 131 + 7).toByte() }
        val expected = Crc32.crc32(data)
        val actual = runUnderTest {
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
            crc
        }
        assertEquals(expected, actual)
    }

    @Test
    fun offsetAndLengthLimitTheComputedRange() {
        val payload = "123456789".encodeToByteArray()
        val buffer = byteArrayOf(0, 0) + payload + byteArrayOf(0, 0)
        val (oneShot, incremental) = runUnderTest {
            Crc32.crc32(buffer, 2, payload.size) to Crc32.update(0, buffer, 2, payload.size)
        }
        assertEquals(0xCBF43926.toInt(), oneShot)
        assertEquals(Crc32.crc32(payload), incremental)
    }

    @Test
    fun rejectsInvalidRanges() {
        val data = byteArrayOf(1, 2, 3)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Crc32.update(0, data, -1, 1) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Crc32.update(0, data, 0, -1) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Crc32.update(0, data, 0, 4) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Crc32.update(0, data, 4, 1) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Crc32.update(0, data, 2, 2) }
        }
    }
}
