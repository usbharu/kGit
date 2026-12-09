package org.kgit.core.util

/**
 * CRC-32 (IEEE 802.3), the checksum used by Git pack files and pack indexes.
 *
 * The running value passed to [update] is the ordinary (already finalized) CRC.
 * This makes incremental use straightforward:
 * `update(update(0, a), b) == crc32(a + b)`.
 */
object Crc32 {
    private val TABLE: IntArray = IntArray(256) { value ->
        var crc = value
        repeat(8) { // mutflow:falsePositive table initialization runs before any mutation session
            crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1 // mutflow:falsePositive same initializer
        }
        crc
    }

    /** Computes the CRC-32 of [data]. */
    fun crc32(data: ByteArray): Int = crc32(data, 0, data.size)

    /** Computes the CRC-32 of `data[offset until offset + length]`. */
    fun crc32(data: ByteArray, offset: Int, length: Int): Int = update(0, data, offset, length)

    /**
     * Continues a CRC-32 computation.
     *
     * @param crc the running CRC, or 0 when starting.
     * @param data buffer containing the bytes.
     * @param offset first byte to process.
     * @param length number of bytes to process.
     */
    fun update(crc: Int, data: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && offset <= data.size && length >= 0 && length <= data.size - offset) {
            "invalid range: offset=$offset, length=$length, size=${data.size}"
        }
        var current = crc.inv()
        val end = offset + length
        var index = offset
        while (index < end) {
            current = TABLE[(current xor data[index].toInt()) and 0xFF] xor (current ushr 8)
            index++
        }
        return current.inv()
    }
}
