package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HexTest {
    @Test
    fun encodesLowercase() {
        assertEquals("00ff10a3", Hex.encode(byteArrayOf(0, 0xFF.toByte(), 0x10, 0xA3.toByte())))
        assertEquals("", Hex.encode(ByteArray(0)))
    }

    @Test
    fun decodesBothCases() {
        assertContentEquals(byteArrayOf(0, 0xFF.toByte(), 0x10, 0xA3.toByte()), Hex.decode("00Ff10a3"))
    }

    @Test
    fun decodesSlices() {
        assertEquals("02ff", Hex.encode(byteArrayOf(1, 2, 0xFF.toByte(), 4), 1, 2))
    }

    @Test
    fun rejectsOddLengthAndInvalidDigits() {
        assertFailsWith<IllegalArgumentException> { Hex.decode("abc") }
        assertFailsWith<IllegalArgumentException> { Hex.decode("0g") }
        assertFailsWith<IllegalArgumentException> { Hex.decode(" 0f") }
    }

    @Test
    fun decodeOrNullIsLenientAboutFailureOnly() {
        assertNull(Hex.decodeOrNull("abc"))
        assertNull(Hex.decodeOrNull("zz"))
        assertNull(Hex.decodeOrNull(null))
        assertContentEquals(byteArrayOf(0x12), Hex.decodeOrNull("12"))
    }
}
