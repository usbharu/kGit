package org.kgit.core.objects

/**
 * A Git author/committer identity line:
 * `Name <email> <seconds since epoch> <+HHMM>`.
 *
 * The epoch seconds are kept separate from the timezone offset because Git commits
 * store both. Offsets are validated to the real-world range `-14:00 .. +14:00`.
 *
 * @property name display name; may contain spaces and Unicode but not `<`, `>`,
 * CR, LF or NUL.
 * @property email address; must not contain whitespace, `<`, `>`, CR, LF or NUL.
 * @property whenSeconds seconds since the Unix epoch (may be negative).
 * @property tzOffsetMinutes offset east of UTC in minutes, e.g. 540 for `+0900`.
 */
class PersonIdent(
    val name: String,
    val email: String,
    val whenSeconds: Long,
    val tzOffsetMinutes: Int
) {
    init {
        require(name.none { it == '<' || it == '>' || it == '\n' || it == '\r' || it == '\u0000' }) {
            "invalid character in identity name: $name"
        }
        require(email.none { it.isWhitespace() || it == '<' || it == '>' || it == '\u0000' }) {
            "invalid character in identity email: $email"
        }
        require(tzOffsetMinutes in -MAX_OFFSET_MINUTES..MAX_OFFSET_MINUTES) {
            "timezone offset out of range: $tzOffsetMinutes minutes"
        }
    }

    /** Serializes this identity in Git's `<name> <email> <seconds> <tz>` form. */
    fun toGitString(): String = buildString {
        append(name)
        append(" <")
        append(email)
        append("> ")
        append(whenSeconds)
        append(' ')
        append(formatOffset(tzOffsetMinutes))
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is PersonIdent &&
                name == other.name &&
                email == other.email &&
                whenSeconds == other.whenSeconds &&
                tzOffsetMinutes == other.tzOffsetMinutes
            )

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + email.hashCode()
        result = 31 * result + whenSeconds.hashCode()
        result = 31 * result + tzOffsetMinutes
        return result
    }

    override fun toString(): String = toGitString()

    companion object {
        /** Largest accepted timezone offset, in minutes (`+1400`). */
        const val MAX_OFFSET_MINUTES: Int = 14 * 60

        /**
         * Parses an identity line.
         *
         * The parser anchors on the final `<...>` pair, so names containing spaces
         * (and other characters that Git permits) round-trip correctly.
         */
        fun parse(value: String): PersonIdent {
            require('\n' !in value && '\r' !in value && '\u0000' !in value) {
                "identity must be a single line"
            }
            val emailEnd = value.indexOf('>')
            require(emailEnd > 0) { "identity is missing an email terminator: $value" }
            val emailStart = value.lastIndexOf('<', emailEnd - 1)
            require(emailStart > 0) { "identity is missing '<': $value" }
            require(value[emailStart - 1] == ' ') { "identity name must be followed by ' <': $value" }
            val name = value.substring(0, emailStart - 1)
            val email = value.substring(emailStart + 1, emailEnd)

            val suffixStart = emailEnd + 1
            require(suffixStart < value.length && value[suffixStart] == ' ') {
                "identity is missing the timestamp separator: $value"
            }
            val suffix = value.substring(suffixStart + 1)
            val separator = suffix.lastIndexOf(' ')
            require(separator > 0 && separator < suffix.length - 1) {
                "identity is missing seconds or timezone: $value"
            }
            val secondsText = suffix.substring(0, separator)
            val zoneText = suffix.substring(separator + 1)
            val seconds = secondsText.toLongOrNull()
                ?: throw IllegalArgumentException("invalid identity timestamp: $secondsText")
            val offset = parseOffset(zoneText)

            return PersonIdent(name, email, seconds, offset)
        }

        private fun parseOffset(text: String): Int {
            require(text.length == 5) { "invalid timezone offset: $text" }
            val sign = when (text[0]) {
                '+' -> 1
                '-' -> -1
                else -> throw IllegalArgumentException("invalid timezone sign: $text")
            }
            var hours = 0
            var minutes = 0
            var index = 1
            while (index < 5) {
                val digit = text[index]
                require(digit in '0'..'9') { "invalid timezone offset: $text" }
                if (index <= 2) {
                    hours = hours * 10 + (digit - '0')
                } else {
                    minutes = minutes * 10 + (digit - '0')
                }
                index++
            }
            require(minutes in 0..59) { "invalid timezone minutes: $text" }
            val total = hours * 60 + minutes
            require(total <= MAX_OFFSET_MINUTES) { "timezone offset out of range: $text" }
            return sign * total
        }

        private fun formatOffset(offsetMinutes: Int): String {
            val absolute = if (offsetMinutes < 0) -offsetMinutes else offsetMinutes
            val sign = if (offsetMinutes < 0) '-' else '+'
            val hours = absolute / 60
            val minutes = absolute % 60
            return buildString {
                append(sign)
                append(twoDigits(hours))
                append(twoDigits(minutes))
            }
        }

        private fun twoDigits(value: Int): String =
            if (value < 10) "0$value" else value.toString()
    }
}
