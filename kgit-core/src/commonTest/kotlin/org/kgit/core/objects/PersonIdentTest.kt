package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class PersonIdentTest {
    @Test
    fun serializesGitIdentityLine() {
        val alice = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)
        assertEquals(
            "Alice <alice@example.com> 1700000000 +0900",
            runUnderTest { alice.toGitString() }
        )
        val bob = PersonIdent("Bob", "bob@example.com", -1, -330)
        assertEquals(
            "Bob <bob@example.com> -1 -0530",
            runUnderTest { bob.toGitString() }
        )
        val zero = PersonIdent("Zero", "zero@example.com", 0, 0)
        assertEquals(
            "Zero <zero@example.com> 0 +0000",
            runUnderTest { zero.toGitString() }
        )
        val extreme = PersonIdent("Extreme", "e@example.com", 1, 840)
        assertEquals(
            "Extreme <e@example.com> 1 +1400",
            runUnderTest { extreme.toGitString() }
        )
        val pseudo = PersonIdent("Pseudo", "p@example.com", 2, 5999)
        assertEquals(
            "Pseudo <p@example.com> 2 +9959",
            runUnderTest { pseudo.toGitString() }
        )
    }

    @Test
    fun parsesNamesWithSpacesUnicodeAndUnusualCharacters() {
        val value = "Alice  Ünïcode <alice+git@example.com> 1700000000 +0900"
        val ident = runUnderTest { PersonIdent.parse(value) }
        assertEquals("Alice  Ünïcode", ident.name)
        assertEquals("alice+git@example.com", ident.email)
        assertEquals(1_700_000_000, ident.whenSeconds)
        assertEquals(540, ident.tzOffsetMinutes)
        assertEquals(value, runUnderTest { ident.toGitString() })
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
            val line = ident.toGitString()
            val parsed = runUnderTest { PersonIdent.parse(line) }
            assertEquals(ident, parsed)
            assertEquals(line, runUnderTest { parsed.toGitString() })
        }
    }

    @Test
    fun acceptsIdentityShapesThatGitConsidersValid() {
        val spacedEmail = runUnderTest { PersonIdent.parse("A <a b@c> 1700000000 +0000") }
        assertEquals("A", spacedEmail.name)
        assertEquals("a b@c", spacedEmail.email)

        val padded = runUnderTest { PersonIdent.parse("  Alice   <alice@example.com>    1700000000   +0900") }
        assertEquals("Alice", padded.name)
        assertEquals(1_700_000_000, padded.whenSeconds)
        assertEquals(540, padded.tzOffsetMinutes)

        // Git normalizes minute fields 60..99 into hours.
        val normalized = runUnderTest { PersonIdent.parse("A <a@b> 0 +0160") }
        assertEquals(120, normalized.tzOffsetMinutes)
        assertEquals("+0200", runUnderTest { normalized.toGitString() }.substringAfterLast(' '))

        val maximum = runUnderTest { PersonIdent.parse("A <a@b> 0 +9959") }
        assertEquals(5999, maximum.tzOffsetMinutes)
        assertEquals("A <a@b> 0 +9959", runUnderTest { maximum.toGitString() })
    }

    @Test
    fun offsetZeroIsAlwaysSerializedAsPlusZero() {
        val ident = runUnderTest { PersonIdent.parse("A <a@example.com> 0 -0000") }
        assertEquals(0, ident.tzOffsetMinutes)
        assertEquals("A <a@example.com> 0 +0000", runUnderTest { ident.toGitString() })
    }

    @Test
    fun rejectsInvalidIdentities() {
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PersonIdent("A <B", "a@example.com", 0, 0) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PersonIdent("A", "a<b@example.com", 0, 0) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PersonIdent("A", "a>b@example.com", 0, 0) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PersonIdent("A", "a@example.com", 0, 6000) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PersonIdent("A", "a@example.com", 0, -6000) }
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
                runUnderTest { PersonIdent.parse(value) }
            }
        }
    }
}
