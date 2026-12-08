package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class HexTest {
    @Test
    fun encodesLowercase() {
        assertEquals(
            "00ff10a3",
            runUnderTest { Hex.encode(byteArrayOf(0, 0xFF.toByte(), 0x10, 0xA3.toByte())) }
        )
        assertEquals("", runUnderTest { Hex.encode(ByteArray(0)) })
    }

    @Test
    fun decodesBothCases() {
        assertContentEquals(
            byteArrayOf(0, 0xFF.toByte(), 0x10, 0xA3.toByte()),
            runUnderTest { Hex.decode("00Ff10a3") }
        )
    }

    @Test
    fun decodesSlices() {
        assertEquals(
            "02ff",
            runUnderTest { Hex.encode(byteArrayOf(1, 2, 0xFF.toByte(), 4), 1, 2) }
        )
    }

    @Test
    fun rejectsOddLengthAndInvalidDigits() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { Hex.decode("abc") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { Hex.decode("0g") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { Hex.decode(" 0f") } }
    }

    @Test
    fun decodeOrNullIsLenientAboutFailureOnly() {
        assertNull(runUnderTest { Hex.decodeOrNull("abc") })
        assertNull(runUnderTest { Hex.decodeOrNull("zz") })
        assertNull(runUnderTest { Hex.decodeOrNull(null) })
        assertContentEquals(byteArrayOf(0x12), runUnderTest { Hex.decodeOrNull("12") })
    }
}
