package org.kgit.core.worktree

import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IgnoreRulesTest {
    private class Fixture {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val rules = IgnoreRules(gitDir, workTree)

        fun gitignore(text: String, directory: String = "") {
            workTree.write(
                if (directory.isEmpty()) ".gitignore" else "$directory/.gitignore",
                text.encodeToByteArray()
            )
        }

        fun exclude(text: String) {
            gitDir.write("info/exclude", text.encodeToByteArray())
        }
    }

    private fun fixture(block: Fixture.() -> Unit = {}): Fixture =
        Fixture().also(block)

    @Test
    fun basenamePatternsMatchAtAnyDepthAndNegationWinsWhenLast() {
        val f = fixture {
            gitignore(
                """
                *.log
                !keep.log
                """.trimIndent()
            )
        }
        assertTrue(f.rules.isIgnored("a.log", false))
        assertTrue(f.rules.isIgnored("dir/a.log", false))
        assertFalse(f.rules.isIgnored("keep.log", false))
        assertFalse(f.rules.isIgnored("dir/keep.log", false))
        assertFalse(f.rules.isIgnored("log.txt", false))
    }

    @Test
    fun lastMatchingPatternWinsWithinAFile() {
        val f = fixture {
            gitignore(
                """
                !keep.log
                keep.log
                """.trimIndent()
            )
        }
        assertTrue(f.rules.isIgnored("keep.log", false))
    }

    @Test
    fun directoryOnlyPatternsDoNotMatchFiles() {
        val f = fixture { gitignore("build/\n") }
        assertTrue(f.rules.isIgnored("build", true))
        assertTrue(f.rules.isIgnored("sub/build", true))
        assertFalse(f.rules.isIgnored("build", false))
        assertTrue(f.rules.isIgnored("build/output.bin", false))
    }

    @Test
    fun leadingSlashAnchorsToTheGitignoreDirectory() {
        val root = fixture { gitignore("/root-only.txt\n") }
        assertTrue(root.rules.isIgnored("root-only.txt", false))
        assertFalse(root.rules.isIgnored("sub/root-only.txt", false))

        val nested = fixture {
            gitignore("/only.txt\n", directory = "sub")
        }
        assertTrue(nested.rules.isIgnored("sub/only.txt", false))
        assertFalse(nested.rules.isIgnored("sub/deep/only.txt", false))
        assertFalse(nested.rules.isIgnored("only.txt", false))
    }

    @Test
    fun patternsContainingSlashAreRelativeToTheGitignoreDirectory() {
        val f = fixture { gitignore("doc/*.txt\n") }
        assertTrue(f.rules.isIgnored("doc/a.txt", false))
        assertFalse(f.rules.isIgnored("doc/sub/a.txt", false))
        assertFalse(f.rules.isIgnored("other/doc/a.txt", false))
    }

    @Test
    fun doubleStarFormsMatchZeroOrMoreDirectories() {
        val f = fixture {
            gitignore(
                """
                a/**/b
                **/anywhere
                c/**
                """.trimIndent()
            )
        }
        assertTrue(f.rules.isIgnored("a/b", false))
        assertTrue(f.rules.isIgnored("a/x/b", false))
        assertTrue(f.rules.isIgnored("a/x/y/b", false))
        assertFalse(f.rules.isIgnored("a/x/c", false))

        assertTrue(f.rules.isIgnored("anywhere", false))
        assertTrue(f.rules.isIgnored("x/anywhere", false))
        assertFalse(f.rules.isIgnored("x/anywhere.txt", false))

        assertTrue(f.rules.isIgnored("c/one", false))
        assertTrue(f.rules.isIgnored("c/one/two", false))
        assertFalse(f.rules.isIgnored("c", true))
    }

    @Test
    fun wildcardsEscapesAndCharacterClassesFollowGitRules() {
        val f = fixture {
            gitignore(
                """
                file?.txt
                [ab].md
                [!c].markdown
                \#hash.txt
                \!bang.txt
                trailing\ 
                space.txt
                """.trimIndent()
            )
        }
        assertTrue(f.rules.isIgnored("file1.txt", false))
        assertTrue(f.rules.isIgnored("deep/file2.txt", false))
        assertFalse(f.rules.isIgnored("file12.txt", false))

        assertTrue(f.rules.isIgnored("a.md", false))
        assertTrue(f.rules.isIgnored("b.md", false))
        assertFalse(f.rules.isIgnored("c.md", false))

        assertTrue(f.rules.isIgnored("a.markdown", false))
        assertFalse(f.rules.isIgnored("c.markdown", false))

        assertTrue(f.rules.isIgnored("#hash.txt", false))
        assertTrue(f.rules.isIgnored("!bang.txt", false))
        assertTrue(f.rules.isIgnored("trailing ", false))
        assertTrue(f.rules.isIgnored("space.txt", false))
    }

    @Test
    fun deeperGitignoreTakesPrecedenceOverAncestors() {
        val f = fixture {
            gitignore("*.log\n")
            gitignore("!keep.log\n", directory = "sub")
        }
        assertTrue(f.rules.isIgnored("root.log", false))
        assertTrue(f.rules.isIgnored("sub/other.log", false))
        assertFalse(f.rules.isIgnored("sub/keep.log", false))
        assertTrue(f.rules.isIgnored("keep.log", false), "the nested rule only covers sub")
    }

    @Test
    fun deeperGitignoreCanReIgnoreAPreviouslyNegatedName() {
        val f = fixture {
            gitignore("!temp.txt\n")
            gitignore("temp.txt\n", directory = "sub")
        }
        assertFalse(f.rules.isIgnored("temp.txt", false))
        assertTrue(f.rules.isIgnored("sub/temp.txt", false))
    }

    @Test
    fun aNegationCannotReincludeBelowAnExcludedDirectory() {
        val f = fixture {
            gitignore(
                """
                ignored/
                !ignored/keep.txt
                """.trimIndent()
            )
        }
        assertTrue(f.rules.isIgnored("ignored", true))
        assertTrue(f.rules.isIgnored("ignored/keep.txt", false))
    }

    @Test
    fun infoExcludeHasRootScopeAndLowerPrecedenceThanGitignore() {
        val f = fixture {
            exclude(
                """
                *.tmp
                /root-only.txt
                """.trimIndent()
            )
            gitignore("!keep.tmp\n")
        }
        assertTrue(f.rules.isIgnored("a.tmp", false))
        assertTrue(f.rules.isIgnored("sub/b.tmp", false))
        assertFalse(f.rules.isIgnored("keep.tmp", false))
        assertTrue(f.rules.isIgnored("root-only.txt", false))
        assertFalse(f.rules.isIgnored("sub/root-only.txt", false))
    }

    @Test
    fun reloadPicksUpChangedFiles() {
        val f = fixture { gitignore("") }
        assertFalse(f.rules.isIgnored("a.log", false))
        f.gitignore("*.log\n")
        assertFalse(f.rules.isIgnored("a.log", false), "patterns are cached")
        f.rules.reload()
        assertTrue(f.rules.isIgnored("a.log", false))
    }

    @Test
    fun symlinkedGitignoreIsNotFollowed() {
        val f = fixture {
            workTree.write("real-ignore", "*.log\n".encodeToByteArray())
            workTree.writeSymbolicLink(".gitignore", "real-ignore")
        }
        assertFalse(f.rules.isIgnored("a.log", false))
    }

    @Test
    fun invalidPathsAreRejectedRatherThanNormalizedOutsideTheTree() {
        val f = fixture()
        assertFailsWith<IllegalArgumentException> {
            f.rules.isIgnored("../outside", false)
        }
        assertFailsWith<IllegalArgumentException> {
            f.rules.isIgnored("/absolute", false)
        }
    }
}
