package org.kgit.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObjectIdTest {
    private val helloBlob = "ce013625030ba8dba906f756967f9e9ca394464a"

    @Test
    fun zeroId() {
        assertEquals("0000000000000000000000000000000000000000", ObjectId.ZERO.name())
        assertContentEquals(ByteArray(20), ObjectId.ZERO.toByteArray())
    }

    @Test
    fun parsesAndFormatsHex() {
        val id = ObjectId.fromString(helloBlob)
        assertEquals(helloBlob, id.name())
        assertEquals(helloBlob, id.toString())
        assertContentEquals(helloBlob.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), id.toByteArray())
    }

    @Test
    fun uppercaseInputIsCanonicalized() {
        assertEquals(helloBlob, ObjectId.fromString(helloBlob.uppercase()).name())
    }

    @Test
    fun constructorCopiesInputDefensively() {
        val raw = ByteArray(20) { it.toByte() }
        val id = ObjectId(raw)
        raw[0] = 99
        assertEquals(0, id.toByteArray()[0])

        val output = id.toByteArray()
        output[1] = 99
        assertEquals(1, id.toByteArray()[1])
    }

    @Test
    fun fromRawAndFromStringAgree() {
        val raw = ByteArray(20) { (255 - it).toByte() }
        assertEquals(ObjectId.fromString(ObjectId(raw).name()), ObjectId.fromRaw(raw))
    }

    @Test
    fun strictStringParsingRejectsWrongLengthOrCharacters() {
        assertFailsWith<IllegalArgumentException> { ObjectId.fromString("") }
        assertFailsWith<IllegalArgumentException> { ObjectId.fromString(helloBlob.dropLast(1)) }
        assertFailsWith<IllegalArgumentException> { ObjectId.fromString(helloBlob + "0") }
        assertFailsWith<IllegalArgumentException> { ObjectId.fromString("g" + helloBlob.drop(1)) }
        assertFailsWith<IllegalArgumentException> { ObjectId.fromString(" " + helloBlob.drop(1)) }
        assertFailsWith<IllegalArgumentException> { ObjectId.fromString(helloBlob + "\n") }
    }

    @Test
    fun fromHexOrNullAndIsId() {
        assertEquals(helloBlob, ObjectId.fromHexOrNull(helloBlob)?.name())
        assertNull(ObjectId.fromHexOrNull(null))
        assertNull(ObjectId.fromHexOrNull(helloBlob.dropLast(1)))
        assertNull(ObjectId.fromHexOrNull("z" + helloBlob.drop(1)))

        assertTrue(ObjectId.isId(helloBlob))
        assertTrue(ObjectId.isId(helloBlob.uppercase()))
        assertTrue(!ObjectId.isId(null))
        assertTrue(!ObjectId.isId(""))
        assertTrue(!ObjectId.isId(helloBlob.drop(1)))
    }

    @Test
    fun abbreviates() {
        val id = ObjectId.fromString(helloBlob)
        assertEquals("ce01362", id.abbreviate())
        assertEquals("ce01", id.abbreviate(4))
        assertEquals(helloBlob, id.abbreviate(40))
        assertFailsWith<IllegalArgumentException> { id.abbreviate(0) }
        assertFailsWith<IllegalArgumentException> { id.abbreviate(41) }
    }

    @Test
    fun equalityAndHashCodeUseBytes() {
        val first = ObjectId.fromString(helloBlob)
        val second = ObjectId.fromString(helloBlob)
        val third = ObjectId.fromString(helloBlob.dropLast(1) + "b")
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertNotEquals(first, third)
        assertNotEquals<Any?>(first, helloBlob)
    }

    @Test
    fun constructorRejectsWrongSize() {
        assertFailsWith<IllegalArgumentException> { ObjectId(ByteArray(19)) }
        assertFailsWith<IllegalArgumentException> { ObjectId(ByteArray(21)) }
    }
}
