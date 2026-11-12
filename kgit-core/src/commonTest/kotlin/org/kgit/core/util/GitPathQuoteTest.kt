package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitPathQuoteTest {
    @Test
    fun delIsAlwaysQuotedEvenWhenHighBytesAreNot() {
        val path = "del".encodeToByteArray() + 0x7F.toByte() + "name".encodeToByteArray()

        assertTrue(GitPathQuote.needsQuoting(path, quoteHighBytes = false))
        assertEquals(
            "\"del\\177name\"",
            GitPathQuote.quote(path, quoteHighBytes = false).decodeToString()
        )
        assertEquals(
            "\"del\\177name\"",
            GitPathQuote.quote(path, quoteHighBytes = true).decodeToString()
        )
    }

    @Test
    fun controlBytesAreQuotedButOtherHighBytesFollowTheOption() {
        val control = byteArrayOf('a'.code.toByte(), 0x01, 'b'.code.toByte())
        assertEquals("\"a\\001b\"", GitPathQuote.quote(control, quoteHighBytes = false).decodeToString())

        val high = "caf\u00e9".encodeToByteArray()
        assertFalse(GitPathQuote.needsQuoting(high, quoteHighBytes = false))
        assertEquals("caf\u00e9", GitPathQuote.quote(high, quoteHighBytes = false).decodeToString())
        assertTrue(GitPathQuote.needsQuoting(high, quoteHighBytes = true))
        assertEquals(
            "\"caf\\303\\251\"",
            GitPathQuote.quote(high, quoteHighBytes = true).decodeToString()
        )
    }

    @Test
    fun spacesAreNotSpecialInGitQuotedPaths() {
        val path = "a b\tc".encodeToByteArray()
        assertTrue(GitPathQuote.needsQuoting(path, quoteHighBytes = false))
        assertEquals("\"a b\\tc\"", GitPathQuote.quote(path, quoteHighBytes = false).decodeToString())
    }
}
