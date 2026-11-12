package org.kgit.core.util

/**
 * Git's C-style path quoting (`core.quotepath`).
 *
 * Spaces are not special in a quoted path and are left unquoted, matching Git;
 * callers that print `---`/`+++` lines must add a tab separator for unquoted
 * paths containing whitespace. Control bytes (including DEL, 0x7F), quotes and
 * backslashes are always escaped, matching Git. When [quoteHighBytes] is true,
 * non-ASCII bytes are escaped too. Non-ASCII bytes use three-digit octal
 * escapes, exactly like Git.
 */
object GitPathQuote {
    /** Returns true when [bytes] would be quoted with the given option. */
    fun needsQuoting(bytes: ByteArray, quoteHighBytes: Boolean): Boolean {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            if (value < 0x20 || value == 0x7F || value == '"'.code || value == '\\'.code) {
                return true
            }
            if (quoteHighBytes && value >= 0x80) return true
        }
        return false
    }

    /**
     * Quotes [bytes] when needed; otherwise returns an unchanged copy.
     *
     * The result includes the surrounding double quotes for a quoted path.
     */
    fun quote(bytes: ByteArray, quoteHighBytes: Boolean): ByteArray {
        if (!needsQuoting(bytes, quoteHighBytes)) return bytes.copyOf()

        val result = ByteArrayBuilder(bytes.size + 8)
        result.writeByte('"'.code)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            when (value) {
                0x07 -> result.writeAscii("\\a")
                0x08 -> result.writeAscii("\\b")
                0x09 -> result.writeAscii("\\t")
                0x0A -> result.writeAscii("\\n")
                0x0B -> result.writeAscii("\\v")
                0x0C -> result.writeAscii("\\f")
                0x0D -> result.writeAscii("\\r")
                '"'.code -> result.writeAscii("\\\"")
                '\\'.code -> result.writeAscii("\\\\")
                else -> {
                    if (value < 0x20 || value == 0x7F || (quoteHighBytes && value >= 0x80)) {
                        result.writeByte('\\'.code)
                        result.writeByte('0'.code + ((value shr 6) and 0x07))
                        result.writeByte('0'.code + ((value shr 3) and 0x07))
                        result.writeByte('0'.code + (value and 0x07))
                    } else {
                        result.writeByte(value)
                    }
                }
            }
        }
        result.writeByte('"'.code)
        return result.toByteArray()
    }
}
