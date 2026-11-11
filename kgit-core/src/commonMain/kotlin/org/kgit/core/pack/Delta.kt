package org.kgit.core.pack

/**
 * Git delta ("thin pack" style) instruction streams.
 *
 * A delta starts with two variable-length integers: the expected base size and
 * the result size. The rest is a sequence of copy and insert instructions:
 *
 * - opcode bit 7 set: copy from the base. Bits 0-3 select the little-endian
 *   offset bytes that follow, bits 4-6 select the little-endian size bytes. A
 *   zero size means 0x10000 bytes.
 * - opcode bit 7 clear and opcode nonzero: insert that many literal bytes.
 * - opcode 0 is invalid.
 *
 * The implementation rejects truncated instructions, copies outside the base,
 * output shorter or longer than the declared result size, and output beyond the
 * caller's limit.
 */
object Delta {
    private const val COPY = 0x80
    private const val MAX_COPY_SIZE = 0x10000

    /**
     * Applies [delta] to [base] and returns exactly the declared result.
     *
     * @param maxResultSize maximum number of bytes the result may contain. A
     * delta that declares a larger result is rejected before allocating output.
     * @throws IllegalArgumentException for malformed or inconsistent delta data.
     */
    fun apply(
        base: ByteArray,
        delta: ByteArray,
        maxResultSize: Int = Int.MAX_VALUE
    ): ByteArray {
        require(maxResultSize >= 0) { "maxResultSize must not be negative: $maxResultSize" }

        val baseSizeField = readVarint(delta, 0, "base size")
        if (baseSizeField.value != base.size.toLong()) {
            throw IllegalArgumentException(
                "delta base size is ${baseSizeField.value}, but the base has ${base.size} bytes"
            )
        }
        val resultSizeField = readVarint(delta, baseSizeField.next, "result size")
        val resultSize = resultSizeField.value
        if (resultSize > maxResultSize.toLong() || resultSize > Int.MAX_VALUE.toLong()) {
            throw IllegalArgumentException(
                "delta result size $resultSize exceeds the limit of $maxResultSize bytes"
            )
        }

        val result = ByteArray(resultSize.toInt())
        var input = resultSizeField.next
        var output = 0
        while (input < delta.size) {
            val opcode = delta[input].toInt() and 0xFF
            input++
            if (opcode and COPY != 0) {
                var copyOffset = 0L
                var copySize = 0L
                var byte = 0
                while (byte < 4) {
                    if (opcode and (1 shl byte) != 0) {
                        if (input >= delta.size) {
                            throw IllegalArgumentException("truncated delta copy offset")
                        }
                        copyOffset = copyOffset or
                            ((delta[input].toLong() and 0xFF) shl (8 * byte))
                        input++
                    }
                    byte++
                }
                byte = 0
                while (byte < 3) {
                    if (opcode and (1 shl (4 + byte)) != 0) {
                        if (input >= delta.size) {
                            throw IllegalArgumentException("truncated delta copy size")
                        }
                        copySize = copySize or
                            ((delta[input].toLong() and 0xFF) shl (8 * byte))
                        input++
                    }
                    byte++
                }
                if (copySize == 0L) copySize = MAX_COPY_SIZE.toLong()
                if (copyOffset > base.size.toLong() ||
                    copySize > base.size.toLong() - copyOffset
                ) {
                    throw IllegalArgumentException(
                        "delta copy offset=$copyOffset size=$copySize is outside a " +
                            "${base.size}-byte base"
                    )
                }
                if (copySize > resultSize - output.toLong()) {
                    throw IllegalArgumentException(
                        "delta copy of $copySize bytes would exceed the declared result " +
                            "size $resultSize"
                    )
                }
                var copied = 0
                while (copied < copySize) {
                    result[output + copied] = base[(copyOffset + copied).toInt()]
                    copied++
                }
                output += copySize.toInt()
            } else if (opcode != 0) {
                val length = opcode
                if (length > delta.size - input) {
                    throw IllegalArgumentException(
                        "truncated delta insert: declared $length bytes, " +
                            "${delta.size - input} available"
                    )
                }
                if (length.toLong() > resultSize - output.toLong()) {
                    throw IllegalArgumentException(
                        "delta insert of $length bytes would exceed the declared result " +
                            "size $resultSize"
                    )
                }
                delta.copyInto(result, output, input, input + length)
                input += length
                output += length
            } else {
                throw IllegalArgumentException("invalid delta opcode 0 at byte ${input - 1}")
            }
        }

        if (output.toLong() != resultSize) {
            throw IllegalArgumentException(
                "delta produced $output bytes, but declared a result size of $resultSize"
            )
        }
        return result
    }

    private class Varint(val value: Long, val next: Int)

    private fun readVarint(data: ByteArray, offset: Int, label: String): Varint {
        var value = 0L
        var shift = 0
        var index = offset
        while (true) {
            if (index >= data.size) {
                throw IllegalArgumentException("truncated delta $label varint")
            }
            val byte = data[index].toInt() and 0xFF
            val chunk = (byte and 0x7F).toLong()
            if (shift >= 63) {
                if (chunk != 0L) throw IllegalArgumentException("delta $label varint overflows 64 bits")
            } else {
                if (chunk > (Long.MAX_VALUE ushr shift)) {
                    throw IllegalArgumentException("delta $label varint overflows 64 bits")
                }
                value = value or (chunk shl shift)
            }
            index++
            if (byte and 0x80 == 0) break
            shift += 7
            if (index - offset > 10) {
                throw IllegalArgumentException("delta $label varint is too long")
            }
        }
        return Varint(value, index)
    }
}
