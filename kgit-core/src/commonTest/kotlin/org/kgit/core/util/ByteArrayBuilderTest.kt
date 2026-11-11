package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ByteArrayBuilderTest {
    @Test
    fun growsWhilePreservingContents() {
        val builder = ByteArrayBuilder(1)
        for (value in 0 until 1000) builder.writeByte(value)
        assertEquals(1000, builder.size)
        val result = builder.toByteArray()
        assertEquals(1000, result.size)
        for (value in 0 until 1000) assertEquals(value.toByte(), result[value])
    }

    @Test
    fun writesSlicesUtf8AndAscii() {
        val builder = ByteArrayBuilder()
        builder.writeByte('A'.code)
        builder.write("BCD".encodeToByteArray(), 1, 2)
        builder.writeAscii("ef")
        builder.writeUtf8("é")
        assertEquals("ACDefé", builder.toByteArray().decodeToString())
    }

    @Test
    fun writeAsciiRejectsNonAscii() {
        assertFailsWith<IllegalArgumentException> {
            ByteArrayBuilder().writeAscii("café")
        }
    }

    @Test
    fun toByteArrayIsACopy() {
        val builder = ByteArrayBuilder()
        builder.write("abc".encodeToByteArray())
        val first = builder.toByteArray()
        first[0] = 'z'.code.toByte()
        assertContentEquals("abc".encodeToByteArray(), builder.toByteArray())
    }

    @Test
    fun writesBigEndianInt() {
        val builder = ByteArrayBuilder()
        builder.writeInt32Be(0x01020304)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), builder.toByteArray())
    }

    @Test
    fun byteWriterAliasWorks() {
        val writer: ByteWriter = ByteArrayBuilder()
        writer.writeByte(0xAB)
        assertEquals(0xAB.toByte(), writer.toByteArray()[0])
        assertTrue(writer.size == 1)
    }
}
