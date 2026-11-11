package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GitDateTest {
    @Test
    fun parsesRawEnvDatesWithAndWithoutAtSign() {
        assertEquals(GitDateValue(0, 0), GitDate.parse("@0 +0000"))
        assertEquals(GitDateValue(1_700_000_000, 540), GitDate.parse("1700000000 +0900"))
        assertEquals(GitDateValue(-100, -330), GitDate.parse("@-100 -0530"))
    }

    @Test
    fun rejectsUnsupportedOrMalformedDatesClearly() {
        for (value in listOf(
            "",
            "1700000000",
            "@1700000000",
            "2023-11-14T22:13:20Z",
            "1700000000 +09",
            "1700000000 +0960",
            "1700000000 +1500",
            "abc +0000",
            "1 +0000 extra"
        )) {
            val failure = assertFailsWith<IllegalArgumentException>(value) {
                GitDate.parse(value)
            }
            assertEquals(true, failure.message!!.isNotEmpty())
        }
    }

    @Test
    fun formatsTheEpochAndLeapDaysExactlyLikeGit() {
        assertEquals(
            "Thu Jan 1 00:00:00 1970 +0000",
            GitDate.formatDefault(0, 0)
        )
        assertEquals(
            "Wed Nov 15 07:13:20 2023 +0900",
            GitDate.formatDefault(1_700_000_000, 540)
        )
        assertEquals(
            "Wed Dec 31 18:30:00 1969 -0530",
            GitDate.formatDefault(0, -330)
        )
        // 2000-02-29T00:00:00Z, a leap day in a century leap year.
        assertEquals(
            "2000-02-29 00:00:00 +0000",
            GitDate.formatIso(951_782_400, 0)
        )
        // 1900 was not a leap year; 1900-03-01 immediately follows 1900-02-28.
        assertEquals(
            "1900-03-01 00:00:00 +0000",
            GitDate.formatIso(-2_203_891_200, 0)
        )
    }

    @Test
    fun negativeSecondsUseFloorDivisionRatherThanTruncation() {
        assertEquals(
            "Wed Dec 31 23:59:59 1969 +0000",
            GitDate.formatDefault(-1, 0)
        )
        val civil = GitDate.civil(-1, 0)
        assertEquals(1969L, civil.year)
        assertEquals(12, civil.month)
        assertEquals(31, civil.day)
        assertEquals(23, civil.hour)
        assertEquals(59, civil.minute)
        assertEquals(59, civil.second)
    }

    @Test
    fun formatsOffsetsInCanonicalForm() {
        assertEquals("+0000", GitDate.formatOffset(0))
        assertEquals("+0900", GitDate.formatOffset(540))
        assertEquals("-0530", GitDate.formatOffset(-330))
    }
}
