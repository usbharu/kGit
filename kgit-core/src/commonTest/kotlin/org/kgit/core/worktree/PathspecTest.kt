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
    fun dotSelectsEverythingButAnEmptyPathspecDoesNot() {
        assertTrue(Pathspec.compile(".").matchesEverything)
        assertTrue(Pathspec.compile(".").matches("anything/at/all"))
        assertFalse(Pathspec.compile("").matchesEverything)
        assertFalse(Pathspec.compile("").matches("anything/at/all"))
        assertFalse(Pathspec.compile("").matches(""))

        val specs = listOf(Pathspec.compile("a.txt"), Pathspec.compile("b/*.txt"))
        assertTrue(Pathspec.matchesAny("a.txt", specs))
        assertTrue(Pathspec.matchesAny("b/c.txt", specs))
        assertFalse(Pathspec.matchesAny("c.txt", specs))
    }

    @Test
    fun trailingSlashSelectsDirectoryContentsOnly() {
        val literal = Pathspec.compile("f/")
        assertTrue(literal.directoryOnly)
        assertFalse(literal.matches("f"))
        assertTrue(literal.matches("f/a.txt"))
        assertTrue(literal.matches("f/deep/a.txt"))

        // Git does not expand a trailing-slash wildcard against directory
        // prefixes: `d*/` selects nothing, while `d1/` is literal.
        val wildcard = Pathspec.compile("d*/")
        assertFalse(wildcard.matches("d1/a.txt"))
        assertFalse(wildcard.matches("deep/x/y.txt"))
        assertFalse(wildcard.matches("d1"))
        assertFalse(wildcard.matches("other/d1/a.txt"))
        assertTrue(Pathspec.compile("d1/").matches("d1/a.txt"))
        assertFalse(Pathspec.compile("d1/f/").matches("d1/f"))
        assertTrue(Pathspec.compile("d1/f/").matches("d1/f/a.txt"))
    }

    @Test
    fun wildcardPathspecsUseByteOrientedGitClasses() {
        assertTrue(Pathspec.compile("f[[:digit:]]").matches("f1"))
        assertFalse(Pathspec.compile("f[[:digit:]]").matches("fa"))
        assertTrue(Pathspec.compile("f[a&&b]").matches("f&"))
        assertFalse(Pathspec.compile("f[a&&b]").matches("fc"))

        // Git matches pathspec wildcards against bytes too.
        assertFalse(Pathspec.compile("?").matches("é"))
        assertTrue(Pathspec.compile("??").matches("é"))
    }

    @Test
    fun wildcardPathspecsDoNotSelectAncestorDirectories() {
        // `*` crosses `/`, so a file name that ends in .txt still matches, but
        // a directory component named `d.txt` must not select unrelated files
        // below it.
        val text = Pathspec.compile("*.txt")
        assertTrue(text.matches("a.txt"))
        assertTrue(text.matches("dir/a.txt"))
        assertFalse(text.matches("d.txt/a.md"))

        assertFalse(Pathspec.compile("sub/dee?").matches("sub/deep/a.txt"))
    }

    @Test
    fun backslashPatternsMatchRawPrefixAndExactUnescapedPath() {
        val single = Pathspec.compile("back\\slash.txt")
        // Git compares the raw spelling as a literal prefix and the unescaped
        // spelling as an exact path.
        assertTrue(single.matches("back\\slash.txt"))
        assertTrue(single.matches("backslash.txt"))
        assertFalse(single.matches("backslash.txt/child"))

        val escaped = Pathspec.compile("back\\\\slash.txt")
        assertTrue(escaped.matches("back\\slash.txt"))
        assertFalse(escaped.matches("backslash.txt"))

        // An escaped metacharacter is literal in both spellings.
        val star = Pathspec.compile("a\\*b")
        assertTrue(star.matches("a*b"))
        assertTrue(star.matches("a\\*b"))
        assertFalse(star.matches("axxb"))
    }

    @Test
    fun wildcardEscapesUseGitSpelling() {
        val ordinary = Pathspec.compile("x\\z*")
        assertTrue(ordinary.matches("xz1"))
        assertFalse(ordinary.matches("x\\z1"))

        val literalStar = Pathspec.compile("x\\\\z*")
        assertTrue(literalStar.matches("x\\z1"))
        assertFalse(literalStar.matches("xz1"))

        // `*` is an active wildcard and crosses `/`.
        val active = Pathspec.compile("a*b")
        assertTrue(active.matches("ab"))
        assertTrue(active.matches("a\\b"))
        assertTrue(active.matches("a/x/b"))
    }

    @Test
    fun directoryOnlyPatternsAreLiteralPrefixes() {
        assertTrue(Pathspec.compile("d1/").matches("d1/x"))
        assertFalse(Pathspec.compile("d1/").matches("d10/x"))

        // A wildcard character in a directory name is matched literally when
        // the pathspec ends in `/`; it is not expanded as a glob.
        assertTrue(Pathspec.compile("d*/").matches("d*/x"))
        assertFalse(Pathspec.compile("d*/").matches("d1/x"))
        assertTrue(Pathspec.compile("d\\*/").matches("d\\*/x"))
        assertFalse(Pathspec.compile("d\\*/").matches("d*/x"))
    }

    @Test
    fun normalizationResolvesDotDotWithoutLeavingTheRoot() {
        assertEquals("a/b", Pathspec.normalize("./a/./b"))
        assertEquals("b", Pathspec.normalize("a/../b"))
        assertEquals(".", Pathspec.normalize("."))
        assertEquals(".", Pathspec.normalize("a/.."))
        assertEquals("", Pathspec.normalize(""))
        assertEquals("a.c", Pathspec.normalize("a.c"))
        // Escapes are pathspec syntax and must survive normalization.
        assertEquals("lit\\*.txt", Pathspec.normalize("lit\\*.txt"))
        // A trailing slash means directory-only and must survive too.
        assertEquals("f/", Pathspec.normalize("f/"))
        assertEquals("f/", Pathspec.normalize("./f//"))
        assertEquals("f/", Pathspec.normalize("a/../f/"))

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
