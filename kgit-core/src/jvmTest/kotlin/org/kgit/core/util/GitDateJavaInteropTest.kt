package org.kgit.core.util

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

class GitDateJavaInteropTest {
    @Test
    fun defaultAndIsoDatesMatchJavaTimeAcrossEpochsAndOffsets() {
        val defaultFormat = DateTimeFormatter.ofPattern(
            "EEE MMM d HH:mm:ss yyyy Z",
            Locale.ENGLISH
        )
        val isoFormat = DateTimeFormatter.ofPattern(
            "yyyy-MM-dd HH:mm:ss Z",
            Locale.ENGLISH
        )
        val epochs = listOf(
            -3_000_000_000L,
            -2_203_891_200L,
            -86_401L,
            -1L,
            0L,
            1L,
            951_782_400L, // 2000-02-29
            1_234_567_890L,
            1_700_000_000L,
            2_000_000_000L
        )
        val offsets = listOf(-840, -330, 0, 60, 540, 840)
        for (epoch in epochs) {
            for (offset in offsets) {
                val time = Instant.ofEpochSecond(epoch)
                    .atOffset(ZoneOffset.ofTotalSeconds(offset * 60))
                assertEquals(
                    defaultFormat.format(time),
                    GitDate.formatDefault(epoch, offset),
                    "default date for epoch=$epoch offset=$offset"
                )
                assertEquals(
                    isoFormat.format(time),
                    GitDate.formatIso(epoch, offset),
                    "ISO date for epoch=$epoch offset=$offset"
                )
            }
        }
    }
}
