package org.kgit.core.pack

import org.kgit.core.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class DeltaTest {
    @Test
    fun appliesAllLiteralInstructions() {
        val base = "base\n".encodeToByteArray()
        val result = "completely new content\n".encodeToByteArray()
        val delta = delta(base.size, result.size) {
            writeLiteral(result)
        }
        assertContentEquals(result, runUnderTest { Delta.apply(base, delta) })
    }

    @Test
    fun appliesCopyInstructionsWithMultiByteOffsetsAndSizes() {
        val base = ByteArray(0x1234 + 300) { (it * 31 + 7).toByte() }
        val delta = delta(base.size, 5) {
            // Copy 5 bytes from offset 0x1234. Offset bytes 0 and 1 are present;
            // the size byte 0 is present with value 5.
            writeByte(0x80 or 0x03 or 0x10)
            writeByte(0x34)
            writeByte(0x12)
            writeByte(5)
        }
        assertContentEquals(
            base.copyOfRange(0x1234, 0x1234 + 5),
            runUnderTest { Delta.apply(base, delta) }
        )

        val sized = delta(base.size, 258) {
            // Copy 258 bytes from offset 0: size bytes 0 and 1 are present.
            writeByte(0x80 or 0x10 or 0x20)
            writeByte(0x02)
            writeByte(0x01)
        }
        assertContentEquals(base.copyOfRange(0, 258), runUnderTest { Delta.apply(base, sized) })
    }

    @Test
    fun zeroCopySizeMeans0x10000Bytes() {
        val base = ByteArray(70_000) { (it * 13 + 5).toByte() }
        val delta = delta(base.size, 0x10000) {
            // No offset bytes and no size bytes: offset 0, size 0x10000.
            writeByte(0x80)
        }
        val result = runUnderTest { Delta.apply(base, delta) }
        assertEquals(0x10000, result.size)
        assertContentEquals(base.copyOfRange(0, 0x10000), result)
    }

    @Test
    fun mixesCopiesAndLiterals() {
        val base = "0123456789".encodeToByteArray()
        val delta = delta(base.size, 9) {
            writeByte(0x80 or 0x03 or 0x10) // offset bytes 0,1; size byte 0
            writeByte(2)
            writeByte(0)
            writeByte(3)
            writeLiteral("XYZ".encodeToByteArray())
            writeByte(0x80 or 0x01 or 0x10)
            writeByte(7)
            writeByte(3)
        }
        assertContentEquals("234XYZ789".encodeToByteArray(), runUnderTest { Delta.apply(base, delta) })
    }

    @Test
    fun rejectsBaseAndResultSizeMismatches() {
        val base = "abcdef".encodeToByteArray()
        val wrongBaseSize = delta(base.size + 1, 1) { writeLiteral(byteArrayOf(1)) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, wrongBaseSize) }
        }
        // Declares results larger than the instructions produce.
        val shortResult = delta(base.size, 4) { writeLiteral(byteArrayOf(1, 2)) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, shortResult) }
        }
        // Produces more than declared.
        val longResult = delta(base.size, 1) { writeLiteral(byteArrayOf(1, 2)) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, longResult) }
        }
    }

    @Test
    fun rejectsOutputBeyondTheCallerLimit() {
        val base = "abc".encodeToByteArray()
        val delta = delta(base.size, 10) { writeLiteral(ByteArray(10) { 1 }) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, delta, maxResultSize = 9) }
        }
        val oversized = delta(base.size, Int.MAX_VALUE.toLong() + 1) { }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, oversized) }
        }
    }

    @Test
    fun rejectsCopiesOutsideTheBase() {
        val base = "abcdef".encodeToByteArray()
        val pastEnd = delta(base.size, 4) {
            writeByte(0x80 or 0x03 or 0x10)
            writeByte(4)
            writeByte(0)
            writeByte(4)
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, pastEnd) }
        }
        val overrunning = delta(base.size, 4) {
            writeByte(0x80 or 0x03 or 0x10)
            writeByte(4)
            writeByte(0)
            writeByte(3)
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, overrunning) }
        }
        val fullCopy = delta(base.size, 1) { writeByte(0x80) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, fullCopy, maxResultSize = 0) }
        }
    }

    @Test
    fun rejectsTruncatedInstructionsAndInvalidOpcodes() {
        val base = "abcdef".encodeToByteArray()
        val truncatedOffset = delta(base.size, 4) { writeByte(0x80 or 0x01) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, truncatedOffset) }
        }
        val truncatedSize = delta(base.size, 4) { writeByte(0x80 or 0x10) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, truncatedSize) }
        }
        val truncatedLiteral = delta(base.size, 5) { writeByte(5); writeByte(1) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, truncatedLiteral) }
        }
        val zeroOpcode = delta(base.size, 1) { writeByte(0) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, zeroOpcode) }
        }
    }

    @Test
    fun rejectsTrailingBytesAfterTheDeclaredResult() {
        val base = "abcdef".encodeToByteArray()
        val extraLiteral = delta(base.size, 1) {
            writeLiteral(byteArrayOf(1))
            writeLiteral(byteArrayOf(2))
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, extraLiteral) }
        }
        val extraOpcode = delta(base.size, 1) { writeLiteral(byteArrayOf(1)); writeByte(0) }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, extraOpcode) }
        }
    }

    @Test
    fun rejectsTruncatedAndOverlongVarints() {
        val base = "abc".encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, byteArrayOf()) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, byteArrayOf(0x80.toByte())) }
        }
        // Ten continuation bytes cannot encode a 64-bit value.
        val overlong = ByteArray(11) { 0x80.toByte() } + byteArrayOf(0)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Delta.apply(base, overlong) }
        }
    }

    private fun delta(
        baseSize: Int,
        resultSize: Int,
        block: ByteArrayBuilder.() -> Unit
    ): ByteArray = delta(baseSize.toLong(), resultSize.toLong(), block)

    private fun delta(
        baseSize: Int,
        resultSize: Long,
        block: ByteArrayBuilder.() -> Unit
    ): ByteArray = delta(baseSize.toLong(), resultSize, block)

    private fun delta(
        baseSize: Long,
        resultSize: Long,
        block: ByteArrayBuilder.() -> Unit
    ): ByteArray {
        val output = ByteArrayBuilder()
        writeVarint(output, baseSize)
        writeVarint(output, resultSize)
        output.block()
        return output.toByteArray()
    }

    private fun ByteArrayBuilder.writeLiteral(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val length = minOf(127, bytes.size - offset)
            writeByte(length)
            write(bytes, offset, length)
            offset += length
        }
    }

    private fun writeVarint(output: ByteArrayBuilder, input: Long) {
        var value = input
        while (true) {
            var byte = (value and 0x7F).toInt()
            value = value ushr 7
            if (value != 0L) byte = byte or 0x80
            output.writeByte(byte)
            if (value == 0L) return
        }
    }
}
