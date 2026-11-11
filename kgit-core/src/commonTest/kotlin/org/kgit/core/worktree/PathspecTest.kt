package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathspecTest {
    @Test
    fun literalPathsSelectThemselvesAndTheirSubtrees() {
        val file = Pathspec.compile("sub/a.txt")
        assertTrue(file.matches("sub/a.txt"))
        assertFalse(file.matches("sub/a.txt.bak"))
        assertFalse(file.matches("other/sub/a.txt"))

        val directory = Pathspec.compile("sub")
        assertTrue(directory.matches("sub"))
        assertTrue(directory.matches("sub/deep/b.txt"))
        assertFalse(directory.matches("submarine/x"))

        assertFalse(file.hasWildcard)
        assertEquals("sub/a.txt", file.literalPath)
    }

    @Test
    fun starMatchesSlashesButQuestionMarkDoesNot() {
        val star = Pathspec.compile("sub/*.txt")
        assertTrue(star.matches("sub/a.txt"))
        // Git pathspec `*` is not gitignore's `*`: it crosses `/`.
        assertTrue(star.matches("sub/deep/b.txt"))
        assertTrue(star.matches("sub/deep/deeper/c.txt"))
        assertFalse(star.matches("sub/a.log"))

        val question = Pathspec.compile("sub/?.txt")
        assertTrue(question.matches("sub/a.txt"))
        assertFalse(question.matches("sub/ab.txt"))
        assertFalse(question.matches("sub/deep/a.txt"))

        // A wildcard that matches a directory selects its whole subtree.
        val directoryGlob = Pathspec.compile("sub/dee*")
        assertTrue(directoryGlob.matches("sub/deep"))
        assertTrue(directoryGlob.matches("sub/deep/deeper/c.txt"))
    }

    @Test
    fun doubleStarAndCharacterClassesFollowPathspecSyntax() {
        val doubleStar = Pathspec.compile("sub/**/*.txt")
        assertTrue(doubleStar.matches("sub/deep/b.txt"))
        assertTrue(doubleStar.matches("sub/deep/deeper/c.txt"))
        assertFalse(doubleStar.matches("sub/a.txt"))

        val anyDepth = Pathspec.compile("**/*.txt")
        // `**/` requires at least one directory component, matching git.
        assertFalse(anyDepth.matches("top.txt"))
        assertTrue(anyDepth.matches("a/b/two.txt"))

        val characterClass = Pathspec.compile("sub/[ab].txt")
        assertTrue(characterClass.matches("sub/a.txt"))
        assertTrue(characterClass.matches("sub/b.txt"))
        assertFalse(characterClass.matches("sub/c.txt"))

        val negated = Pathspec.compile("sub/[!ab].txt")
        assertTrue(negated.matches("sub/c.txt"))
        assertFalse(negated.matches("sub/a.txt"))
    }

    @Test
    fun wildcardPathspecsAlsoMatchTheirExactLiteralPathLikeGit() {
        val paths = listOf("[ab]/file", "a/file", "b/file", "a*b", "axb", "aqb")
        fun selected(pattern: String): List<String> =
            paths.filter { Pathspec.compile(pattern).matches(it) }.sorted()

        assertEquals(listOf("[ab]/file", "a/file", "b/file"), selected("[ab]/file"))
        assertEquals(listOf("a*b", "aqb", "axb"), selected("a*b"))
        assertEquals(listOf("a*b", "aqb", "axb"), selected("a?b"))
        assertEquals(emptyList(), selected("a[b]"))

        // Escaped wildcard characters belong to the literal path only.
        assertEquals(listOf("a*b"), selected("a\\*b"))
        assertEquals("a*b", Pathspec.compile("a\\*b").literalPath)
        assertEquals("a*b", Pathspec.compile("a*b").literalPath)
        assertEquals("[ab]/file", Pathspec.compile("[ab]/file").literalPath)
        assertTrue(Pathspec.compile("a*b").hasWildcard)
        assertFalse(Pathspec.compile("a\\*b").hasWildcard)

        val mixed = Pathspec.compile("a\\*b*")
        assertEquals("a*b*", mixed.literalPath)
        assertTrue(mixed.hasWildcard)
        assertTrue(mixed.matches("a*b"))
        assertTrue(mixed.matches("a*b*"))
        assertFalse(mixed.matches("axb*"))
    }

    @Test
    fun backslashEscapesMetacharacters() {
        val escapedStar = Pathspec.compile("lit\\*.txt")
        assertFalse(escapedStar.hasWildcard)
        assertTrue(escapedStar.matches("lit*.txt"))
        assertFalse(escapedStar.matches("litX.txt"))

        val escapedQuestion = Pathspec.compile("q\\?.txt")
        assertTrue(escapedQuestion.matches("q?.txt"))
        assertFalse(escapedQuestion.matches("qa.txt"))

        val escapedBracket = Pathspec.compile("br\\[x\\].txt")
        assertTrue(escapedBracket.matches("br[x].txt"))

        val escapedBackslash = Pathspec.compile("back\\\\slash.txt")
        assertFalse(escapedBackslash.hasWildcard)
        assertEquals("back\\slash.txt", escapedBackslash.literalPath)
        assertTrue(escapedBackslash.matches("back\\slash.txt"))
        assertFalse(escapedBackslash.matches("back/slash.txt"))
    }

    @Test
    fun escapedLiteralsKeepMetacharactersInDirectoryNames() {
        for (directory in listOf("[ab]", "a*b", "q?")) {
            val spec = Pathspec.compile(Pathspec.escapeLiteral(directory) + "/file")
            assertTrue(spec.matches("$directory/file"), "literal $directory")
            assertFalse(spec.hasWildcard, "escaped $directory must be literal")
            assertEquals("$directory/file", spec.literalPath)
        }
        // Sibling paths that the unescaped directory name would select.
        assertFalse(Pathspec.compile(Pathspec.escapeLiteral("[ab]") + "/file").matches("a/file"))
        assertFalse(Pathspec.compile(Pathspec.escapeLiteral("a*b") + "/file").matches("ab/file"))
        assertFalse(Pathspec.compile(Pathspec.escapeLiteral("q?") + "/file").matches("qq/file"))
        // Only the prefix is escaped; the user-supplied part stays a pattern.
        val mixed = Pathspec.compile(Pathspec.escapeLiteral("[ab]") + "/*.txt")
        assertTrue(mixed.hasWildcard)
        assertTrue(mixed.matches("[ab]/a.txt"))
        assertFalse(mixed.matches("a/a.txt"))
    }

    @Test
    fun emptyOrDotSelectEverythingAndUnionIsAnyMatch() {
        assertTrue(Pathspec.compile(".").matchesEverything)
        assertTrue(Pathspec.compile(".").matches("anything/at/all"))
        assertTrue(Pathspec.compile("").matchesEverything)

        val specs = listOf(Pathspec.compile("a.txt"), Pathspec.compile("b/*.txt"))
        assertTrue(Pathspec.matchesAny("a.txt", specs))
        assertTrue(Pathspec.matchesAny("b/c.txt", specs))
        assertFalse(Pathspec.matchesAny("c.txt", specs))
    }

    @Test
    fun normalizationResolvesDotDotWithoutLeavingTheRoot() {
        assertEquals("a/b", Pathspec.normalize("./a/./b"))
        assertEquals("b", Pathspec.normalize("a/../b"))
        assertEquals("", Pathspec.normalize("."))
        assertEquals("a.c", Pathspec.normalize("a.c"))
        // Escapes are pathspec syntax and must survive normalization.
        assertEquals("lit\\*.txt", Pathspec.normalize("lit\\*.txt"))

        assertFailsWith<IllegalArgumentException> {
            Pathspec.normalize("../outside")
        }
        assertFailsWith<IllegalArgumentException> {
            Pathspec.normalize("/absolute")
        }
        assertFailsWith<IllegalArgumentException> {
            Pathspec.normalize("a/../../outside")
        }
        assertEquals("a*", Pathspec.compile("a*").literalPath)
    }
}
