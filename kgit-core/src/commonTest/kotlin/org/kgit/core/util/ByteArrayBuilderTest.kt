package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class ByteArrayBuilderTest {
    @Test
    fun growsWhilePreservingContents() {
        val builder = ByteArrayBuilder(1)
        val (size, result) = runUnderTest {
            for (value in 0 until 1000) builder.writeByte(value)
            builder.size to builder.toByteArray()
        }
        assertEquals(1000, size)
        assertEquals(1000, result.size)
        for (value in 0 until 1000) assertEquals(value.toByte(), result[value])
    }

    @Test
    fun writesSlicesUtf8AndAscii() {
        val builder = ByteArrayBuilder()
        val actual = runUnderTest {
            builder.writeByte('A'.code)
            builder.write("BCD".encodeToByteArray(), 1, 2)
            builder.writeAscii("ef")
            builder.writeUtf8("é")
            builder.toByteArray()
        }
        assertEquals("ACDefé", actual.decodeToString())
    }

    @Test
    fun writeAsciiRejectsNonAscii() {
        val builder = ByteArrayBuilder()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { builder.writeAscii("café") }
        }
    }

    @Test
    fun toByteArrayIsACopy() {
        val builder = ByteArrayBuilder()
        builder.write("abc".encodeToByteArray())
        val first = runUnderTest { builder.toByteArray() }
        first[0] = 'z'.code.toByte()
        val second = runUnderTest { builder.toByteArray() }
        assertContentEquals("abc".encodeToByteArray(), second)
    }

    @Test
    fun writesBigEndianInt() {
        val builder = ByteArrayBuilder()
        val actual = runUnderTest {
            builder.writeInt32Be(0x01020304)
            builder.toByteArray()
        }
        assertContentEquals(byteArrayOf(1, 2, 3, 4), actual)
    }

    @Test
    fun byteWriterAliasWorks() {
        val writer: ByteWriter = ByteArrayBuilder()
        val actual = runUnderTest {
            writer.writeByte(0xAB)
            writer.toByteArray()[0]
        }
        assertEquals(0xAB.toByte(), actual)
        val size = runUnderTest { writer.size }
        assertTrue(size == 1)
    }

    @Test
    fun acceptsZeroLengthAndExactFitSlices() {
        val bytes = byteArrayOf(1, 2, 3)
        val builder = ByteArrayBuilder()
        val actual = runUnderTest {
            builder.write(bytes, 3, 0)
            builder.write(bytes, 0, 3)
            builder.write(bytes, 1, 0)
            builder.toByteArray()
        }
        assertContentEquals(bytes, actual)
    }

    @Test
    fun rejectsInvalidSliceRanges() {
        val bytes = byteArrayOf(1, 2, 3)
        val builder = ByteArrayBuilder()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { builder.write(bytes, -1, 1) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { builder.write(bytes, 4, 0) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { builder.write(bytes, 2, 2) }
        }

        val nonEmpty = ByteArrayBuilder()
        nonEmpty.writeByte(1)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { nonEmpty.write(bytes, 0, -1) }
        }
    }

    @Test
    fun growsFromAnEmptyBufferForLongAscii() {
        val builder = ByteArrayBuilder(0)
        val text = "a".repeat(100)
        val actual = runUnderTest {
            builder.writeAscii(text)
            builder.toByteArray()
        }
        assertContentEquals(text.encodeToByteArray(), actual)
    }
}
