package org.kgit.core.util

/**
 * A Git-compatible timestamp: seconds since the Unix epoch together with a
 * timezone offset east of UTC in minutes.
 *
 * Git stores these two values separately in `PersonIdent`, so keeping them
 * separate here avoids silently reinterpreting an instant in the machine's
 * local timezone.
 */
data class GitDateValue(val epochSeconds: Long, val offsetMinutes: Int) {
    init {
        require(offsetMinutes in -MAX_OFFSET_MINUTES..MAX_OFFSET_MINUTES) {
            "timezone offset out of range: $offsetMinutes minutes"
        }
    }

    companion object {
        /** Largest accepted offset, in minutes (`+1400`). */
        const val MAX_OFFSET_MINUTES: Int = 14 * 60
    }
}

/**
 * Pure-Kotlin date handling for Git timestamps.
 *
 * The implementation deliberately avoids `java.time` so it also works on
 * JavaScript, Wasm and Kotlin/Native. Date arithmetic uses Howard Hinnant's
 * proleptic Gregorian civil-date algorithms, which agree with Git and with
 * `java.time` for ordinary timestamps (including pre-epoch instants).
 */
object GitDate {
    private val WEEKDAYS = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
    private val MONTHS = arrayOf(
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    )

    /**
     * Parses Git's raw date syntax used by the `GIT_AUTHOR_DATE` and
     * `GIT_COMMITTER_DATE` environment variables:
     *
     * `@<epoch> <+HHMM>` or `<epoch> <+HHMM>`.
     *
     * Other Git date formats (RFC 2822, ISO 8601, ...) are intentionally not
     * accepted; callers get a clear error rather than a silently wrong date.
     */
    fun parse(text: String): GitDateValue {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("empty Git date")
        val tokens = trimmed.split(' ', '\t').filter { it.isNotEmpty() }
        if (tokens.size != 2) {
            throw IllegalArgumentException(
                "unsupported Git date '$text' (expected '@<epoch> <+HHMM>' or '<epoch> <+HHMM>')"
            )
        }

        val epochText = if (tokens[0].startsWith("@")) tokens[0].substring(1) else tokens[0]
        if (epochText.isEmpty() || epochText == "-" || epochText == "+") {
            throw IllegalArgumentException("invalid epoch seconds in Git date: '$text'")
        }
        if (epochText[0] == '-' || epochText[0] == '+') {
            if (epochText.length == 1 || epochText.substring(1).any { it !in '0'..'9' }) {
                throw IllegalArgumentException("invalid epoch seconds in Git date: '$text'")
            }
        } else if (epochText.any { it !in '0'..'9' }) {
            throw IllegalArgumentException("invalid epoch seconds in Git date: '$text'")
        }
        val epoch = epochText.toLongOrNull()
            ?: throw IllegalArgumentException("epoch seconds out of range in Git date: '$text'")

        val offsetText = tokens[1]
        val offset = parseOffset(offsetText)
        return GitDateValue(epoch, offset)
    }

    /** Formats Git's default `git log` date: `EEE MMM d HH:mm:ss yyyy +HHMM`. */
    fun formatDefault(epochSeconds: Long, offsetMinutes: Int): String {
        val civil = civil(epochSeconds, offsetMinutes)
        return buildString {
            append(WEEKDAYS[civil.dayOfWeek])
            append(' ')
            append(MONTHS[civil.month - 1])
            append(' ')
            append(civil.day)
            append(' ')
            append(twoDigits(civil.hour))
            append(':')
            append(twoDigits(civil.minute))
            append(':')
            append(twoDigits(civil.second))
            append(' ')
            append(civil.year)
            append(' ')
            append(formatOffset(offsetMinutes))
        }
    }

    /** Alias for [formatDefault]. */
    fun formatLogDate(epochSeconds: Long, offsetMinutes: Int): String =
        formatDefault(epochSeconds, offsetMinutes)

    /** Overload accepting a parsed value. */
    fun formatDefault(value: GitDateValue): String =
        formatDefault(value.epochSeconds, value.offsetMinutes)

    /** Formats an ISO-8601-like local date: `yyyy-MM-dd HH:mm:ss +HHMM`. */
    fun formatIso(epochSeconds: Long, offsetMinutes: Int): String {
        val civil = civil(epochSeconds, offsetMinutes)
        return buildString {
            append(civil.year.toString().padStart(4, '0'))
            append('-')
            append(twoDigits(civil.month))
            append('-')
            append(twoDigits(civil.day))
            append(' ')
            append(twoDigits(civil.hour))
            append(':')
            append(twoDigits(civil.minute))
            append(':')
            append(twoDigits(civil.second))
            append(' ')
            append(formatOffset(offsetMinutes))
        }
    }

    /** Alias for [formatIso]. */
    fun formatIsoDate(epochSeconds: Long, offsetMinutes: Int): String =
        formatIso(epochSeconds, offsetMinutes)

