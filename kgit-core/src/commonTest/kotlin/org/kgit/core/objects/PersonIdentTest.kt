package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PersonIdentTest {
    @Test
    fun serializesGitIdentityLine() {
        assertEquals(
            "Alice <alice@example.com> 1700000000 +0900",
            PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540).toGitString()
        )
        assertEquals(
            "Bob <bob@example.com> -1 -0530",
            PersonIdent("Bob", "bob@example.com", -1, -330).toGitString()
        )
        assertEquals(
            "Zero <zero@example.com> 0 +0000",
            PersonIdent("Zero", "zero@example.com", 0, 0).toGitString()
        )
        assertEquals(
            "Extreme <e@example.com> 1 +1400",
            PersonIdent("Extreme", "e@example.com", 1, 840).toGitString()
        )
    }

    @Test
    fun parsesNamesWithSpacesUnicodeAndUnusualCharacters() {
        val value = "Alice  Ünïcode <alice+git@example.com> 1700000000 +0900"
        val ident = PersonIdent.parse(value)
        assertEquals("Alice  Ünïcode", ident.name)
        assertEquals("alice+git@example.com", ident.email)
        assertEquals(1_700_000_000, ident.whenSeconds)
        assertEquals(540, ident.tzOffsetMinutes)
        assertEquals(value, ident.toGitString())
    }

    @Test
    fun roundTripsNegativeTimestampsAndTimezones() {
        val values = listOf(
            PersonIdent("A", "a@example.com", -123456789, 0),
            PersonIdent("B", "b@example.com", -1, -330),
            PersonIdent("C", "c@example.com", 0, 840),
            PersonIdent("D", "d@example.com", 1, -720),
            PersonIdent("", "empty-name@example.com", 2, 60)
        )
        for (ident in values) {
            val parsed = PersonIdent.parse(ident.toGitString())
            assertEquals(ident, parsed)
            assertEquals(ident.toGitString(), parsed.toGitString())
        }
    }

    @Test
    fun offsetZeroIsAlwaysSerializedAsPlusZero() {
        val ident = PersonIdent.parse("A <a@example.com> 0 -0000")
        assertEquals(0, ident.tzOffsetMinutes)
        assertEquals("A <a@example.com> 0 +0000", ident.toGitString())
    }

    @Test
    fun rejectsInvalidIdentities() {
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A <B", "a@example.com", 0, 0)
        }
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A", "a b@example.com", 0, 0)
        }
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A", "a@example.com", 0, 841)
        }
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A", "a@example.com", 0, -841)
        }
    }

    @Test
    fun rejectsMalformedLines() {
        val malformed = listOf(
            "",
            "Alice",
            "Alice alice@example.com 0 +0000",
            "Alice <alice@example.com>",
            "Alice <alice@example.com> 0",
            "Alice <alice@example.com> nope +0000",
            "Alice <alice@example.com> 0 +900",
            "Alice <alice@example.com> 0 +0960",
            "Alice <alice@example.com> 0 +1500",
            "Alice <alice@example.com> 0 0900",
            "Alice <alice@example.com> 0 +09x0",
            "Alice <alice@example.com> 0 +1401",
            "Alice <alice@example.com>\n0 +0000"
        )
        for (value in malformed) {
            assertFailsWith<IllegalArgumentException>("expected failure for '$value'") {
                PersonIdent.parse(value)
            }
        }
    }
}
