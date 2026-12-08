package org.kgit.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class ObjectIdTest {
    private val helloBlob = "ce013625030ba8dba906f756967f9e9ca394464a"

    @Test
    fun zeroId() {
        assertEquals("0000000000000000000000000000000000000000", runUnderTest { ObjectId.ZERO.name() })
        assertContentEquals(ByteArray(20), runUnderTest { ObjectId.ZERO.toByteArray() })
    }

    @Test
    fun parsesAndFormatsHex() {
        val id = runUnderTest { ObjectId.fromString(helloBlob) }
        assertEquals(helloBlob, runUnderTest { id.name() })
        assertEquals(helloBlob, runUnderTest { id.toString() })
        assertContentEquals(
            helloBlob.chunked(2).map { it.toInt(16).toByte() }.toByteArray(),
            runUnderTest { id.toByteArray() }
        )
    }

    @Test
    fun uppercaseInputIsCanonicalized() {
        val id = runUnderTest { ObjectId.fromString(helloBlob.uppercase()) }
        assertEquals(helloBlob, runUnderTest { id.name() })
    }

    @Test
    fun constructorCopiesInputDefensively() {
        val raw = ByteArray(20) { it.toByte() }
        val id = runUnderTest { ObjectId(raw) }
        raw[0] = 99
        assertEquals(0, runUnderTest { id.toByteArray()[0] })

        val output = runUnderTest { id.toByteArray() }
        output[1] = 99
        assertEquals(1, runUnderTest { id.toByteArray()[1] })
    }

    @Test
    fun fromRawAndFromStringAgree() {
        val raw = ByteArray(20) { (255 - it).toByte() }
        val id = runUnderTest { ObjectId(raw) }
        val name = runUnderTest { id.name() }
        val parsed = runUnderTest { ObjectId.fromString(name) }
        val fromRaw = runUnderTest { ObjectId.fromRaw(raw) }
        assertEquals(parsed, fromRaw)
    }

    @Test
    fun strictStringParsingRejectsWrongLengthOrCharacters() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectId.fromString("") } }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectId.fromString(helloBlob.dropLast(1)) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectId.fromString(helloBlob + "0") }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectId.fromString("g" + helloBlob.drop(1)) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectId.fromString(" " + helloBlob.drop(1)) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectId.fromString(helloBlob + "\n") }
        }
    }

    @Test
    fun fromHexOrNullAndIsId() {
        assertEquals(helloBlob, runUnderTest { ObjectId.fromHexOrNull(helloBlob)?.name() })
        assertNull(runUnderTest { ObjectId.fromHexOrNull(null) })
        assertNull(runUnderTest { ObjectId.fromHexOrNull(helloBlob.dropLast(1)) })
        assertNull(runUnderTest { ObjectId.fromHexOrNull("z" + helloBlob.drop(1)) })

        assertTrue(runUnderTest { ObjectId.isId(helloBlob) })
        assertTrue(runUnderTest { ObjectId.isId(helloBlob.uppercase()) })
        assertTrue(!runUnderTest { ObjectId.isId(null) })
        assertTrue(!runUnderTest { ObjectId.isId("") })
        assertTrue(!runUnderTest { ObjectId.isId(helloBlob.drop(1)) })
    }

    @Test
    fun abbreviates() {
        val id = runUnderTest { ObjectId.fromString(helloBlob) }
        assertEquals("ce01362", runUnderTest { id.abbreviate() })
        assertEquals("ce01", runUnderTest { id.abbreviate(4) })
        assertEquals(helloBlob, runUnderTest { id.abbreviate(40) })
        assertFailsWith<IllegalArgumentException> { runUnderTest { id.abbreviate(0) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { id.abbreviate(41) } }
    }

    @Test
    fun equalityAndHashCodeUseBytes() {
        val first = runUnderTest { ObjectId.fromString(helloBlob) }
        val second = runUnderTest { ObjectId.fromString(helloBlob) }
        val third = runUnderTest { ObjectId.fromString(helloBlob.dropLast(1) + "b") }
        assertTrue(runUnderTest { first == second })
        assertEquals(runUnderTest { first.hashCode() }, runUnderTest { second.hashCode() })
        assertTrue(runUnderTest { first != third })
        assertTrue(runUnderTest { first != (helloBlob as Any?) })
    }

    @Test
    fun constructorRejectsWrongSize() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectId(ByteArray(19)) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectId(ByteArray(21)) } }
    }
}
