package org.kgit.core.objects

import org.kgit.core.util.ByteArrayBuilder

/**
 * Parsed header lines and message body of a commit or tag object.
 *
 * Values and the message are decoded leniently for display; the original message
 * bytes are retained so callers can expose or re-encode the payload exactly.
 * Continuation lines (lines starting with a space) are folded back into the
 * preceding header value, retaining the newline and the leading space so that
 * re-serialization is byte-for-byte compatible with Git (for example `gpgsig`).
 */
internal class HeaderBlock(
    val headers: List<Pair<String, String>>,
    val messageBytes: ByteArray
) {
    /** Lenient display decoding of [messageBytes]. */
    val message: String get() = messageBytes.decodeToString()
}

internal object ObjectHeaders {
    fun parse(payload: ByteArray): HeaderBlock {
        val separator = indexOfBlankLine(payload)
        val headersOnly = separator < 0
        val headerEnd: Int
        val messageBytes: ByteArray
        if (headersOnly) {
            // Git accepts a header-only commit or tag with an empty message when
            // the payload ends with a newline but has no blank separator line.
            if (payload.isEmpty() || payload[payload.lastIndex] != '\n'.code.toByte()) {
                throw IllegalArgumentException(
                    "object payload has no blank line between headers and message"
                )
            }
            headerEnd = payload.lastIndex
            messageBytes = ByteArray(0)
        } else {
            if (separator == 0) throw IllegalArgumentException("object payload has no headers")
            headerEnd = separator
            messageBytes = payload.copyOfRange(separator + 2, payload.size)
        }

        val headers = ArrayList<Pair<String, String>>()
        var position = 0
        while (position <= headerEnd) {
            var lineEnd = indexOf(payload, '\n'.code.toByte(), position)
            if (lineEnd < 0 || lineEnd > headerEnd) lineEnd = headerEnd
            val lineText = payload.decodeToString(position, lineEnd)
            position = lineEnd + 1

            if (lineText.startsWith(' ')) {
                if (headers.isEmpty()) {
                    throw IllegalArgumentException("header continuation without a preceding header")
                }
                val last = headers.lastIndex
                val (name, value) = headers[last]
                headers[last] = name to (value + "\n" + lineText)
                continue
            }
            // Git commit/tag headers use `name SP value` (not `name: value`).
            val space = lineText.indexOf(' ')
            if (space <= 0) throw IllegalArgumentException("malformed object header: $lineText")
            val name = lineText.substring(0, space)
            validateName(name)
            val value = lineText.substring(space + 1)
            validateValue(name, value)
            headers.add(name to value)
        }
        return HeaderBlock(headers, messageBytes)
    }

    fun writeHeader(builder: ByteArrayBuilder, name: String, value: String) {
        validateName(name)
        validateValue(name, value)
        builder.writeAscii(name)
        builder.writeByte(' '.code)
        builder.writeUtf8(value)
        builder.writeByte('\n'.code)
    }

    fun validateName(name: String) {
        require(name.isNotEmpty()) { "header name must not be empty" }
        for (character in name) {
            require(character.code in 0x21..0x7E && character != ':') {
                "invalid character in header name '$name'"
            }
        }
    }

    fun validateValue(name: String, value: String) {
        var index = 0
        while (index < value.length) {
            val character = value[index]
            require(character != '\r' && character != '\u0000') {
                "invalid character in header '$name'"
            }
            if (character == '\n') {
                require(index + 1 < value.length && value[index + 1] == ' ') {
                    "continued header line must start with a space (header '$name')"
                }
            }
            index++
        }
    }

    fun writeHeaderLinkage(builder: ByteArrayBuilder, message: String) {
        writeHeaderLinkage(builder, message.encodeToByteArray())
    }

    fun writeHeaderLinkage(builder: ByteArrayBuilder, message: ByteArray) {
        builder.writeByte('\n'.code)
        builder.write(message)
    }

    private fun indexOfBlankLine(data: ByteArray): Int {
        var index = 0
        while (index + 1 < data.size) {
            if (data[index] == '\n'.code.toByte() && data[index + 1] == '\n'.code.toByte()) {
                return index
            }
            index++
        }
        return -1
    }

    private fun indexOf(data: ByteArray, value: Byte, start: Int): Int {
        var index = start
        while (index < data.size) {
            if (data[index] == value) return index
            index++
        }
        return -1
    }
}