    /** Overload accepting a parsed value. */
    fun formatIso(value: GitDateValue): String =
        formatIso(value.epochSeconds, value.offsetMinutes)

    /** Formats an offset in minutes as `+HHMM` / `-HHMM`. */
    fun formatOffset(offsetMinutes: Int): String {
        require(offsetMinutes in -GitDateValue.MAX_OFFSET_MINUTES..GitDateValue.MAX_OFFSET_MINUTES) {
            "timezone offset out of range: $offsetMinutes minutes"
        }
        val absolute = if (offsetMinutes < 0) -offsetMinutes else offsetMinutes
        return buildString {
            append(if (offsetMinutes < 0) '-' else '+')
            append(twoDigits(absolute / 60))
            append(twoDigits(absolute % 60))
        }
    }

    /** Converts an instant and offset into civil date/time fields. */
    fun civil(epochSeconds: Long, offsetMinutes: Int): CivilDateTime {
        require(offsetMinutes in -GitDateValue.MAX_OFFSET_MINUTES..GitDateValue.MAX_OFFSET_MINUTES) {
            "timezone offset out of range: $offsetMinutes minutes"
        }
        val localSeconds = epochSeconds + offsetMinutes.toLong() * 60L
        val days = floorDiv(localSeconds, SECONDS_PER_DAY)
        val secondOfDay = (localSeconds - days * SECONDS_PER_DAY).toInt()
        val (year, month, day) = civilFromDays(days)
        val dayOfWeek = floorMod(days + 4L, 7L).toInt() // 1970-01-01 was a Thursday.
        return CivilDateTime(
            year = year,
            month = month,
            day = day,
            hour = secondOfDay / 3600,
            minute = (secondOfDay / 60) % 60,
            second = secondOfDay % 60,
            dayOfWeek = dayOfWeek
        )
    }

    /**
     * Civil date/time fields in the requested offset.
     *
     * @property dayOfWeek 0 = Sunday, 1 = Monday, ... 6 = Saturday.
     */
    data class CivilDateTime(
        val year: Long,
        val month: Int,
        val day: Int,
        val hour: Int,
        val minute: Int,
        val second: Int,
        val dayOfWeek: Int
    )

    /** Parses `+HHMM`, `-HHMM`. */
    private fun parseOffset(text: String): Int {
        if (text.length != 5) throw IllegalArgumentException("invalid timezone offset: $text")
        val sign = when (text[0]) {
            '+' -> 1
            '-' -> -1
            else -> throw IllegalArgumentException("invalid timezone offset: $text")
        }
        if (text[1] !in '0'..'9' || text[2] !in '0'..'9' ||
            text[3] !in '0'..'9' || text[4] !in '0'..'9'
        ) {
            throw IllegalArgumentException("invalid timezone offset: $text")
        }
        val hours = (text[1] - '0') * 10 + (text[2] - '0')
        val minutes = (text[3] - '0') * 10 + (text[4] - '0')
        if (minutes !in 0..59) throw IllegalArgumentException("invalid timezone offset: $text")
        val total = hours * 60 + minutes
        if (total > GitDateValue.MAX_OFFSET_MINUTES) {
            throw IllegalArgumentException("timezone offset out of range: $text")
        }
        return sign * total
    }

    private fun civilFromDays(daysSinceEpoch: Long): Triple<Long, Int, Int> {
        // Howard Hinnant, "chrono-Compatible Low-Level Date Algorithms".
        val z = daysSinceEpoch + 719468L
        val era = floorDiv(z, 146097L)
        val dayOfEra = z - era * 146097L // [0, 146096]
        val yearOfEra = (dayOfEra - dayOfEra / 1460L + dayOfEra / 36524L - dayOfEra / 146096L) / 365L
        val year = yearOfEra + era * 400L
        val dayOfYear = dayOfEra - (365L * yearOfEra + yearOfEra / 4L - yearOfEra / 100L)
        val monthPrime = (5L * dayOfYear + 2L) / 153L // [0, 11]
        val day = dayOfYear - (153L * monthPrime + 2L) / 5L + 1L
        val month = monthPrime + if (monthPrime < 10L) 3L else -9L
        return Triple(year + if (month <= 2L) 1L else 0L, month.toInt(), day.toInt())
    }

    private fun floorDiv(value: Long, divisor: Long): Long {
        val quotient = value / divisor
        return if (value < 0 && quotient * divisor != value) quotient - 1 else quotient
    }

    private fun floorMod(value: Long, divisor: Long): Long {
        val remainder = value % divisor
        return if (remainder < 0) remainder + divisor else remainder
    }

    private fun twoDigits(value: Int): String =
        if (value in 0..9) "0$value" else value.toString()

    private const val SECONDS_PER_DAY: Long = 86_400L
}
