package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Regression coverage for issues found in review of the CLI compatibility
 * work.
 */
class ReviewCliFixesInteropTest {
    @Test
    fun runGitToleratesBrokenPipeWhenGitExitsBeforeReadingStdin() {
        requireGit()
        withTempDir { root ->
            git(root, "init", "-q", "-b", "main")
            val input = "HEAD\n".repeat(200_000).encodeToByteArray()
            val result = runGit(
                root,
                "cat-file",
                "--batch-check=%(bogus)",
                input = input
            )
            assertNotEquals(0, result.exitCode)
            assertTrue(result.stderr.contains("bogus"), result.stderr)
        }
    }

    @Test
    fun emptyGitConfigGlobalDisablesGlobalConfigLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = Files.createDirectories(root.resolve("repo"))
            git(repo, "init", "-q", "-b", "main")
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            Files.writeString(home.resolve(".gitconfig"), "[user]\n\tname = Home\n")
            Files.createDirectories(xdg.resolve("git"))
            Files.writeString(xdg.resolve("git/config"), "[user]\n\tname = Xdg\n")
            val homeBefore = Files.readString(home.resolve(".gitconfig"))
            val xdgBefore = Files.readString(xdg.resolve("git/config"))
            val env = mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to xdg.toString(),
                "GIT_CONFIG_GLOBAL" to ""
            )

            fun assertMatchesGit(vararg args: String) {
                val expected = runGit(repo, *args, environment = env)
                val actual = runKg(repo, *args, env = env)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertContentEquals(expected.stdout, actual.stdout, args.joinToString(" "))
                assertEquals(expected.stderr, actual.stderr, args.joinToString(" "))
            }

            assertMatchesGit("config", "--list")
            assertMatchesGit("config", "--global", "--list")
            assertMatchesGit("config", "--global", "--get", "user.name")
            assertMatchesGit("config", "--global", "user.email", "blocked@example.com")
            assertEquals(homeBefore, Files.readString(home.resolve(".gitconfig")))
            assertEquals(xdgBefore, Files.readString(xdg.resolve("git/config")))
        }
    }
}
