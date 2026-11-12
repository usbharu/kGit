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
        /** Largest accepted offset, in minutes (`+9959`). */
        const val MAX_OFFSET_MINUTES: Int = 99 * 60 + 59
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
     * Parses the date syntax accepted by `GIT_AUTHOR_DATE` and
     * `GIT_COMMITTER_DATE`:
     *
     * - `@<epoch> <+HHMM>` or `<epoch> <+HHMM>`;
     * - ISO 8601 `YYYY-MM-DDTHH:MM:SS+HH:MM`, `...-HH:MM` and `...Z`
     *   (a space instead of `T`, a space before the offset, offsets without `:`,
     *   missing seconds and comma or dot fractional seconds are also accepted);
     * - RFC 2822 `Tue, 14 Nov 2023 22:13:20 +0900`;
     * - Git's default `EEE MMM d HH:mm:ss yyyy +HHMM`.
     *
     * Fractional seconds are accepted and truncated to whole seconds, matching
     * Git's second-resolution commit timestamps.
     *
     * This overload requires an explicit timezone, matching the historical API.
     * Use [parse] with [defaultOffsetMinutes] for zone-less dates such as
     * `2023-11-14 22:13:20` or `@1234567890`.
     */
    fun parse(text: String): GitDateValue = parseInternal(text, null)

    /**
     * Parses a Git date, using [defaultOffsetMinutes] for forms without a
     * timezone: a bare epoch (`1234567890` or `@1234567890`) and ISO dates such
     * as `2023-11-14 22:13:20`. Explicit zones in the input always win.
     */
    fun parse(text: String, defaultOffsetMinutes: Int): GitDateValue {
        require(
            defaultOffsetMinutes in
                -GitDateValue.MAX_OFFSET_MINUTES..GitDateValue.MAX_OFFSET_MINUTES
        ) {
            "timezone offset out of range: $defaultOffsetMinutes minutes"
        }
        return parseInternal(text, defaultOffsetMinutes)
    }

    private fun parseInternal(text: String, defaultOffsetMinutes: Int?): GitDateValue {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("empty Git date")

        val tokens = trimmed.split(' ', '\t').filter { it.isNotEmpty() }
        if (tokens.size == 2 && looksLikeEpoch(tokens[0]) && looksLikeOffset(tokens[1])) {
            return parseRawEpoch(tokens[0], tokens[1], text)
        }
        if (tokens.size == 1 && looksLikeEpoch(tokens[0])) {
            if (defaultOffsetMinutes == null) {
                throw IllegalArgumentException(
                    "Git date '$text' is missing its timezone; pass a default offset"
                )
            }
            return parseRawEpoch(tokens[0], null, text, defaultOffsetMinutes)
        }

        parseIso8601(trimmed, defaultOffsetMinutes)?.let { return it }
        parseRfc2822(trimmed)?.let { return it }
        parseDefault(trimmed)?.let { return it }

        throw IllegalArgumentException(
            "unsupported Git date '$text' (expected raw epoch, ISO 8601, RFC 2822 " +
                "or 'EEE MMM d HH:mm:ss yyyy +HHMM')"
        )
    }

    private fun parseRawEpoch(
        epochToken: String,
        offsetToken: String?,
        text: String,
        defaultOffsetMinutes: Int? = null
    ): GitDateValue {
        val epochText = if (epochToken.startsWith("@")) epochToken.substring(1) else epochToken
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
        val offset = when {
            offsetToken != null -> parseOffset(offsetToken)
            defaultOffsetMinutes != null -> defaultOffsetMinutes
            else -> throw IllegalArgumentException("Git date '$text' is missing its timezone")
        }
        return GitDateValue(epoch, offset)
    }

    private fun looksLikeEpoch(token: String): Boolean {
        val value = if (token.startsWith("@")) token.substring(1) else token
        if (value.isEmpty()) return false
        val digits = if (value[0] == '-' || value[0] == '+') value.substring(1) else value
        return digits.isNotEmpty() && digits.all { it in '0'..'9' }
    }

    private fun looksLikeOffset(token: String): Boolean =
        token.length == 5 &&
            (token[0] == '+' || token[0] == '-') &&
            token.substring(1).all { it in '0'..'9' }

    private fun parseIso8601(text: String, defaultOffsetMinutes: Int?): GitDateValue? {
        val match = ISO_DATE.matchEntire(text) ?: return null
        val year = match.groupValues[1]
        val month = match.groupValues[2]
        val day = match.groupValues[3]
        val hour = match.groupValues[4]
        val minute = match.groupValues[5]
        val second = match.groupValues[6].ifEmpty { "0" }
        val zone = match.groupValues[7]
        val sign = match.groupValues[8]
        val offsetHours = match.groupValues[9]
        val offsetMinutes = match.groupValues[10]
        val offset = when {
            zone.isEmpty() -> defaultOffsetMinutes ?: return null
            zone.equals("Z", ignoreCase = true) -> 0
            else -> {
                if (sign.isEmpty()) return null
                parseOffsetParts(sign, offsetHours, offsetMinutes)
            }
        }
        return civilToValue(
            year.toLong(), month.toInt(), day.toInt(),
            hour.toInt(), minute.toInt(), second.toInt(), offset
        )
    }

    private fun parseRfc2822(text: String): GitDateValue? {
        val match = RFC_2822.matchEntire(text) ?: return null
        val day = match.groupValues[3]
        val month = match.groupValues[4]
        val year = match.groupValues[5]
        val hour = match.groupValues[6]
        val minute = match.groupValues[7]
        val second = match.groupValues[8]
        val offsetText = match.groupValues[9]
        return civilToValue(
            year.toLong(),
            monthNumber(month) ?: return null,
            day.toInt(), hour.toInt(), minute.toInt(), second.toInt(),
            parseOffset(offsetText)
        )
    }

    private fun parseDefault(text: String): GitDateValue? {
        val match = DEFAULT_DATE.matchEntire(text) ?: return null
        val month = match.groupValues[2]
        val day = match.groupValues[3]
        val hour = match.groupValues[4]
        val minute = match.groupValues[5]
        val second = match.groupValues[6]
        val year = match.groupValues[7]
        val offsetText = match.groupValues[8]
        return civilToValue(
            year.toLong(),
            monthNumber(month) ?: return null,
            day.toInt(), hour.toInt(), minute.toInt(), second.toInt(),
            parseOffset(offsetText)
        )
    }

    private fun civilToValue(
        year: Long,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        offsetMinutes: Int
    ): GitDateValue {
        if (month !in 1..12) throw IllegalArgumentException("invalid month in Git date: $month")
        if (day !in 1..31) throw IllegalArgumentException("invalid day in Git date: $day")
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..60) {
            throw IllegalArgumentException("invalid time of day in Git date")
        }
        val days = daysFromCivil(year, month, day)
        val epoch = days * SECONDS_PER_DAY +
            hour.toLong() * 3600L + minute.toLong() * 60L + second.toLong() -
            offsetMinutes.toLong() * 60L
        return GitDateValue(epoch, offsetMinutes)
    }

    private fun monthNumber(text: String): Int? {
        val prefix = text.take(3).lowercase()
        val index = MONTHS.indexOfFirst { it.lowercase() == prefix }
        return if (index >= 0) index + 1 else null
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
        val sign = text[0].toString()
        if (sign != "+" && sign != "-") {
            throw IllegalArgumentException("invalid timezone offset: $text")
        }
        return parseOffsetParts(sign, text.substring(1, 3), text.substring(3, 5))
    }

    private fun parseOffsetParts(sign: String, hoursText: String, minutesText: String): Int {
        if (sign != "+" && sign != "-") {
            throw IllegalArgumentException("invalid timezone sign: $sign")
        }
        if (hoursText.length != 2 || minutesText.length != 2 ||
            hoursText.any { it !in '0'..'9' } || minutesText.any { it !in '0'..'9' }
        ) {
            throw IllegalArgumentException("invalid timezone offset: $sign$hoursText$minutesText")
        }
        val hours = hoursText.toInt()
        val minutes = minutesText.toInt()
        // Git accepts minute fields 60..99 and normalizes them into hours.
        val total = hours * 60 + minutes
        if (total > GitDateValue.MAX_OFFSET_MINUTES) {
            throw IllegalArgumentException("timezone offset out of range: $sign$hoursText$minutesText")
        }
        return if (sign == "-") -total else total
    }

    private fun daysFromCivil(year: Long, month: Int, day: Int): Long {
        // Howard Hinnant, inverse of civilFromDays.
        val adjustedYear = if (month <= 2) year - 1 else year
        val era = floorDiv(adjustedYear, 400L)
        val yearOfEra = adjustedYear - era * 400L
        val monthPrime = if (month > 2) month - 3 else month + 9
        val dayOfYear = (153L * monthPrime + 2L) / 5L + day - 1L
        val dayOfEra = yearOfEra * 365L + yearOfEra / 4L - yearOfEra / 100L + dayOfYear
        return era * 146_097L + dayOfEra - 719_468L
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

    private val ISO_DATE = Regex(
        "^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2})(?::(\\d{2})(?:[.,]\\d+)?)?" +
            "(?:\\s*(Z|([+-])(\\d{2}):?(\\d{2})))?$",
        RegexOption.IGNORE_CASE
    )

    private val RFC_2822 = Regex(
        "^(([A-Za-z]{3}),\\s*)?(\\d{1,2})\\s+([A-Za-z]{3})\\s+(\\d{4})\\s+" +
            "(\\d{2}):(\\d{2}):(\\d{2})\\s+([+-]\\d{4})$"
    )

    private val DEFAULT_DATE = Regex(
        "^([A-Za-z]{3})\\s+([A-Za-z]{3})\\s+(\\d{1,2})\\s+" +
            "(\\d{2}):(\\d{2}):(\\d{2})\\s+(\\d{4})\\s+([+-]\\d{4})$"
    )
}
