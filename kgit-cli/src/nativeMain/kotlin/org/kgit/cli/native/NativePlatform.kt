package org.kgit.cli.native

import org.kgit.cli.host.CliOutput

/**
 * Platform services used by [NativeCliHost].
 *
 * These are `expect`/`actual` rather than direct `platform.posix` calls because
 * `nativeMain` is compiled once as commonized metadata, where C interop is not
 * available. The actual implementations live in `src/posixNativeMain`, which is
 * compiled separately into each native target.
 */
internal expect fun nativePlatformCwd(): String

internal expect fun nativePlatformGetEnv(name: String): String?

internal expect fun nativePlatformReadStdin(): ByteArray

internal expect fun nativePlatformEpochSeconds(): Long

internal expect fun nativePlatformOffsetMinutes(): Int

internal expect fun nativeStdoutOutput(): CliOutput

internal expect fun nativeStderrOutput(): CliOutput

/**
 * Converts local calendar fields to minutes east of UTC for [epochSeconds].
 *
 * Keeping the arithmetic in pure Kotlin avoids platform-specific `tm_gmtoff`
 * fields that MinGW does not expose.
 */
internal fun offsetMinutesFromLocalFields(
    epochSeconds: Long,
    year: Int,
    month: Int,
    day: Int,
    hour: Int,
    minute: Int,
    second: Int
): Int {
    val localAsUtc = daysFromCivil(year, month, day) * 86_400L +
        hour.toLong() * 3_600L +
        minute.toLong() * 60L +
        second.toLong()
    return ((localAsUtc - epochSeconds) / 60L).toInt()
}

/** Howard Hinnant's civil-date-to-days algorithm. */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val adjustedYear = year - if (month <= 2) 1 else 0
    val era = (if (adjustedYear >= 0) adjustedYear else adjustedYear - 399) / 400
    val yearOfEra = adjustedYear - era * 400
    val monthPrime = (month + 9) % 12
    val dayOfYear = (153 * monthPrime + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097L + dayOfEra - 719_468L
}
