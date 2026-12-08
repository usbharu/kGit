package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class GitDateTest {
    @Test
    fun parsesRawEnvDatesWithAndWithoutAtSign() {
        assertEquals(GitDateValue(0, 0), runUnderTest { GitDate.parse("@0 +0000") })
        assertEquals(
            GitDateValue(1_700_000_000, 540),
            runUnderTest { GitDate.parse("1700000000 +0900") }
        )
        assertEquals(GitDateValue(-100, -330), runUnderTest { GitDate.parse("@-100 -0530") })
    }

    @Test
    fun parsesIsoRfc2822AndGitDefaultDates() {
        // 2023-11-14T22:13:20+09:00
        val isoOffset = GitDateValue(1_699_967_600, 540)
        assertEquals(isoOffset, runUnderTest { GitDate.parse("2023-11-14T22:13:20+09:00") })
        assertEquals(isoOffset, runUnderTest { GitDate.parse("2023-11-14T22:13:20+0900") })
        assertEquals(isoOffset, runUnderTest { GitDate.parse("2023-11-14 22:13:20+09:00") })
        assertEquals(
            GitDateValue(1_700_000_000, 0),
            runUnderTest { GitDate.parse("2023-11-14T22:13:20Z") }
        )
        assertEquals(
            isoOffset,
            runUnderTest { GitDate.parse("Tue, 14 Nov 2023 22:13:20 +0900") }
        )
        assertEquals(
            isoOffset,
            runUnderTest { GitDate.parse("Tue Nov 14 22:13:20 2023 +0900") }
        )
        assertEquals(
            GitDateValue(1_699_967_600 - 7 * 86_400, 540),
            runUnderTest { GitDate.parse("Tue Nov 7 22:13:20 2023 +0900") }
        )
        // Fractional seconds are truncated.
        assertEquals(
            GitDateValue(1_700_000_000, 0),
            runUnderTest { GitDate.parse("2023-11-14T22:13:20.987Z") }
        )
        assertEquals(
            GitDateValue(1_699_967_600, -330),
            runUnderTest { GitDate.parse("2023-11-14T07:43:20-05:30") }
        )
    }

    @Test
    fun rejectsUnsupportedOrMalformedDatesClearly() {
        for (value in listOf(
            "",
            "1700000000",
            "@1700000000",
            "1700000000 +09",
            "1700000000 +9999",
            "1700000000 +1500x",
            "abc +0000",
            "1 +0000 extra",
            "2023-13-14T22:13:20Z",
            "2023-11-14T25:13:20Z",
            "Tue, 14 Foo 2023 22:13:20 +0900",
            "2023-11-14T22:13:20 +9999"
        )) {
            val failure = assertFailsWith<IllegalArgumentException>(value) {
                runUnderTest { GitDate.parse(value) }
            }
            assertEquals(true, failure.message!!.isNotEmpty())
        }
    }

    @Test
    fun parsesZoneLessAndBareEpochDatesWithDefaultOffset() {
        assertEquals(
            GitDateValue(1_700_000_000, 540),
            runUnderTest { GitDate.parse("@1700000000", 540) }
        )
        assertEquals(
            GitDateValue(1_700_000_000, 540),
            runUnderTest { GitDate.parse("1700000000", 540) }
        )
        assertEquals(GitDateValue(-100, -330), runUnderTest { GitDate.parse("@-100", -330) })

        val isoOffset = GitDateValue(1_699_967_600, 540)
        assertEquals(isoOffset, runUnderTest { GitDate.parse("2023-11-14 22:13:20", 540) })
        assertEquals(isoOffset, runUnderTest { GitDate.parse("2023-11-14T22:13:20", 540) })
        // An explicit zone still wins over the default.
        assertEquals(
            isoOffset,
            runUnderTest { GitDate.parse("2023-11-14 22:13:20 +0900", 0) }
        )
        // Seconds are optional, fractional seconds may use a comma, and spaces
        // before the offset are accepted.
        assertEquals(
            GitDateValue(1_699_967_580, 540),
            runUnderTest { GitDate.parse("2023-11-14 22:13", 540) }
        )
        assertEquals(
            isoOffset,
            runUnderTest { GitDate.parse("2023-11-14T22:13:20,987 +09:00", 0) }
        )
    }

    @Test
    fun acceptsGitTimezoneOffsetsBeyondFourteenHours() {
        assertEquals(120, runUnderTest { GitDate.parse("1700000000 +0160").offsetMinutes })
        assertEquals(5999, runUnderTest { GitDate.parse("1700000000 +9959").offsetMinutes })
        assertEquals(-5999, runUnderTest { GitDate.parse("1700000000 -9959").offsetMinutes })
        assertEquals("+9959", runUnderTest { GitDate.formatOffset(5999) })
        assertEquals("-9959", runUnderTest { GitDate.formatOffset(-5999) })
    }

    @Test
    fun formatsTheEpochAndLeapDaysExactlyLikeGit() {
        assertEquals(
            "Thu Jan 1 00:00:00 1970 +0000",
            runUnderTest { GitDate.formatDefault(0, 0) }
        )
        assertEquals(
            "Wed Nov 15 07:13:20 2023 +0900",
            runUnderTest { GitDate.formatDefault(1_700_000_000, 540) }
        )
        assertEquals(
            "Wed Dec 31 18:30:00 1969 -0530",
            runUnderTest { GitDate.formatDefault(0, -330) }
        )
        // 2000-02-29T00:00:00Z, a leap day in a century leap year.
        assertEquals(
            "2000-02-29 00:00:00 +0000",
            runUnderTest { GitDate.formatIso(951_782_400, 0) }
        )
        // 1900 was not a leap year; 1900-03-01 immediately follows 1900-02-28.
        assertEquals(
            "1900-03-01 00:00:00 +0000",
            runUnderTest { GitDate.formatIso(-2_203_891_200, 0) }
        )
    }

    @Test
    fun negativeSecondsUseFloorDivisionRatherThanTruncation() {
        assertEquals(
            "Wed Dec 31 23:59:59 1969 +0000",
            runUnderTest { GitDate.formatDefault(-1, 0) }
        )
        val civil = runUnderTest { GitDate.civil(-1, 0) }
        assertEquals(1969L, civil.year)
        assertEquals(12, civil.month)
        assertEquals(31, civil.day)
        assertEquals(23, civil.hour)
        assertEquals(59, civil.minute)
        assertEquals(59, civil.second)
    }

    @Test
    fun formatsOffsetsInCanonicalForm() {
        assertEquals("+0000", runUnderTest { GitDate.formatOffset(0) })
        assertEquals("+0900", runUnderTest { GitDate.formatOffset(540) })
        assertEquals("-0530", runUnderTest { GitDate.formatOffset(-330) })
    }
}
