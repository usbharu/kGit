package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

            // The write attempt fails with the same exit code and a message
            // naming the config file, but the OS strerror differs across
            // platforms (for example "Is a directory" vs "No such file or
            // directory"), so only the stable parts are compared.
            val writeArgs = arrayOf(
                "config",
                "--global",
                "user.email",
                "blocked@example.com"
            )
            val expectedWrite = runGit(repo, *writeArgs, environment = env)
            val actualWrite = runKg(repo, *writeArgs, env = env)
            assertEquals(4, expectedWrite.exitCode, expectedWrite.stderr)
            assertEquals(expectedWrite.exitCode, actualWrite.exitCode)
            assertEquals(0, actualWrite.stdout.size)
            assertEquals(0, expectedWrite.stdout.size)
            for (stderr in listOf(expectedWrite.stderr, actualWrite.stderr)) {
                assertTrue(stderr.startsWith("error: "), stderr)
                assertTrue(stderr.contains("config file"), stderr)
            }
            assertEquals(homeBefore, Files.readString(home.resolve(".gitconfig")))
            assertEquals(xdgBefore, Files.readString(xdg.resolve("git/config")))
        }
    }

    private fun gitCommit(repo: Path, vararg args: String): String = git(
        repo,
        "-c", "user.name=kGit Test",
        "-c", "user.email=kgit-test@example.com",
        "-c", "commit.gpgsign=false",
        *args
    )

    private fun initCommittedRepo(repo: Path, files: Map<String, String>) {
        Files.createDirectories(repo)
        git(repo, "init", "-q", "-b", "main")
        for ((name, content) in files) {
            val path = repo.resolve(name)
            Files.createDirectories(path.parent)
            Files.writeString(path, content)
        }
        git(repo, "add", *files.keys.toTypedArray())
        gitCommit(repo, "commit", "-q", "-m", "initial")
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
        gitCommit(repo, "commit", "-q", "-am", "two")
        git(repo, "branch", "side")
        git(repo, "checkout", "-q", "side")
        Files.writeString(repo.resolve("f.txt"), "one\ntwo\nthree\n")
        gitCommit(repo, "commit", "-q", "-am", "three")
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

    @Test
    fun cloneCallerConfigExpandsIncludesAndHonorsEmptyGlobal() {
        requireGit()
        withTempDir { tempRoot ->
            val root = tempRoot.toRealPath()
            val source = root.resolve("source")
            initCommittedRepo(source, mapOf("f.txt" to "one\n"))
            git(source, "branch", "alpha")
            git(source, "branch", "zeta")
            git(source, "checkout", "-q", "--detach", "main")
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = root.resolve("xdg")
            val inc = home.resolve("branch.inc")
            Files.writeString(inc, "[init]\n\tdefaultBranch = zeta\n")
            Files.writeString(home.resolve(".gitconfig"), "[include]\n\tpath = branch.inc\n")
            val baseEnv = mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to xdg.toString()
            )
            val gitEnv = baseEnv + ("GIT_CONFIG_GLOBAL" to home.resolve(".gitconfig").toString())

            // include.path from the HOME config file.
            val gitDest = root.resolve("git-include")
            val kgitDest = root.resolve("kgit-include")
            val gitClone = runGit(
                root, "clone", "-q", source.toString(), gitDest.toString(),
                environment = gitEnv
            )
            val kgitClone = runKg(
                root, "clone", "-q", source.toString(), kgitDest.toString(),
                env = baseEnv
            )
            assertEquals(0, gitClone.exitCode, gitClone.stderr)
            assertEquals(0, kgitClone.exitCode, kgitClone.stderr)
            assertEquals("zeta\n", git(gitDest, "branch", "--show-current"))
            assertEquals("zeta\n", git(kgitDest, "branch", "--show-current"))

            // includeIf matched against the destination repository's git dir.
            val pattern = root.resolve("if-target-*").resolve(".git").toString().replace('\\', '/')
            Files.writeString(
                home.resolve(".gitconfig"),
                "[includeIf \"gitdir:$pattern\"]\n\tpath = branch.inc\n"
            )
            val gitIfDest = root.resolve("if-target-git")
            val kgitIfDest = root.resolve("if-target-kgit")
            val gitIfClone = runGit(
                root, "clone", "-q", source.toString(), gitIfDest.toString(),
                environment = gitEnv
            )
            val kgitIfClone = runKg(
                root, "clone", "-q", source.toString(), kgitIfDest.toString(),
                env = baseEnv
            )
            assertEquals(0, gitIfClone.exitCode, gitIfClone.stderr)
            assertEquals(0, kgitIfClone.exitCode, kgitIfClone.stderr)
            assertEquals("zeta\n", git(gitIfDest, "branch", "--show-current"))
            assertEquals("zeta\n", git(kgitIfDest, "branch", "--show-current"))

            // An empty GIT_CONFIG_GLOBAL disables the HOME include as well.
            Files.writeString(home.resolve(".gitconfig"), "[include]\n\tpath = branch.inc\n")
            val emptyGlobalEnv = baseEnv + ("GIT_CONFIG_GLOBAL" to "")
            val gitEmptyDest = root.resolve("git-empty-global")
            val kgitEmptyDest = root.resolve("kgit-empty-global")
            val gitEmpty = runGit(
                root, "clone", "-q", source.toString(), gitEmptyDest.toString(),
                environment = emptyGlobalEnv
            )
            val kgitEmpty = runKg(
                root, "clone", "-q", source.toString(), kgitEmptyDest.toString(),
                env = emptyGlobalEnv
            )
            assertEquals(0, gitEmpty.exitCode, gitEmpty.stderr)
            assertEquals(0, kgitEmpty.exitCode, kgitEmpty.stderr)
            assertEquals("alpha\n", git(gitEmptyDest, "branch", "--show-current"))
            assertEquals("alpha\n", git(kgitEmptyDest, "branch", "--show-current"))
        }
    }

    @Test
    fun statusRejectsExplicitLongWithZeroTerminationLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initCommittedRepo(repo, mapOf("f.txt" to "one\n"))
            for (args in listOf(
                arrayOf("status", "--long", "-z"),
                arrayOf("status", "-z", "--long")
            )) {
                val expected = runGit(repo, *args)
                val actual = runKg(repo, *args)
                assertEquals(128, expected.exitCode, args.joinToString(" "))
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertEquals(expected.stdoutText(), actual.stdoutText())
                assertEquals(expected.stderr, actual.stderr)
            }
        }
    }

    @Test
    fun forEachRefRejectsNegativeCountWithUsageLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initCommittedRepo(repo, mapOf("f.txt" to "one\n"))
            val expected = runGit(repo, "for-each-ref", "--count=-1")
            val actual = runKg(repo, "for-each-ref", "--count=-1")
            assertEquals(129, expected.exitCode)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals("", actual.stdoutText())
            assertTrue(
                actual.stderr.startsWith("error: invalid --count argument: `-1'"),
                actual.stderr
            )
            assertTrue(actual.stderr.contains("usage: kgit for-each-ref"), actual.stderr)
        }
    }

    @Test
    fun hintsDoNotRecommendUnimplementedCommands() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initCommittedRepo(repo, mapOf("f.txt" to "one\n"))
            git(repo, "config", "branch.main.remote", "origin")
            git(repo, "config", "branch.main.merge", "refs/heads/main")
            val status = runKg(repo, "status")
            assertEquals(0, status.exitCode, status.stderr)
            assertTrue(status.stdoutText().contains("upstream is gone"), status.stdoutText())
            assertFalse(
                status.stdoutText().contains("branch --unset-upstream"),
                status.stdoutText()
            )

            val wt = runKg(repo, "worktree", "add", "-b", "bad..name", "wt")
            assertNotEquals(0, wt.exitCode)
            assertTrue(wt.stderr.contains("is not a valid branch name"), wt.stderr)
            assertFalse(wt.stderr.contains("check-ref-format"), wt.stderr)
        }
    }

    @Test
    fun updateRefStdinAppliesUpdateAndDeleteAsOneTransaction() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            val firstByRepo = mutableMapOf<Path, String>()
            val secondByRepo = mutableMapOf<Path, String>()
            for (repo in listOf(gitRepo, kgitRepo)) {
                initCommittedRepo(repo, mapOf("f.txt" to "one\n"))
                val first = git(repo, "rev-parse", "HEAD").trim()
                firstByRepo[repo] = first
                git(repo, "branch", "update-target", first)
                git(repo, "branch", "delete-target", first)
                Files.writeString(repo.resolve("f.txt"), "two\n")
                gitCommit(repo, "commit", "-q", "-am", "two")
                secondByRepo[repo] = git(repo, "rev-parse", "HEAD").trim()
            }
            fun inputFor(repo: Path): ByteArray =
                (
                    "update refs/heads/update-target ${secondByRepo.getValue(repo)}\n" +
                        "delete refs/heads/delete-target\n"
                    ).encodeToByteArray()

            // A competing delete lock must abort the whole transaction so the
            // update is never published.
            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(
                    repo.resolve(".git/refs/heads/delete-target.lock"),
                    "other-owner\n"
                )
            }
            val gitBlocked = runGit(gitRepo, "update-ref", "--stdin", input = inputFor(gitRepo))
            val kgitBlocked = runKg(kgitRepo, "update-ref", "--stdin", stdin = inputFor(kgitRepo))
            assertNotEquals(0, gitBlocked.exitCode)
            assertNotEquals(0, kgitBlocked.exitCode, kgitBlocked.stderr)
            for (repo in listOf(gitRepo, kgitRepo)) {
                assertEquals(
                    firstByRepo.getValue(repo),
                    git(repo, "rev-parse", "refs/heads/update-target").trim()
                )
                assertEquals(
                    firstByRepo.getValue(repo),
                    git(repo, "rev-parse", "refs/heads/delete-target").trim()
                )
                assertEquals(
                    "other-owner\n",
                    Files.readString(repo.resolve(".git/refs/heads/delete-target.lock"))
                )
                assertFalse(Files.exists(repo.resolve(".git/refs/heads/update-target.lock")))
                Files.delete(repo.resolve(".git/refs/heads/delete-target.lock"))
            }

            // Without contention the update and delete both apply.
            val gitApplied = runGit(gitRepo, "update-ref", "--stdin", input = inputFor(gitRepo))
            val kgitApplied = runKg(kgitRepo, "update-ref", "--stdin", stdin = inputFor(kgitRepo))
            assertEquals(0, gitApplied.exitCode, gitApplied.stderr)
            assertEquals(0, kgitApplied.exitCode, kgitApplied.stderr)
            for (repo in listOf(gitRepo, kgitRepo)) {
                assertEquals(
                    secondByRepo.getValue(repo),
                    git(repo, "rev-parse", "refs/heads/update-target").trim()
                )
                val deleted = runGit(repo, "rev-parse", "--verify", "refs/heads/delete-target")
                assertNotEquals(0, deleted.exitCode)
                assertFalse(
                    Files.exists(repo.resolve(".git/refs/heads/delete-target.lock"))
                )
                assertFalse(
                    Files.exists(repo.resolve(".git/refs/heads/update-target.lock"))
                )
            }
        }
    }
}
