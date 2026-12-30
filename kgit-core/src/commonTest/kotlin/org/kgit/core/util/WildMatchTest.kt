package org.kgit.core.util

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class WildMatchTest {
    private fun matches(
        pattern: String,
        value: String,
        pathname: Boolean = false,
        ignoreCase: Boolean = false
    ): Boolean = runUnderTest { WildMatch.matches(pattern, value, pathname, ignoreCase) }

    @Test
    fun questionMarkConsumesOneUtf8Byte() {
        assertTrue(matches("f?", "f1"))
        assertTrue(matches("f?", "fA"))
        assertFalse(matches("f?", "fé"), "é is two bytes, so one ? cannot consume it")
        assertTrue(matches("f??", "fé"))
        assertFalse(matches("?", "é"))
        assertTrue(matches("??", "é"))
        assertTrue(matches("é", "é"))
        assertFalse(matches("?", "日"), "a three-byte character needs three ?")
        assertTrue(matches("???", "日"))
    }

    @Test
    fun starMatchesAnyByteSequenceAndCrossesSlashesByDefault() {
        assertTrue(matches("f*", "f"))
        assertTrue(matches("f*", "feature/x"))
        assertTrue(matches("*", ""))
        assertTrue(matches("a*b", "ab"))
        assertTrue(matches("a*b", "axxb"))
        assertFalse(matches("a*b", "abx"))
        assertTrue(matches("f*", "fé"))
    }

    @Test
    fun pathnameFlagControlsWhetherWildcardsCrossSlashes() {
        assertTrue(matches("a/*", "a/b/c"))
        assertFalse(matches("a/*", "a/b/c", pathname = true))
        assertTrue(matches("a/*/c", "a/b/c", pathname = true))
        assertFalse(matches("a/*/c", "a/b/d/c", pathname = true))
        assertTrue(matches("a?c", "a/c"))
        assertFalse(matches("a?c", "a/c", pathname = true))
        assertTrue(matches("a[!x]c", "a/c"))
        assertFalse(
            matches("a[!x]c", "a/c", pathname = true),
            "a negated class still cannot consume the separator"
        )
    }

    @Test
    fun characterClassesSupportRangesNegationAndLiteralMetacharacters() {
        assertTrue(matches("[abc]x", "bx"))
        assertTrue(matches("[a-c]x", "bx"))
        assertFalse(matches("[a-c]x", "dx"))
        assertTrue(matches("[!a-c]x", "dx"))
        assertFalse(matches("[!a-c]x", "bx"))
        assertTrue(matches("[^a-c]x", "dx"))
        assertTrue(matches("[]]", "]"), "a leading ] is a class member")
        assertTrue(matches("[-a]", "-"))
        assertTrue(matches("[a-]", "-"))
        assertTrue(matches("[a\\-z]", "-"))
        assertFalse(matches("[a\\-z]", "m"))
        assertTrue(matches("[\\]]", "]"))
    }

    @Test
    fun doubleAmpersandIsAnOrdinaryClassMember() {
        assertTrue(matches("[a&&b]", "a"))
        assertTrue(matches("[a&&b]", "b"))
        assertTrue(matches("[a&&b]", "&"))
        assertFalse(matches("[a&&b]", "c"))
        assertFalse(matches("[a&&b]", "ab"))
    }

    @Test
    fun escapesTurnPatternCharactersIntoLiterals() {
        assertTrue(matches("a\\*b", "a*b"))
        assertFalse(matches("a\\*b", "axb"))
        assertTrue(matches("a\\?b", "a?b"))
        assertFalse(matches("a\\?b", "a1b"))
        assertTrue(matches("\\[ab\\]", "[ab]"))
        assertTrue(matches("\\\\", "\\"))
    }

    @Test
    fun posixCharacterClassesCoverTheDocumentedByteSets() {
        for ((name, matching, other) in listOf(
            Triple("alnum", "Q", "-"),
            Triple("alpha", "q", "1"),
            Triple("blank", " ", "\n"),
            Triple("cntrl", "\u0001", "a"),
            Triple("digit", "7", "x"),
            Triple("graph", "!", " "),
            Triple("lower", "z", "Z"),
            Triple("print", "~", "\u0001"),
            Triple("punct", "!", "a"),
            Triple("space", "\n", "a"),
            Triple("upper", "Z", "z"),
            Triple("xdigit", "F", "g")
        )) {
            val pattern = "[[:$name:]]"
            assertTrue(matches(pattern, matching), "pattern=$pattern value=$matching")
            assertFalse(matches(pattern, other), "pattern=$pattern value=$other")
        }

        assertTrue(matches("[![:digit:]]", "x"))
        assertFalse(matches("[![:digit:]]", "5"))
        assertTrue(matches("[[:alpha:][:digit:]_]", "_"))
        assertTrue(matches("[[:alpha:][:digit:]_]", "7"))
        assertFalse(matches("[[:alpha:][:digit:]_]", "-"))
        assertFalse(
            matches("[[:notaclass:]]", "n"),
            "Git aborts a match that uses an unknown POSIX class"
        )
    }

    @Test
    fun posixClassesUseAsciiBytesLikeGit() {
        assertTrue(matches("[[:alpha:]][[:alpha:]]", "ab"))
        assertFalse(
            matches("[[:alpha:]][[:alpha:]]", "é"),
            "both UTF-8 bytes would have to be ASCII alpha members"
        )
        assertFalse(matches("[[:upper:]]", "é"))
    }

    @Test
    fun componentAlignedDoubleStarMatchesZeroOrMoreDirectories() {
        assertTrue(matches("a/**/b", "a/b", pathname = true))
        assertTrue(matches("a/**/b", "a/x/b", pathname = true))
        assertTrue(matches("a/**/b", "a/x/y/b", pathname = true))
        assertFalse(matches("a/**/b", "a/bc", pathname = true))
        assertFalse(matches("a/**/b", "a/x/c", pathname = true))

        assertTrue(matches("**/b", "b", pathname = true))
        assertTrue(matches("**/b", "x/b", pathname = true))
        assertTrue(matches("**/b", "x/y/b", pathname = true))
        assertFalse(matches("**/b", "xb", pathname = true))

        assertTrue(matches("a/**", "a/x", pathname = true))
        assertTrue(matches("a/**", "a/x/y", pathname = true))
        assertFalse(matches("a/**", "a", pathname = true))
        assertTrue(matches("**", "any/where", pathname = true))
    }

    @Test
    fun doubleStarIsOnlySpecialWhenItFormsAWholeComponent() {
        assertTrue(matches("a/**b", "a/xxb", pathname = true))
        assertFalse(matches("a/**b", "a/x/b", pathname = true))
        assertTrue(matches("a**b", "axxb", pathname = true))
        assertFalse(matches("a**b", "a/x/b", pathname = true))
        assertTrue(matches("a/*/b", "a/x/b", pathname = true))
        assertFalse(matches("a/*/b", "a/x/y/b", pathname = true))
    }

    @Test
    fun ignoreCaseFoldsAsciiLettersInLiteralsAndClasses() {
        assertTrue(matches("F*", "foo", ignoreCase = true))
        assertFalse(matches("F*", "foo"))
        assertTrue(matches("[a-z]", "A", ignoreCase = true))
        assertTrue(matches("[A-Z]", "a", ignoreCase = true))
        assertTrue(matches("[!a]", "B", ignoreCase = true))
        assertFalse(matches("[!a]", "A", ignoreCase = true))
        assertFalse(
            matches("straße", "STRASSE", ignoreCase = true),
            "byte-oriented case folding does not expand ß to SS"
        )
    }

    @Test
    fun ignoreCaseMatchesBothCasesForUpperAndLowerPosixClasses() {
        for (pattern in listOf("[[:upper:]]", "[[:lower:]]")) {
            for (value in listOf("a", "A", "z", "Z")) {
                assertTrue(
                    matches(pattern, value, ignoreCase = true),
                    "pattern=$pattern value=$value"
                )
            }
            for (value in listOf("1", "-", "é")) {
                assertFalse(
                    matches(pattern, value, ignoreCase = true),
                    "pattern=$pattern value=$value"
                )
            }
        }
        for (pattern in listOf("[![:upper:]]", "[![:lower:]]")) {
            for (value in listOf("a", "A", "z", "Z")) {
                assertFalse(
                    matches(pattern, value, ignoreCase = true),
                    "pattern=$pattern value=$value"
                )
            }
            for (value in listOf("1", "-")) {
                assertTrue(
                    matches(pattern, value, ignoreCase = true),
                    "pattern=$pattern value=$value"
                )
            }
        }
        assertTrue(matches("[[:upper:][:digit:]]", "a", ignoreCase = true))
        assertTrue(matches("[[:upper:][:digit:]]", "A", ignoreCase = true))
        assertTrue(matches("[[:upper:][:digit:]]", "5", ignoreCase = true))
        assertFalse(matches("[![:upper:][:digit:]]", "a", ignoreCase = true))
        assertFalse(matches("[![:upper:][:digit:]]", "A", ignoreCase = true))
        assertTrue(matches("[![:upper:][:digit:]]", "-", ignoreCase = true))

        // Without WM_CASEFOLD each class keeps its one-case meaning.
        assertTrue(matches("[[:upper:]]", "A"))
        assertFalse(matches("[[:upper:]]", "a"))
        assertTrue(matches("[[:lower:]]", "a"))
        assertFalse(matches("[[:lower:]]", "A"))
    }

    @Test
    fun adversarialStarPatternsFinishQuickly() {
        val pattern = "*a".repeat(13) + "*b"
        val matching = "a".repeat(39) + "b"
        val failing = "a".repeat(40)

        val matchingTime = measureTime {
            assertTrue(runUnderTest { WildMatch.matches(pattern, matching) })
        }
        val failingTime = measureTime {
            assertFalse(runUnderTest { WildMatch.matches(pattern, failing) })
        }

        assertTrue(matchingTime.inWholeMilliseconds < 1000, "matching took $matchingTime")
        assertTrue(failingTime.inWholeMilliseconds < 1000, "failing match took $failingTime")
    }
}
