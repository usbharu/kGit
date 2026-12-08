package org.kgit.core.util

/** Lowercase hexadecimal encoding and strict decoding. */
object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    /** Encodes [data] as lowercase hexadecimal. */
    fun encode(data: ByteArray): String = encode(data, 0, data.size)

    /** Encodes `data[offset until offset + length]` as lowercase hexadecimal. */
    fun encode(data: ByteArray, offset: Int, length: Int): String {
        require(offset >= 0 && offset <= data.size && length >= 0 && length <= data.size - offset) {
            "invalid range: offset=$offset, length=$length, size=${data.size}"
        }
        val chars = CharArray(length * 2)
        var out = 0
        var index = offset
        val end = offset + length
        while (index < end) {
            val value = data[index].toInt() and 0xFF
            chars[out++] = DIGITS[value ushr 4]
            chars[out++] = DIGITS[value and 0x0F]
            index++
        }
        return chars.concatToString()
    }

    /**
     * Strictly decodes a hexadecimal string. Both lowercase and uppercase digits are
     * accepted; whitespace and `0x` prefixes are not.
     *
     * @throws IllegalArgumentException if [hex] does not contain an even number of
     * hexadecimal characters.
     */
    fun decode(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "hex string must have an even length, was ${hex.length}" }
        val result = ByteArray(hex.length / 2)
        var index = 0
        while (index < result.size) {
            val high = digit(hex[index * 2])
            val low = digit(hex[index * 2 + 1])
            require(high >= 0 && low >= 0) { "invalid hex string: $hex" }
            result[index] = ((high shl 4) or low).toByte()
            index++
        }
        return result
    }

    /** Decodes [hex], returning `null` when it is not a valid hexadecimal string. */
    fun decodeOrNull(hex: String?): ByteArray? {
        if (hex == null || hex.length % 2 != 0) return null
        val result = ByteArray(hex.length / 2)
        var index = 0
        while (index < result.size) {
            val high = digit(hex[index * 2])
            val low = digit(hex[index * 2 + 1])
            if (high < 0 || low < 0) return null
            result[index] = ((high shl 4) or low).toByte()
            index++
        }
        return result
    }

    private fun digit(character: Char): Int = when (character) {
        in '0'..'9' -> character.code - '0'.code
        in 'a'..'f' -> character.code - 'a'.code + 10
        in 'A'..'F' -> character.code - 'A'.code + 10
        else -> -1
    }
}
