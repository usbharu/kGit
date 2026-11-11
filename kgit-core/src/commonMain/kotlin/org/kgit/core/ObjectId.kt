package org.kgit.core

import org.kgit.core.util.Hex

/**
 * An immutable Git object identifier: the 20-byte SHA-1 digest of a Git object.
 *
 * The raw byte representation is the source of truth. Hexadecimal strings are only
 * produced/consumed at API boundaries.
 *
 * Instances are safe to share between threads; the constructor copies the supplied
 * array defensively.
 */
class ObjectId(raw: ByteArray) {
    private val bytes: ByteArray

    init {
        require(raw.size == RAW_BYTES) {
            "object id must be $RAW_BYTES bytes, was ${raw.size}"
        }
        bytes = raw.copyOf()
    }

    /** Returns a defensive copy of the 20 raw digest bytes. */
    fun toByteArray(): ByteArray = bytes.copyOf()

    /** Returns one raw digest byte as an unsigned value, without copying. */
    internal fun byteAt(index: Int): Int {
        require(index in 0 until RAW_BYTES) { "object id byte index out of range: $index" }
        return bytes[index].toInt() and 0xFF
    }

    /** Returns the 40-character lowercase hexadecimal representation. */
    fun name(): String = Hex.encode(bytes)

    /**
     * Returns the first [minLength] characters of [name].
     *
     * This does not check that the abbreviation is unambiguous. Git itself accepts
     * abbreviations of at least four characters; callers that need uniqueness must
     * resolve the prefix against an object database.
     */
    fun abbreviate(minLength: Int = DEFAULT_ABBREVIATION): String {
        require(minLength in 1..HEX_CHARS) {
            "abbreviation length must be in 1..$HEX_CHARS, was $minLength"
        }
        return name().substring(0, minLength)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is ObjectId && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = name()

    companion object {
        /** Number of raw bytes in a SHA-1 object id. */
        const val RAW_BYTES: Int = 20

        /** Number of hexadecimal characters in an object id. */
        const val HEX_CHARS: Int = RAW_BYTES * 2

        /** Default length used by [abbreviate]. */
        const val DEFAULT_ABBREVIATION: Int = 7

        /** The all-zero object id, used by Git to mean "no object". */
        val ZERO: ObjectId = ObjectId(ByteArray(RAW_BYTES))

        /** Creates an id from exactly 20 raw bytes. The array is copied. */
        fun fromRaw(raw: ByteArray): ObjectId = ObjectId(raw)

        /**
         * Parses exactly 40 hexadecimal characters (lowercase or uppercase).
         *
         * @throws IllegalArgumentException if the string is not a valid object id.
         */
        fun fromString(hex: String): ObjectId {
            require(hex.length == HEX_CHARS) {
                "object id must be $HEX_CHARS hex characters, was ${hex.length}"
            }
            val result = ByteArray(RAW_BYTES)
            var index = 0
            while (index < RAW_BYTES) {
                val high = hexDigit(hex[index * 2])
                val low = hexDigit(hex[index * 2 + 1])
                require(high >= 0 && low >= 0) { "invalid hexadecimal object id: $hex" }
                result[index] = ((high shl 4) or low).toByte()
                index++
            }
            return ObjectId(result)
        }

        /** Parses a 40-character hex id, returning `null` for any malformed input. */
        fun fromHexOrNull(hex: String?): ObjectId? {
            if (hex == null || hex.length != HEX_CHARS) return null
            val result = ByteArray(RAW_BYTES)
            var index = 0
            while (index < RAW_BYTES) {
                val high = hexDigit(hex[index * 2])
                val low = hexDigit(hex[index * 2 + 1])
                if (high < 0 || low < 0) return null
                result[index] = ((high shl 4) or low).toByte()
                index++
            }
            return ObjectId(result)
        }

        /** Returns true when [value] is exactly a 40-character hexadecimal id. */
        fun isId(value: String?): Boolean {
            if (value == null || value.length != HEX_CHARS) return false
            for (character in value) {
                if (hexDigit(character) < 0) return false
            }
            return true
        }

        private fun hexDigit(character: Char): Int = when (character) {
            in '0'..'9' -> character - '0'
            in 'a'..'f' -> character - 'a' + 10
            in 'A'..'F' -> character - 'A' + 10
            else -> -1
        }
    }
}
