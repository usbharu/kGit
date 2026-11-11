package org.kgit.core.objects

import org.kgit.core.util.ByteArrayBuilder

/**
 * Parsed header lines and message body of a commit or tag object.
 *
 * Continuation lines (lines starting with a space) are folded back into the
 * preceding header value, retaining the newline and the leading space so that
 * re-serialization is byte-for-byte compatible with Git (for example `gpgsig`).
 */
internal class HeaderBlock(
    val headers: List<Pair<String, String>>,
    val message: String
)

internal object ObjectHeaders {
    fun parse(payload: ByteArray): HeaderBlock {
        val text = try {
            payload.decodeToString(throwOnInvalidSequence = true)
        } catch (exception: Exception) {
            throw IllegalArgumentException("object headers/message are not valid UTF-8", exception)
        }
        val separator = text.indexOf("\n\n")
        if (separator < 0) {
            throw IllegalArgumentException("object payload has no blank line between headers and message")
        }
        val headerText = text.substring(0, separator)
        val message = text.substring(separator + 2)
        if (headerText.isEmpty()) throw IllegalArgumentException("object payload has no headers")

        val headers = ArrayList<Pair<String, String>>()
        for (line in headerText.split('\n')) {
            if (line.startsWith(' ')) {
                if (headers.isEmpty()) {
                    throw IllegalArgumentException("header continuation without a preceding header")
                }
                val last = headers.lastIndex
                val (name, value) = headers[last]
                headers[last] = name to (value + "\n" + line)
                continue
            }
            // Git commit/tag headers use `name SP value` (not `name: value`).
            val space = line.indexOf(' ')
            if (space <= 0) throw IllegalArgumentException("malformed object header: $line")
            val name = line.substring(0, space)
            validateName(name)
            val value = line.substring(space + 1)
            validateValue(name, value)
            headers.add(name to value)
        }
        return HeaderBlock(headers, message)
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
        builder.writeByte('\n'.code)
        builder.writeUtf8(message)
    }
}
