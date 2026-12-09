package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.repo.GitConfig
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class IgnoreRulesTest {
    private class Fixture(
        val config: GitConfig = GitConfig(),
        homeDirectory: String? = null,
        xdgConfigHome: String? = null,
        ignoreCase: Boolean = false,
        val externalFileReader: ((String) -> ByteArray?)? = null
    ) {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val rules = IgnoreRules(
            gitDir,
            workTree,
            config,
            externalFileReader,
            homeDirectory,
            xdgConfigHome,
            ignoreCase = ignoreCase
        )

        fun gitignore(text: String, directory: String = "") {
            workTree.write(
                if (directory.isEmpty()) ".gitignore" else "$directory/.gitignore",
                text.encodeToByteArray()
            )
        }

        fun exclude(text: String) {
            gitDir.write("info/exclude", text.encodeToByteArray())
        }

        fun ignored(path: String, directory: Boolean): Boolean =
            runUnderTest { rules.isIgnored(path, directory) }
    }

    private fun fixture(
        ignoreCase: Boolean = false,
        block: Fixture.() -> Unit = {}
    ): Fixture = Fixture(ignoreCase = ignoreCase).also(block)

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
        assertTrue(f.ignored("a.log", false))
        assertTrue(f.ignored("dir/a.log", false))
        assertFalse(f.ignored("keep.log", false))
        assertFalse(f.ignored("dir/keep.log", false))
        assertFalse(f.ignored("log.txt", false))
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
        assertTrue(f.ignored("keep.log", false))
    }

    @Test
    fun directoryOnlyPatternsDoNotMatchFiles() {
        val f = fixture { gitignore("build/\n") }
        assertTrue(f.ignored("build", true))
        assertTrue(f.ignored("sub/build", true))
        assertFalse(f.ignored("build", false))
        assertTrue(f.ignored("build/output.bin", false))
    }

    @Test
    fun leadingSlashAnchorsToTheGitignoreDirectory() {
        val root = fixture { gitignore("/root-only.txt\n") }
        assertTrue(root.ignored("root-only.txt", false))
        assertFalse(root.ignored("sub/root-only.txt", false))

        val nested = fixture {
            gitignore("/only.txt\n", directory = "sub")
        }
        assertTrue(nested.ignored("sub/only.txt", false))
        assertFalse(nested.ignored("sub/deep/only.txt", false))
        assertFalse(nested.ignored("only.txt", false))
    }

    @Test
    fun patternsContainingSlashAreRelativeToTheGitignoreDirectory() {
        val f = fixture { gitignore("doc/*.txt\n") }
        assertTrue(f.ignored("doc/a.txt", false))
        assertFalse(f.ignored("doc/sub/a.txt", false))
        assertFalse(f.ignored("other/doc/a.txt", false))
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
        assertTrue(f.ignored("a/b", false))
        assertTrue(f.ignored("a/x/b", false))
        assertTrue(f.ignored("a/x/y/b", false))
        assertFalse(f.ignored("a/x/c", false))

        assertTrue(f.ignored("anywhere", false))
        assertTrue(f.ignored("x/anywhere", false))
        assertFalse(f.ignored("x/anywhere.txt", false))

        assertTrue(f.ignored("c/one", false))
        assertTrue(f.ignored("c/one/two", false))
        assertFalse(f.ignored("c", true))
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
        assertTrue(f.ignored("file1.txt", false))
        assertTrue(f.ignored("deep/file2.txt", false))
        assertFalse(f.ignored("file12.txt", false))

        assertTrue(f.ignored("a.md", false))
        assertTrue(f.ignored("b.md", false))
        assertFalse(f.ignored("c.md", false))

        assertTrue(f.ignored("a.markdown", false))
        assertFalse(f.ignored("c.markdown", false))

        assertTrue(f.ignored("#hash.txt", false))
        assertTrue(f.ignored("!bang.txt", false))
        assertTrue(f.ignored("trailing ", false))
        assertTrue(f.ignored("space.txt", false))
    }

    @Test
    fun deeperGitignoreTakesPrecedenceOverAncestors() {
        val f = fixture {
            gitignore("*.log\n")
            gitignore("!keep.log\n", directory = "sub")
        }
        assertTrue(f.ignored("root.log", false))
        assertTrue(f.ignored("sub/other.log", false))
        assertFalse(f.ignored("sub/keep.log", false))
        assertTrue(f.ignored("keep.log", false), "the nested rule only covers sub")
    }

    @Test
    fun deeperGitignoreCanReIgnoreAPreviouslyNegatedName() {
        val f = fixture {
            gitignore("!temp.txt\n")
            gitignore("temp.txt\n", directory = "sub")
        }
        assertFalse(f.ignored("temp.txt", false))
        assertTrue(f.ignored("sub/temp.txt", false))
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
        assertTrue(f.ignored("ignored", true))
        assertTrue(f.ignored("ignored/keep.txt", false))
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
        assertTrue(f.ignored("a.tmp", false))
        assertTrue(f.ignored("sub/b.tmp", false))
        assertFalse(f.ignored("keep.tmp", false))
        assertTrue(f.ignored("root-only.txt", false))
        assertFalse(f.ignored("sub/root-only.txt", false))
    }

    @Test
    fun coreExcludesFileIsRelativeToTheWorktreeAndLowestPrecedence() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", ".globalignore")
        val f = Fixture(config)
        f.workTree.write(".globalignore", "*.dat\n".encodeToByteArray())
        f.exclude("!middle.dat\n")
        f.gitignore("!top.dat\n")

        assertTrue(f.ignored("other.dat", false))
        assertFalse(f.ignored("middle.dat", false), "info/exclude overrides global")
        assertFalse(f.ignored("top.dat", false), ".gitignore overrides info/exclude")
    }

    @Test
    fun coreExcludesFileMayBeAbsoluteThroughTheHostReader() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "/home/alice/.config/git/ignore")
        val f = Fixture(config) { path ->
            if (path == "/home/alice/.config/git/ignore") {
                "*.bak\n".encodeToByteArray()
            } else {
                null
            }
        }
        assertTrue(f.ignored("notes.bak", false))
        assertTrue(f.ignored("sub/notes.bak", false))
        assertFalse(f.ignored("notes.txt", false))
    }

    @Test
    fun homeRelativeCoreExcludesFileIsIgnoredWhenNoHomeIsAvailable() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "~/.config/git/ignore")
        val f = Fixture(config) { error("the host reader must not be called without a home") }
        assertFalse(f.ignored("notes.bak", false))
    }

    @Test
    fun homeRelativeCoreExcludesFileExpandsThroughTheInjectedHome() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "~/.config/git/ignore")
        val f = Fixture(
            config,
            externalFileReader = { path ->
                if (path == "/home/alice/.config/git/ignore") {
                    "*.bak\n".encodeToByteArray()
                } else {
                    null
                }
            },
            homeDirectory = "/home/alice"
        )
        assertTrue(f.ignored("notes.bak", false))
        assertTrue(f.ignored("sub/notes.bak", false))
        assertFalse(f.ignored("notes.txt", false))
    }

    @Test
    fun namedTildeCoreExcludesFileIsNotResolvedAgainstTheWorktree() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "~alice/.gitignore")
        val f = Fixture(
            config,
            externalFileReader = { path ->
                error("~user must not be passed to the host reader: $path")
            },
            homeDirectory = "/home/alice"
        )
        f.workTree.write("~alice/.gitignore", "*.tmp\n".encodeToByteArray())
        assertFalse(f.ignored("file.tmp", false))
    }

    @Test
    fun bareTildeCoreExcludesFileExpandsToTheHomeDirectory() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "~")
        val f = Fixture(
            config,
            externalFileReader = { path ->
                if (path == "/home/alice") "*.o\n".encodeToByteArray() else null
            },
            homeDirectory = "/home/alice"
        )
        assertTrue(f.ignored("object.o", false))
        assertFalse(f.ignored("object.obj", false))
    }

    @Test
    fun reloadPicksUpChangedFiles() {
        val f = fixture { gitignore("") }
        assertFalse(f.ignored("a.log", false))
        f.gitignore("*.log\n")
        assertFalse(f.ignored("a.log", false), "patterns are cached")
        runUnderTest { f.rules.reload() }
        assertTrue(f.ignored("a.log", false))
    }

    @Test
    fun symlinkedGitignoreIsNotFollowed() {
        val f = fixture {
            workTree.write("real-ignore", "*.log\n".encodeToByteArray())
            workTree.writeSymbolicLink(".gitignore", "real-ignore")
        }
        assertFalse(f.ignored("a.log", false))
    }

    @Test
    fun trailingWildcardsAreAcceptedWithoutIndexErrors() {
        for ((pattern, path) in listOf(
            "dir/*" to "dir/file",
            "*" to "file",
            "?*" to "ab",
            "[*]" to "*",
            "**" to "deep/file"
        )) {
            val f = fixture { gitignore("$pattern\n") }
            assertTrue(f.ignored(path, false), "pattern=$pattern path=$path")
        }
    }

    @Test
    fun utf8BomAtTheStartOfIgnoreFilesIsIgnored() {
        val f = fixture {
            gitignore("\uFEFF*.log\n")
            exclude("\uFEFF*.tmp\n")
        }
        assertTrue(f.ignored("a.log", false))
        assertTrue(f.ignored("a.tmp", false))
    }

    @Test
    fun utf8BomAtTheStartOfExcludesFileIsIgnored() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "/home/alice/.config/git/ignore")
        val f = Fixture(config) { path ->
            if (path == "/home/alice/.config/git/ignore") {
                "\uFEFF*.bak\n".encodeToByteArray()
            } else {
                null
            }
        }
        assertTrue(f.ignored("notes.bak", false))
    }

    @Test
    fun defaultGlobalIgnoreIsReadWhenCoreExcludesFileIsUnset() {
        val f = Fixture(
            homeDirectory = "/home/alice",
            externalFileReader = { path ->
                if (path == "/home/alice/.config/git/ignore") {
                    "*.log\n!keep.log\n".encodeToByteArray()
                } else {
                    null
                }
            }
        )
        assertTrue(f.ignored("notes.log", false))
        assertTrue(f.ignored("sub/notes.log", false))
        assertFalse(f.ignored("keep.log", false))
        assertFalse(f.ignored("notes.txt", false))
    }

    @Test
    fun xdgConfigHomeSelectsTheDefaultGlobalIgnore() {
        val config = GitConfig().apply { xdgConfigHome = "/custom/xdg" }
        val f = Fixture(
            config,
            homeDirectory = "/home/alice",
            externalFileReader = { path ->
                if (path == "/custom/xdg/git/ignore") {
                    "*.cache\n".encodeToByteArray()
                } else {
                    null
                }
            }
        )
        assertTrue(f.ignored("build.cache", false))
        assertFalse(f.ignored("build.log", false))
    }

    @Test
    fun configuredExcludesFileReplacesTheDefaultGlobalIgnore() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "/home/alice/.gitignore_global")
        val f = Fixture(
            config,
            homeDirectory = "/home/alice",
            externalFileReader = { path ->
                when (path) {
                    "/home/alice/.gitignore_global" -> "*.tmp\n".encodeToByteArray()
                    "/home/alice/.config/git/ignore" -> "*.log\n".encodeToByteArray()
                    else -> null
                }
            }
        )
        assertTrue(f.ignored("notes.tmp", false))
        assertFalse(f.ignored("notes.log", false))
    }

    @Test
    fun invalidPathsAreRejectedRatherThanNormalizedOutsideTheTree() {
        val f = fixture()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.rules.isIgnored("../outside", false) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.rules.isIgnored("/absolute", false) }
        }
    }

    @Test
    fun ignoreCaseMatchesPatternsNegationsAndDirectoryAncestorsRegardlessOfSpelling() {
        val f = fixture(ignoreCase = true) {
            gitignore(
                """
                foo
                build/
                !KEEP.TXT
                """.trimIndent()
            )
        }
        assertTrue(f.ignored("FOO", false))
        assertTrue(f.ignored("dir/Foo", false))
        assertTrue(f.ignored("BUILD/out.bin", false))
        assertFalse(f.ignored("keep.txt", false))
        assertFalse(f.ignored("other.txt", false))
    }

    @Test
    fun ignoreCaseLoadsNestedPatternFilesThroughTheirActualDirectorySpelling() {
        val f = fixture(ignoreCase = true) {
            workTree.mkdirs("SubDir")
            gitignore("*.TMP\n", directory = "SubDir")
        }
        assertTrue(f.ignored("subdir/notes.tmp", false))
        assertTrue(f.ignored("SUBDIR/deep/NOTES.TMP", false))
        assertFalse(f.ignored("subdir/notes.txt", false))
    }

    @Test
    fun withoutIgnoreCasePatternsRemainCaseSensitive() {
        val f = fixture { gitignore("foo\n") }
        assertTrue(f.ignored("foo", false))
        assertFalse(f.ignored("FOO", false))
    }

    @Test
    fun posixCharacterClassesMatchLikeGit() {
        val f = fixture {
            gitignore(
                """
                [[:digit:]]*.tmp
                [![:digit:]]x.txt
                file[[:space:]]name
                [[:alpha:][:digit:]_].bin
                """.trimIndent()
            )
        }
        assertTrue(f.ignored("1.tmp", false))
        assertTrue(f.ignored("42.tmp", false))
        assertFalse(f.ignored("a1.tmp", false))

        assertTrue(f.ignored("ax.txt", false))
        assertFalse(f.ignored("1x.txt", false))

        assertTrue(f.ignored("file name", false))
        assertFalse(f.ignored("fileXname", false))

        assertTrue(f.ignored("_.bin", false))
        assertTrue(f.ignored("7.bin", false))
        assertFalse(f.ignored("-.bin", false))
    }

    @Test
    fun doubleAmpersandIsNotARegularExpressionIntersection() {
        val f = fixture { gitignore("[a&&b].log\n") }
        assertTrue(f.ignored("a.log", false))
        assertTrue(f.ignored("b.log", false))
        assertTrue(f.ignored("&.log", false))
        assertFalse(f.ignored("c.log", false))
    }

    @Test
    fun doubleStarRequiresWholeComponentsInNestedIgnorePatterns() {
        val f = fixture {
            gitignore(
                """
                logs/**/[[:digit:]].log
                a/**b.txt
                """.trimIndent()
            )
        }
        assertTrue(f.ignored("logs/7.log", false))
        assertTrue(f.ignored("logs/x/8.log", false))
        assertTrue(f.ignored("logs/x/y/9.log", false))
        assertFalse(f.ignored("logs/x.log", false))

        assertTrue(f.ignored("a/xxb.txt", false))
        assertFalse(f.ignored("a/x/b.txt", false))
    }
}
