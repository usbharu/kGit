package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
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

    private fun initCommittedRepo(repo: Path, files: Map<String, String>) {
        Files.createDirectories(repo)
        git(repo, "init", "-q", "-b", "main")
        for ((name, content) in files) {
            val path = repo.resolve(name)
            Files.createDirectories(path.parent)
            Files.writeString(path, content)
        }
        git(repo, "add", *files.keys.toTypedArray())
        git(
            repo,
            "-c", "user.name=kGit Test",
            "-c", "user.email=kgit-test@example.com",
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", "initial"
        )
    }

    @Test
    fun addIntentToAddWithUpdateIgnoresUntrackedFiles() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initCommittedRepo(repo, mapOf("tracked.txt" to "base\n"))
                Files.writeString(repo.resolve("tracked.txt"), "base\nmodified\n")
                Files.writeString(repo.resolve("untracked.txt"), "new\n")
            }

            val expected = runGit(gitRepo, "add", "-N", "-u")
            val actual = runKg(kgitRepo, "add", "-N", "-u")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals("", actual.stdoutText())
            assertEquals(expected.stderr, actual.stderr)
            assertEquals(
                runGit(gitRepo, "status", "--porcelain").stdoutText(),
                runGit(kgitRepo, "status", "--porcelain").stdoutText()
            )
            assertEquals("tracked.txt\n", git(kgitRepo, "ls-files"))
        }
    }

    @Test
    fun addIntentToAddRejectsExplicitSkipWorktreePathsLikeGit() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initCommittedRepo(repo, mapOf("tracked.txt" to "base\n"))
                Files.writeString(repo.resolve("tracked.txt"), "base\nmodified\n")
                git(repo, "update-index", "--skip-worktree", "tracked.txt")
            }

            for (args in listOf(
                arrayOf("add", "-N", "tracked.txt"),
                arrayOf("add", "-N", "-u", "tracked.txt")
            )) {
                val expected = runGit(gitRepo, *args)
                val actual = runKg(kgitRepo, *args)
                assertEquals(1, expected.exitCode, args.joinToString(" "))
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertEquals(expected.stdoutText(), actual.stdoutText())
                assertEquals(expected.stderr, actual.stderr)
                assertEquals("S tracked.txt\n", git(kgitRepo, "ls-files", "-v"))
                assertEquals("base\n", git(kgitRepo, "show", ":tracked.txt"))
            }
        }
    }

    private fun initReflogRepo(repo: Path) {
        initCommittedRepo(repo, mapOf("f.txt" to "one\n"))
        Files.writeString(repo.resolve("f.txt"), "one\ntwo\n")
        git(repo, "commit", "-q", "-am", "two")
        git(repo, "branch", "side")
        git(repo, "checkout", "-q", "side")
        Files.writeString(repo.resolve("f.txt"), "one\ntwo\nthree\n")
        git(repo, "commit", "-q", "-am", "three")
        git(repo, "checkout", "-q", "main")
    }

    @Test
    fun reflogExpireAndDeleteRouteRefsAfterDoubleDash() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) initReflogRepo(repo)

            val gitExpire = runGit(gitRepo, "reflog", "expire", "--expire=now", "--", "side")
            val kgitExpire = runKg(kgitRepo, "reflog", "expire", "--expire=now", "--", "side")
            assertEquals(gitExpire.exitCode, kgitExpire.exitCode, kgitExpire.stderr)
            assertEquals(gitExpire.stderr, kgitExpire.stderr)
            assertEquals("", git(gitRepo, "reflog", "--format=%gs", "side"))
            assertEquals(
                git(gitRepo, "reflog", "--format=%gs", "side"),
                git(kgitRepo, "reflog", "--format=%gs", "side")
            )
            assertEquals(
                git(gitRepo, "reflog", "--format=%gs", "main"),
                git(kgitRepo, "reflog", "--format=%gs", "main")
            )

            val gitDelete = runGit(gitRepo, "reflog", "delete", "--", "HEAD@{0}")
            val kgitDelete = runKg(kgitRepo, "reflog", "delete", "--", "HEAD@{0}")
            assertEquals(gitDelete.exitCode, kgitDelete.exitCode, kgitDelete.stderr)
            assertEquals(gitDelete.exitCode, 0)
            assertEquals(gitDelete.stderr, kgitDelete.stderr)
            assertEquals(
                git(gitRepo, "reflog", "--format=%gs", "HEAD"),
                git(kgitRepo, "reflog", "--format=%gs", "HEAD")
            )
        }
    }
}
