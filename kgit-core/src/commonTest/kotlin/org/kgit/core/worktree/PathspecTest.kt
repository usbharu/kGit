package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class PathspecTest {
    @Test
    fun literalPathsSelectThemselvesAndTheirSubtrees() {
        val file = runUnderTest { Pathspec.compile("sub/a.txt") }
        assertTrue(runUnderTest { file.matches("sub/a.txt") })
        assertFalse(runUnderTest { file.matches("sub/a.txt.bak") })
        assertFalse(runUnderTest { file.matches("other/sub/a.txt") })

        val directory = runUnderTest { Pathspec.compile("sub") }
        assertTrue(runUnderTest { directory.matches("sub") })
        assertTrue(runUnderTest { directory.matches("sub/deep/b.txt") })
        assertFalse(runUnderTest { directory.matches("submarine/x") })

        assertFalse(runUnderTest { file.hasWildcard })
        assertEquals("sub/a.txt", runUnderTest { file.literalPath })
    }

    @Test
    fun starMatchesSlashesButQuestionMarkDoesNot() {
        val star = runUnderTest { Pathspec.compile("sub/*.txt") }
        assertTrue(runUnderTest { star.matches("sub/a.txt") })
        // Git pathspec `*` is not gitignore's `*`: it crosses `/`.
        assertTrue(runUnderTest { star.matches("sub/deep/b.txt") })
        assertTrue(runUnderTest { star.matches("sub/deep/deeper/c.txt") })
        assertFalse(runUnderTest { star.matches("sub/a.log") })

        val question = runUnderTest { Pathspec.compile("sub/?.txt") }
        assertTrue(runUnderTest { question.matches("sub/a.txt") })
        assertFalse(runUnderTest { question.matches("sub/ab.txt") })
        assertFalse(runUnderTest { question.matches("sub/deep/a.txt") })

        // A wildcard that matches a directory selects its whole subtree.
        val directoryGlob = runUnderTest { Pathspec.compile("sub/dee*") }
        assertTrue(runUnderTest { directoryGlob.matches("sub/deep") })
        assertTrue(runUnderTest { directoryGlob.matches("sub/deep/deeper/c.txt") })
    }

    @Test
    fun doubleStarAndCharacterClassesFollowPathspecSyntax() {
        val doubleStar = runUnderTest { Pathspec.compile("sub/**/*.txt") }
        assertTrue(runUnderTest { doubleStar.matches("sub/deep/b.txt") })
        assertTrue(runUnderTest { doubleStar.matches("sub/deep/deeper/c.txt") })
        assertFalse(runUnderTest { doubleStar.matches("sub/a.txt") })

        val anyDepth = runUnderTest { Pathspec.compile("**/*.txt") }
        // `**/` requires at least one directory component, matching git.
        assertFalse(runUnderTest { anyDepth.matches("top.txt") })
        assertTrue(runUnderTest { anyDepth.matches("a/b/two.txt") })

        val characterClass = runUnderTest { Pathspec.compile("sub/[ab].txt") }
        assertTrue(runUnderTest { characterClass.matches("sub/a.txt") })
        assertTrue(runUnderTest { characterClass.matches("sub/b.txt") })
        assertFalse(runUnderTest { characterClass.matches("sub/c.txt") })

        val negated = runUnderTest { Pathspec.compile("sub/[!ab].txt") }
        assertTrue(runUnderTest { negated.matches("sub/c.txt") })
        assertFalse(runUnderTest { negated.matches("sub/a.txt") })
    }

    @Test
    fun wildcardPathspecsAlsoMatchTheirExactLiteralPathLikeGit() {
        val paths = listOf("[ab]/file", "a/file", "b/file", "a*b", "axb", "aqb")
        fun selected(pattern: String): List<String> =
            paths.filter { runUnderTest { Pathspec.compile(pattern).matches(it) } }.sorted()

        assertEquals(listOf("[ab]/file", "a/file", "b/file"), selected("[ab]/file"))
        assertEquals(listOf("a*b", "aqb", "axb"), selected("a*b"))
        assertEquals(listOf("a*b", "aqb", "axb"), selected("a?b"))
        assertEquals(emptyList(), selected("a[b]"))

        // Escaped wildcard characters belong to the literal path only.
        assertEquals(listOf("a*b"), selected("a\\*b"))
        assertEquals("a*b", runUnderTest { Pathspec.compile("a\\*b").literalPath })
        assertEquals("a*b", runUnderTest { Pathspec.compile("a*b").literalPath })
        assertEquals("[ab]/file", runUnderTest { Pathspec.compile("[ab]/file").literalPath })
        assertTrue(runUnderTest { Pathspec.compile("a*b").hasWildcard })
        assertFalse(runUnderTest { Pathspec.compile("a\\*b").hasWildcard })

        val mixed = runUnderTest { Pathspec.compile("a\\*b*") }
        assertEquals("a*b*", runUnderTest { mixed.literalPath })
        assertTrue(runUnderTest { mixed.hasWildcard })
        assertTrue(runUnderTest { mixed.matches("a*b") })
        assertTrue(runUnderTest { mixed.matches("a*b*") })
        assertFalse(runUnderTest { mixed.matches("axb*") })
    }

    @Test
    fun backslashEscapesMetacharacters() {
        val escapedStar = runUnderTest { Pathspec.compile("lit\\*.txt") }
        assertFalse(runUnderTest { escapedStar.hasWildcard })
        assertTrue(runUnderTest { escapedStar.matches("lit*.txt") })
        assertFalse(runUnderTest { escapedStar.matches("litX.txt") })

        val escapedQuestion = runUnderTest { Pathspec.compile("q\\?.txt") }
        assertTrue(runUnderTest { escapedQuestion.matches("q?.txt") })
        assertFalse(runUnderTest { escapedQuestion.matches("qa.txt") })

        val escapedBracket = runUnderTest { Pathspec.compile("br\\[x\\].txt") }
        assertTrue(runUnderTest { escapedBracket.matches("br[x].txt") })

        val escapedBackslash = runUnderTest { Pathspec.compile("back\\\\slash.txt") }
        assertFalse(runUnderTest { escapedBackslash.hasWildcard })
        assertEquals("back\\slash.txt", runUnderTest { escapedBackslash.literalPath })
        assertTrue(runUnderTest { escapedBackslash.matches("back\\slash.txt") })
        assertFalse(runUnderTest { escapedBackslash.matches("back/slash.txt") })
    }

    @Test
    fun escapedLiteralsKeepMetacharactersInDirectoryNames() {
        for (directory in listOf("[ab]", "a*b", "q?")) {
            val spec = runUnderTest {
                Pathspec.compile(Pathspec.escapeLiteral(directory) + "/file")
            }
            assertTrue(runUnderTest { spec.matches("$directory/file") }, "literal $directory")
            assertFalse(
                runUnderTest { spec.hasWildcard },
                "escaped $directory must be literal"
            )
            assertEquals("$directory/file", runUnderTest { spec.literalPath })
        }
        // Sibling paths that the unescaped directory name would select.
        assertFalse(
            runUnderTest {
                Pathspec.compile(Pathspec.escapeLiteral("[ab]") + "/file").matches("a/file")
            }
        )
        assertFalse(
            runUnderTest {
                Pathspec.compile(Pathspec.escapeLiteral("a*b") + "/file").matches("ab/file")
            }
        )
        assertFalse(
            runUnderTest {
                Pathspec.compile(Pathspec.escapeLiteral("q?") + "/file").matches("qq/file")
            }
        )
        // Only the prefix is escaped; the user-supplied part stays a pattern.
        val mixed = runUnderTest { Pathspec.compile(Pathspec.escapeLiteral("[ab]") + "/*.txt") }
        assertTrue(runUnderTest { mixed.hasWildcard })
        assertTrue(runUnderTest { mixed.matches("[ab]/a.txt") })
        assertFalse(runUnderTest { mixed.matches("a/a.txt") })
    }

    @Test
    fun dotSelectsEverythingButAnEmptyPathspecDoesNot() {
        assertTrue(runUnderTest { Pathspec.compile(".").matchesEverything })
        assertTrue(runUnderTest { Pathspec.compile(".").matches("anything/at/all") })
        assertFalse(runUnderTest { Pathspec.compile("").matchesEverything })
        assertFalse(runUnderTest { Pathspec.compile("").matches("anything/at/all") })
        assertFalse(runUnderTest { Pathspec.compile("").matches("") })

        val specs = listOf(
            runUnderTest { Pathspec.compile("a.txt") },
            runUnderTest { Pathspec.compile("b/*.txt") }
        )
        assertTrue(runUnderTest { Pathspec.matchesAny("a.txt", specs) })
        assertTrue(runUnderTest { Pathspec.matchesAny("b/c.txt", specs) })
        assertFalse(runUnderTest { Pathspec.matchesAny("c.txt", specs) })
    }

    @Test
    fun trailingSlashSelectsDirectoryContentsOnly() {
        val literal = runUnderTest { Pathspec.compile("f/") }
        assertTrue(runUnderTest { literal.directoryOnly })
        assertFalse(runUnderTest { literal.matches("f") })
        assertTrue(runUnderTest { literal.matches("f/a.txt") })
        assertTrue(runUnderTest { literal.matches("f/deep/a.txt") })

        // Git does not expand a trailing-slash wildcard against directory
        // prefixes: `d*/` selects nothing, while `d1/` is literal.
        val wildcard = runUnderTest { Pathspec.compile("d*/") }
        assertFalse(runUnderTest { wildcard.matches("d1/a.txt") })
        assertFalse(runUnderTest { wildcard.matches("deep/x/y.txt") })
        assertFalse(runUnderTest { wildcard.matches("d1") })
        assertFalse(runUnderTest { wildcard.matches("other/d1/a.txt") })
        assertTrue(runUnderTest { Pathspec.compile("d1/").matches("d1/a.txt") })
        assertFalse(runUnderTest { Pathspec.compile("d1/f/").matches("d1/f") })
        assertTrue(runUnderTest { Pathspec.compile("d1/f/").matches("d1/f/a.txt") })
    }

    @Test
    fun wildcardPathspecsUseByteOrientedGitClasses() {
        assertTrue(runUnderTest { Pathspec.compile("f[[:digit:]]").matches("f1") })
        assertFalse(runUnderTest { Pathspec.compile("f[[:digit:]]").matches("fa") })
        assertTrue(runUnderTest { Pathspec.compile("f[a&&b]").matches("f&") })
        assertFalse(runUnderTest { Pathspec.compile("f[a&&b]").matches("fc") })

        // Git matches pathspec wildcards against bytes too.
        assertFalse(runUnderTest { Pathspec.compile("?").matches("é") })
        assertTrue(runUnderTest { Pathspec.compile("??").matches("é") })
    }

    @Test
    fun wildcardPathspecsDoNotSelectAncestorDirectories() {
        // `*` crosses `/`, so a file name that ends in .txt still matches, but
        // a directory component named `d.txt` must not select unrelated files
        // below it.
        val text = runUnderTest { Pathspec.compile("*.txt") }
        assertTrue(runUnderTest { text.matches("a.txt") })
        assertTrue(runUnderTest { text.matches("dir/a.txt") })
        assertFalse(runUnderTest { text.matches("d.txt/a.md") })

        assertFalse(runUnderTest { Pathspec.compile("sub/dee?").matches("sub/deep/a.txt") })
    }

    @Test
    fun backslashPatternsMatchRawPrefixAndExactUnescapedPath() {
        val single = runUnderTest { Pathspec.compile("back\\slash.txt") }
        // Git compares the raw spelling as a literal prefix and the unescaped
        // spelling as an exact path.
        assertTrue(runUnderTest { single.matches("back\\slash.txt") })
        assertTrue(runUnderTest { single.matches("backslash.txt") })
        assertFalse(runUnderTest { single.matches("backslash.txt/child") })

        val escaped = runUnderTest { Pathspec.compile("back\\\\slash.txt") }
        assertTrue(runUnderTest { escaped.matches("back\\slash.txt") })
        assertFalse(runUnderTest { escaped.matches("backslash.txt") })

        // An escaped metacharacter is literal in both spellings.
        val star = runUnderTest { Pathspec.compile("a\\*b") }
        assertTrue(runUnderTest { star.matches("a*b") })
        assertTrue(runUnderTest { star.matches("a\\*b") })
        assertFalse(runUnderTest { star.matches("axxb") })
    }

    @Test
    fun wildcardEscapesUseGitSpelling() {
        val ordinary = runUnderTest { Pathspec.compile("x\\z*") }
        assertTrue(runUnderTest { ordinary.matches("xz1") })
        assertFalse(runUnderTest { ordinary.matches("x\\z1") })

        val literalStar = runUnderTest { Pathspec.compile("x\\\\z*") }
        assertTrue(runUnderTest { literalStar.matches("x\\z1") })
        assertFalse(runUnderTest { literalStar.matches("xz1") })

        // `*` is an active wildcard and crosses `/`.
        val active = runUnderTest { Pathspec.compile("a*b") }
        assertTrue(runUnderTest { active.matches("ab") })
        assertTrue(runUnderTest { active.matches("a\\b") })
        assertTrue(runUnderTest { active.matches("a/x/b") })
    }

    @Test
    fun directoryOnlyPatternsAreLiteralPrefixes() {
        assertTrue(runUnderTest { Pathspec.compile("d1/").matches("d1/x") })
        assertFalse(runUnderTest { Pathspec.compile("d1/").matches("d10/x") })

        // A wildcard character in a directory name is matched literally when
        // the pathspec ends in `/`; it is not expanded as a glob.
        assertTrue(runUnderTest { Pathspec.compile("d*/").matches("d*/x") })
        assertFalse(runUnderTest { Pathspec.compile("d*/").matches("d1/x") })
        assertTrue(runUnderTest { Pathspec.compile("d\\*/").matches("d\\*/x") })
        assertFalse(runUnderTest { Pathspec.compile("d\\*/").matches("d*/x") })
    }

    @Test
    fun normalizationResolvesDotDotWithoutLeavingTheRoot() {
        assertEquals("a/b", runUnderTest { Pathspec.normalize("./a/./b") })
        assertEquals("b", runUnderTest { Pathspec.normalize("a/../b") })
        assertEquals(".", runUnderTest { Pathspec.normalize(".") })
        assertEquals(".", runUnderTest { Pathspec.normalize("a/..") })
        assertEquals("", runUnderTest { Pathspec.normalize("") })
        assertEquals("a.c", runUnderTest { Pathspec.normalize("a.c") })
        // Escapes are pathspec syntax and must survive normalization.
        assertEquals("lit\\*.txt", runUnderTest { Pathspec.normalize("lit\\*.txt") })
        // A trailing slash means directory-only and must survive too.
        assertEquals("f/", runUnderTest { Pathspec.normalize("f/") })
        assertEquals("f/", runUnderTest { Pathspec.normalize("./f//") })
        assertEquals("f/", runUnderTest { Pathspec.normalize("a/../f/") })

        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Pathspec.normalize("../outside") }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Pathspec.normalize("/absolute") }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Pathspec.normalize("a/../../outside") }
        }
        assertEquals("a*", runUnderTest { Pathspec.compile("a*").literalPath })
    }
}
