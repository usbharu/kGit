package org.kgit.core.worktree

import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.repo.GitConfig
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    fun coreExcludesFileIsRelativeToTheWorktreeAndLowestPrecedence() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", ".globalignore")
        val f = Fixture(config)
        f.workTree.write(".globalignore", "*.dat\n".encodeToByteArray())
        f.exclude("!middle.dat\n")
        f.gitignore("!top.dat\n")

        assertTrue(f.rules.isIgnored("other.dat", false))
        assertFalse(f.rules.isIgnored("middle.dat", false), "info/exclude overrides global")
        assertFalse(f.rules.isIgnored("top.dat", false), ".gitignore overrides info/exclude")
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
        assertTrue(f.rules.isIgnored("notes.bak", false))
        assertTrue(f.rules.isIgnored("sub/notes.bak", false))
        assertFalse(f.rules.isIgnored("notes.txt", false))
    }

    @Test
    fun homeRelativeCoreExcludesFileIsIgnoredWhenNoHomeIsAvailable() {
        val config = GitConfig()
        config.setString("core", null, "excludesFile", "~/.config/git/ignore")
        val f = Fixture(config) { error("the host reader must not be called without a home") }
        assertFalse(f.rules.isIgnored("notes.bak", false))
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
        assertTrue(f.rules.isIgnored("notes.bak", false))
        assertTrue(f.rules.isIgnored("sub/notes.bak", false))
        assertFalse(f.rules.isIgnored("notes.txt", false))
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
        assertFalse(f.rules.isIgnored("file.tmp", false))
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
        assertTrue(f.rules.isIgnored("object.o", false))
        assertFalse(f.rules.isIgnored("object.obj", false))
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
    fun trailingWildcardsAreAcceptedWithoutIndexErrors() {
        for ((pattern, path) in listOf(
            "dir/*" to "dir/file",
            "*" to "file",
            "?*" to "ab",
            "[*]" to "*",
            "**" to "deep/file"
        )) {
            val f = fixture { gitignore("$pattern\n") }
            assertTrue(f.rules.isIgnored(path, false), "pattern=$pattern path=$path")
        }
    }

    @Test
    fun utf8BomAtTheStartOfIgnoreFilesIsIgnored() {
        val f = fixture {
            gitignore("\uFEFF*.log\n")
            exclude("\uFEFF*.tmp\n")
        }
        assertTrue(f.rules.isIgnored("a.log", false))
        assertTrue(f.rules.isIgnored("a.tmp", false))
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
        assertTrue(f.rules.isIgnored("notes.bak", false))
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
        assertTrue(f.rules.isIgnored("notes.log", false))
        assertTrue(f.rules.isIgnored("sub/notes.log", false))
        assertFalse(f.rules.isIgnored("keep.log", false))
        assertFalse(f.rules.isIgnored("notes.txt", false))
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
        assertTrue(f.rules.isIgnored("build.cache", false))
        assertFalse(f.rules.isIgnored("build.log", false))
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
        assertTrue(f.rules.isIgnored("notes.tmp", false))
        assertFalse(f.rules.isIgnored("notes.log", false))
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
        assertTrue(f.rules.isIgnored("FOO", false))
        assertTrue(f.rules.isIgnored("dir/Foo", false))
        assertTrue(f.rules.isIgnored("BUILD/out.bin", false))
        assertFalse(f.rules.isIgnored("keep.txt", false))
        assertFalse(f.rules.isIgnored("other.txt", false))
    }

    @Test
    fun ignoreCaseLoadsNestedPatternFilesThroughTheirActualDirectorySpelling() {
        val f = fixture(ignoreCase = true) {
            workTree.mkdirs("SubDir")
            gitignore("*.TMP\n", directory = "SubDir")
        }
        assertTrue(f.rules.isIgnored("subdir/notes.tmp", false))
        assertTrue(f.rules.isIgnored("SUBDIR/deep/NOTES.TMP", false))
        assertFalse(f.rules.isIgnored("subdir/notes.txt", false))
    }

    @Test
    fun withoutIgnoreCasePatternsRemainCaseSensitive() {
        val f = fixture { gitignore("foo\n") }
        assertTrue(f.rules.isIgnored("foo", false))
        assertFalse(f.rules.isIgnored("FOO", false))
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
        assertTrue(f.rules.isIgnored("1.tmp", false))
        assertTrue(f.rules.isIgnored("42.tmp", false))
        assertFalse(f.rules.isIgnored("a1.tmp", false))

        assertTrue(f.rules.isIgnored("ax.txt", false))
        assertFalse(f.rules.isIgnored("1x.txt", false))

        assertTrue(f.rules.isIgnored("file name", false))
        assertFalse(f.rules.isIgnored("fileXname", false))

        assertTrue(f.rules.isIgnored("_.bin", false))
        assertTrue(f.rules.isIgnored("7.bin", false))
        assertFalse(f.rules.isIgnored("-.bin", false))
    }

    @Test
    fun doubleAmpersandIsNotARegularExpressionIntersection() {
        val f = fixture { gitignore("[a&&b].log\n") }
        assertTrue(f.rules.isIgnored("a.log", false))
        assertTrue(f.rules.isIgnored("b.log", false))
        assertTrue(f.rules.isIgnored("&.log", false))
        assertFalse(f.rules.isIgnored("c.log", false))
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
        assertTrue(f.rules.isIgnored("logs/7.log", false))
        assertTrue(f.rules.isIgnored("logs/x/8.log", false))
        assertTrue(f.rules.isIgnored("logs/x/y/9.log", false))
        assertFalse(f.rules.isIgnored("logs/x.log", false))

        assertTrue(f.rules.isIgnored("a/xxb.txt", false))
        assertFalse(f.rules.isIgnored("a/x/b.txt", false))
    }
}
