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
        assertEquals(
            "Pseudo <p@example.com> 2 +9959",
            PersonIdent("Pseudo", "p@example.com", 2, 5999).toGitString()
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
    fun acceptsIdentityShapesThatGitConsidersValid() {
        val spacedEmail = PersonIdent.parse("A <a b@c> 1700000000 +0000")
        assertEquals("A", spacedEmail.name)
        assertEquals("a b@c", spacedEmail.email)

        val padded = PersonIdent.parse("  Alice   <alice@example.com>    1700000000   +0900")
        assertEquals("Alice", padded.name)
        assertEquals(1_700_000_000, padded.whenSeconds)
        assertEquals(540, padded.tzOffsetMinutes)

        // Git normalizes minute fields 60..99 into hours.
        val normalized = PersonIdent.parse("A <a@b> 0 +0160")
        assertEquals(120, normalized.tzOffsetMinutes)
        assertEquals("+0200", normalized.toGitString().substringAfterLast(' '))

        val maximum = PersonIdent.parse("A <a@b> 0 +9959")
        assertEquals(5999, maximum.tzOffsetMinutes)
        assertEquals("A <a@b> 0 +9959", maximum.toGitString())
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
            PersonIdent("A", "a<b@example.com", 0, 0)
        }
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A", "a>b@example.com", 0, 0)
        }
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A", "a@example.com", 0, 6000)
        }
        assertFailsWith<IllegalArgumentException> {
            PersonIdent("A", "a@example.com", 0, -6000)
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
            "Alice <alice@example.com> 0 +0960x",
            "Alice <alice@example.com> 0 +9999",
            "Alice <alice@example.com> 0 0900",
            "Alice <alice@example.com> 0 +09x0",
            "Alice <alice@example.com> 0 +1401x",
            "Alice <alice@example.com>\n0 +0000"
        )
        for (value in malformed) {
            assertFailsWith<IllegalArgumentException>("expected failure for '$value'") {
                PersonIdent.parse(value)
            }
        }
    }
}
