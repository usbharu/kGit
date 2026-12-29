package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime
import org.kgit.cli.testing.MutationTest

/**
 * `branch --list` and `.gitignore` both use Git's wildmatch. These tests run
 * the same patterns through the real Git CLI and kGit.
 */
@MutationTest
class CliWildMatchInteropTest {
    @Test
    fun branchListPatternsMatchGitForBytesClassesAndUtf8() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)

            for (branch in listOf(
                "feature/x", "foo", "fao", "f1", "f2", "fA", "fB", "f-", "f]",
                "fé", "fz", "f&"
            )) {
                git(repo, "branch", branch)
            }

            for (pattern in listOf(
                "f?", "f??", "f???", "?*", "*?", "f?*", "f*?",
                "f*", "f**", "**", "*", "*/*", "*/x", "feature*",
                "f[[:digit:]]", "f[0-9]", "f[a-z]", "f[A-Z]", "f[a-c]",
                "f[!a-c]", "f[^a-c]", "f[-a]", "f[a-]", "f[]]", "f[!]]",
                "f[[:alpha:]]", "f[[:upper:]]", "f[[:lower:]]",
                "f[[:alnum:]]", "f[[:xdigit:]]", "f[[:punct:]]",
                "f[[:space:]]", "f[[:cntrl:]]", "f[[:graph:]]", "f[[:print:]]",
                "f[a&&b]", "f[![:digit:]]", "f[![:alpha:]]", "f[!0-9]",
                "f[[:alpha:][:digit:]]", "feature[/]x", "feature[!a]x",
                "f\\]", "f\\-", "f\\&", "feature\\/x",
                "[a-z]*", "[!f]*", "[[:alpha:]][[:alpha:]]", "f*é"
            )) {
                val expected = runGit(repo, "branch", "--list", pattern)
                val actual = runKg(repo, "branch", "--list", pattern)
                assertEquals(0, expected.exitCode, expected.stderr)
                assertEquals(0, actual.exitCode, actual.stderr)
                assertEquals(expected.stdoutText(), actual.stdoutText(), "pattern=$pattern")
            }
        }
    }

    @Test
    fun branchListAdversarialPatternDoesNotBacktrackExponentially() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            git(repo, "branch", "a".repeat(40))
            git(repo, "branch", "a".repeat(39) + "b")

            val pattern = "*a".repeat(13) + "*b"
            val elapsed = measureTime {
                val result = runKg(repo, "branch", "--list", pattern)
                assertEquals(0, result.exitCode, result.stderr)
                assertEquals("  " + "a".repeat(39) + "b\n", result.stdoutText())
            }
            assertTrue(elapsed.inWholeMilliseconds < 1000, "branch --list took $elapsed")
        }
    }

    @Test
    fun gitignorePosixClassesRespectCoreIgnoreCaseLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            git(repo, "config", "core.ignorecase", "true")
            Files.writeString(
                repo.resolve(".gitignore"),
                """
                up[[:upper:]]
                notup[![:upper:]]
                low[[:lower:]]
                notlow[![:lower:]]
                """.trimIndent() + "\n"
            )

            // Keep case-variant names in separate directories so Git's
            // ignorecase index handling cannot fold them onto one path.
            val files = listOf(
                "up1", "notup1", "notup-",
                "low1", "notlow1", "notlow-",
                "d1/upA", "d2/upa",
                "d1/notupA", "d2/notupa",
                "d1/lowA", "d2/lowa",
                "d1/notlowA", "d2/notlowa",
                "keep.txt"
            )
            for (name in files) {
                val file = repo.resolve(name)
                Files.createDirectories(file.parent)
                Files.writeString(file, "x\n")
            }

            git(repo, "add", "-A")
            val expected = git(repo, "ls-files")
                .lineSequence()
                .filter { it.isNotEmpty() }
                .sorted()
                .toList()
            Files.delete(repo.resolve(".git/index"))

            val add = runKg(repo, "add", "-A")
            assertEquals(0, add.exitCode, add.stderr)
            val actual = runKg(repo, "ls-files").stdoutText()
                .lineSequence()
                .filter { it.isNotEmpty() }
                .sorted()
                .toList()

            assertEquals(
                listOf(
                    ".gitignore", "keep.txt", "low1", "up1",
                    "d1/notlowA", "d2/notlowa",
                    "d1/notupA", "d2/notupa"
                ).sorted(),
                expected,
                "Git must fold POSIX upper/lower under core.ignorecase"
            )
            assertEquals(expected, actual)
        }
    }

    @Test
    fun gitignorePosixClassesAndDoubleStarMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(
                repo.resolve(".gitignore"),
                """
                *.tmp
                !keep[[:digit:]].tmp
                data[[:digit:]].log
                logs/**/[[:digit:]].log
                """.trimIndent() + "\n"
            )

            val files = listOf(
                "1.tmp", "keep1.tmp", "keepx.tmp",
                "data1.log", "datax.log",
                "logs/7.log", "logs/a/8.log", "logs/a/b/9.log",
                "logs/x.log", "logs/a/xy.log",
                "keep.txt"
            )
            for (name in files) {
                val file = repo.resolve(name)
                Files.createDirectories(file.parent)
                Files.writeString(file, "x\n")
            }

            git(repo, "add", "-A")
            val expected = git(repo, "ls-files")
                .lineSequence()
                .filter { it.isNotEmpty() }
                .sorted()
                .toList()
            Files.delete(repo.resolve(".git/index"))

            val add = runKg(repo, "add", "-A")
            assertEquals(0, add.exitCode, add.stderr)
            val actual = runKg(repo, "ls-files").stdoutText()
                .lineSequence()
                .filter { it.isNotEmpty() }
                .sorted()
                .toList()

            val expectedFiles = listOf(
                ".gitignore",
                "datax.log",
                "keep.txt",
                "keep1.tmp",
                "logs/a/xy.log",
                "logs/x.log"
            ).sorted()
            assertEquals(expectedFiles, expected, "Git must apply POSIX classes and **")
            assertEquals(expected, actual)
        }
    }
}
