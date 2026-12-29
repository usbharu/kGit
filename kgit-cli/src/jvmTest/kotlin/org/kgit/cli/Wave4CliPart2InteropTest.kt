package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Behavioural interoperability coverage for Wave 4 CLI compatibility fixes
 * (Lane B4-B).
 */
@MutationTest
class Wave4CliPart2InteropTest {
    private fun initRepo(root: Path, name: String = "repo"): Path {
        val repo = Files.createDirectories(root.resolve(name))
        initGitRepository(repo)
        Files.writeString(repo.resolve("base.txt"), "base\n")
        git(repo, "add", "base.txt")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        return repo
    }

    private fun initBare(root: Path, name: String = "remote.git"): Path {
        val bare = Files.createDirectories(root.resolve(name))
        git(bare, "init", "-q", "--bare", "-b", "main")
        return bare
    }

    @Test
    fun pushRejectsAllWithTagsAndHonorsDryRun() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            val remote = initBare(root)
            git(repo, "remote", "add", "origin", remote.toString())
            git(repo, "tag", "v1")
            git(repo, "branch", "feature")

            val gitRejected = runGit(repo, "push", "--all", "--tags", "origin")
            val kgitRejected = runKg(repo, "push", "--all", "--tags", "origin")
            assertEquals(128, gitRejected.exitCode)
            assertEquals(128, kgitRejected.exitCode)
            assertEquals(
                "fatal: options '--tags' and '--all/--branches' cannot be used together",
                kgitRejected.stderr.trim()
            )
            assertTrue(gitRejected.stderr.contains("cannot be used together"))

            val gitDryRun = runGit(repo, "push", "-n", "origin", "main")
            val kgitDryRun = runKg(repo, "push", "-n", "origin", "main")
            assertEquals(0, gitDryRun.exitCode, gitDryRun.stderr)
            assertEquals(0, kgitDryRun.exitCode, kgitDryRun.stderr)
            assertEquals(gitDryRun.stdoutText().isEmpty(), kgitDryRun.stdoutText().isEmpty())
            // A dry-run reports what would happen but must not touch the remote.
            assertTrue(kgitDryRun.stderr.contains("main -> main"), kgitDryRun.stderr)
            assertEquals(
                1,
                runGit(remote, "show-ref", "--verify", "--quiet", "refs/heads/main").exitCode
            )
            assertEquals(
                "", git(remote, "for-each-ref", "--format=%(refname)").trim()
            )
            // The long spelling behaves the same way.
            val kgitLongDryRun = runKg(repo, "push", "--dry-run", "origin", "main")
            assertEquals(0, kgitLongDryRun.exitCode, kgitLongDryRun.stderr)
            assertEquals(
                "", git(remote, "for-each-ref", "--format=%(refname)").trim()
            )
        }
    }
    @Test
    fun addReportsSparseSkipWorktreePathsAndExitsOne() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("base.txt"), "modified\n")
            git(repo, "update-index", "--skip-worktree", "base.txt")

            val gitResult = runGit(repo, "add", "base.txt")
            val kgitResult = runKg(repo, "add", "base.txt")
            assertEquals(1, gitResult.exitCode)
            assertEquals(1, kgitResult.exitCode, kgitResult.stderr)
            assertEquals(gitResult.stderr, kgitResult.stderr)
            assertEquals("", kgitResult.stdoutText())
            assertTrue(kgitResult.stderr.contains("base.txt"))

            // The skipped entry is left untouched in the index.
            assertEquals("base\n", git(repo, "show", ":base.txt"))
            assertEquals("S base.txt\n", git(repo, "ls-files", "-v"))
        }
    }

    @Test
    fun worktreePruneRejectsExtraPositionalArguments() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            for (args in listOf(
                arrayOf("worktree", "prune", "extra"),
                arrayOf("worktree", "prune", "--", "extra"),
                arrayOf("worktree", "prune", "-n", "extra")
            )) {
                val gitResult = runGit(repo, *args)
                val kgitResult = runKg(repo, *args)
                assertEquals(129, gitResult.exitCode, args.joinToString(" "))
                assertEquals(129, kgitResult.exitCode, args.joinToString(" "))
                assertTrue(
                    kgitResult.stderr.contains("usage: kgit worktree"),
                    kgitResult.stderr
                )
            }
            // A bare terminator is still accepted.
            val bare = runKg(repo, "worktree", "prune", "--")
            assertEquals(0, bare.exitCode, bare.stderr)
            assertEquals("", bare.stderr)
        }
    }

    @Test
    fun addWithoutPathspecWritesHintToStderr() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            val gitResult = runGit(repo, "add")
            val kgitResult = runKg(repo, "add")
            assertEquals(0, gitResult.exitCode)
            assertEquals(0, kgitResult.exitCode)
            assertEquals("", kgitResult.stdoutText())
            assertTrue(
                kgitResult.stderr.startsWith("Nothing specified, nothing added.\n"),
                kgitResult.stderr
            )
            assertTrue(kgitResult.stderr.contains("'kgit add .'"), kgitResult.stderr)
            assertTrue(
                kgitResult.stderr.contains("advice.addEmptyPathspec"),
                kgitResult.stderr
            )
            assertFalse(kgitResult.stderr.contains("'git add .'"), kgitResult.stderr)

            // The advice can be disabled, mirroring Git's config toggle.
            val disabled = runKg(repo, "-c", "advice.addEmptyPathspec=false", "add")
            assertEquals(0, disabled.exitCode)
            assertEquals("Nothing specified, nothing added.\n", disabled.stderr)
        }
    }

    @Test
    fun logAndRevListRejectAmbiguousRevisionAndPath() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("same"), "same\n")
            git(repo, "add", "same")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "add same")
            git(repo, "branch", "same")

            for (command in listOf("log", "rev-list")) {
                val gitResult = runGit(repo, command, "same")
                val kgitResult = runKg(repo, command, "same")
                assertEquals(128, gitResult.exitCode, command)
                assertEquals(128, kgitResult.exitCode, command)
                assertEquals(gitResult.stderr, kgitResult.stderr, command)

                // With an explicit `--` separator the argument is a path.
                val gitPath = runGit(repo, command, "HEAD", "--", "same")
                val kgitPath = runKg(repo, command, "HEAD", "--", "same")
                assertEquals(gitPath.exitCode, kgitPath.exitCode, command)
                assertEquals(gitPath.stdoutText(), kgitPath.stdoutText(), command)
            }
        }
    }

    @Test
    fun revParseValidatesSingleRevisionBeforeWritingStdout() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("base.txt"), "second\n")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-am", "second")

            val shortRange = runKg(repo, "rev-parse", "--short", "main..HEAD")
            assertEquals(128, shortRange.exitCode)
            assertEquals("", shortRange.stdoutText())
            assertEquals("fatal: Needed a single revision\n", shortRange.stderr)

            val verifyRange = runKg(repo, "rev-parse", "--verify", "main..HEAD")
            assertEquals(128, verifyRange.exitCode)
            assertEquals("", verifyRange.stdoutText())
            assertEquals("fatal: Needed a single revision\n", verifyRange.stderr)

            val multiple = runKg(repo, "rev-parse", "--short", "main", "HEAD")
            assertEquals(128, multiple.exitCode)
            assertEquals("", multiple.stdoutText())

            // A range combined with another revision is not a single-revision
            // request; the output matches git.
            val mixedArgs = arrayOf("rev-parse", "--short", "main..HEAD", "HEAD")
            val gitMixed = runGit(repo, *mixedArgs)
            val kgitMixed = runKg(repo, *mixedArgs)
            assertEquals(gitMixed.exitCode, kgitMixed.exitCode)
            assertEquals(gitMixed.exitCode, 0)
            assertEquals(gitMixed.stdoutText(), kgitMixed.stdoutText())
        }
    }

    @Test
    fun cloneDetachedSourceUsesCallerDefaultBranchConfig() {
        requireGit()
        withTempDir { root ->
            val source = initRepo(root, "source")
            git(source, "branch", "alpha")
            git(source, "branch", "zeta")
            git(source, "checkout", "-q", "--detach", "main")
            // A setting in the source's local config must not be consulted.
            git(source, "config", "init.defaultBranch", "zeta")

            // Command-line config from the caller wins over source local config.
            val cliClone = root.resolve("cli-clone")
            val gitCliClone = root.resolve("git-cli-clone")
            val gitCliResult = runGit(
                root, "-c", "init.defaultBranch=zeta",
                "clone", "-q", source.toString(), gitCliClone.toString()
            )
            val kgitCliResult = runKg(
                root, "-c", "init.defaultBranch=zeta",
                "clone", "-q", source.toString(), cliClone.toString()
            )
            assertEquals(0, gitCliResult.exitCode, gitCliResult.stderr)
            assertEquals(0, kgitCliResult.exitCode, kgitCliResult.stderr)
            assertEquals(
                git(gitCliClone, "branch", "--show-current"),
                git(cliClone, "branch", "--show-current")
            )
            assertEquals("zeta\n", git(cliClone, "branch", "--show-current"))

            // Global config provided by the caller is also honored.
            val globalConfig = root.resolve("global.conf")
            Files.writeString(globalConfig, "[init]\n\tdefaultBranch = alpha\n")
            val env = mapOf("GIT_CONFIG_GLOBAL" to globalConfig.toString())
            val globalClone = root.resolve("global-clone")
            val gitGlobalClone = root.resolve("git-global-clone")
            val gitGlobalResult = runGit(
                root, "clone", "-q", source.toString(), gitGlobalClone.toString(),
                environment = env
            )
            val kgitGlobalResult = runKg(
                root, "clone", "-q", source.toString(), globalClone.toString(),
                env = env
            )
            assertEquals(0, gitGlobalResult.exitCode, gitGlobalResult.stderr)
            assertEquals(0, kgitGlobalResult.exitCode, kgitGlobalResult.stderr)
            assertEquals("alpha\n", git(globalClone, "branch", "--show-current"))

            // Without a caller setting, source local config is still ignored and
            // the matching branch is chosen by Git's normal fallback order.
            val fallbackClone = root.resolve("fallback-clone")
            val gitFallbackClone = root.resolve("git-fallback-clone")
            runGit(root, "clone", "-q", source.toString(), gitFallbackClone.toString())
            runKg(root, "clone", "-q", source.toString(), fallbackClone.toString())
            assertEquals(
                git(gitFallbackClone, "branch", "--show-current"),
                git(fallbackClone, "branch", "--show-current")
            )
            assertEquals("alpha\n", git(fallbackClone, "branch", "--show-current"))
        }
    }

    @Test
    fun clonePrintsDoneOnSuccessUnlessQuiet() {
        requireGit()
        withTempDir { root ->
            val source = initRepo(root, "source")

            val gitResult = runGit(root, "clone", source.toString(), "git-dest")
            assertEquals(0, gitResult.exitCode, gitResult.stderr)

            val kgitResult = runKg(root, "clone", source.toString(), "kgit-dest")
            assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
            assertEquals("", kgitResult.stdoutText())
            assertEquals(
                "Cloning into 'kgit-dest'...\ndone.\n",
                kgitResult.stderr
            )
            assertEquals(
                gitResult.stderr.trim().lines().size,
                kgitResult.stderr.trim().lines().size
            )
            assertTrue(gitResult.stderr.endsWith("done.\n"), gitResult.stderr)

            val quietResult = runKg(root, "clone", "-q", source.toString(), "quiet-dest")
            assertEquals(0, quietResult.exitCode, quietResult.stderr)
            assertEquals("", quietResult.stderr)
        }
    }

    @Test
    fun gcWritesProgressToStderrAndReportsPruneValue() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)

            val result = runKg(repo, "gc")
            assertEquals(0, result.exitCode, result.stderr)
            assertEquals("", result.stdoutText())
            assertTrue(result.stderr.contains("Packed "), result.stderr)
            assertTrue(result.stderr.contains("Removed "), result.stderr)

            val quiet = runKg(repo, "gc", "-q")
            assertEquals(0, quiet.exitCode, quiet.stderr)
            assertEquals("", quiet.stdoutText())
            assertEquals("", quiet.stderr)

            val prune = runKg(repo, "gc", "--prune=2.weeks.ago")
            assertEquals(128, prune.exitCode)
            assertEquals("", prune.stdoutText())
            assertTrue(
                prune.stderr.startsWith("fatal: gc --prune=2.weeks.ago is not supported"),
                prune.stderr
            )
            val now = runKg(repo, "gc", "--prune=now")
            assertEquals(128, now.exitCode)
            assertTrue(
                now.stderr.startsWith("fatal: gc --prune=now is not supported"),
                now.stderr
            )
        }
    }

    @Test
    fun commitSummaryMatchesGitForCountsAndFileModes() {
        requireGit()
        withTempDir { root ->
            val gitRepo = initRepo(root, "git-repo")
            val kgitRepo = initRepo(root, "kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(repo.resolve("old.txt"), "one\ntwo\nthree\n")
                Files.writeString(repo.resolve("del.txt"), "gone\n")
                Files.writeString(repo.resolve("chmod.sh"), "echo hi\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "setup")
                Files.move(repo.resolve("old.txt"), repo.resolve("new.txt"))
                Files.writeString(
                    repo.resolve("new.txt"),
                    "one\ntwo\nthree\nfour\n"
                )
                Files.writeString(repo.resolve("added.txt"), "new\n")
                Files.delete(repo.resolve("del.txt"))
                git(repo, "add", "-A")
                git(repo, "update-index", "--chmod=+x", "chmod.sh")
            }
            val gitCommit = runGit(gitRepo, "commit", "-m", "change")
            val kgitCommit = runKg(kgitRepo, "commit", "-m", "change")
            assertEquals(0, gitCommit.exitCode, gitCommit.stderr)
            assertEquals(0, kgitCommit.exitCode, kgitCommit.stderr)
            assertEquals(
                gitCommit.stdoutText().lines().drop(1),
                kgitCommit.stdoutText().lines().drop(1)
            )
            assertTrue(
                kgitCommit.stdoutText().contains("rename old.txt => new.txt"),
                kgitCommit.stdoutText()
            )
            assertTrue(
                kgitCommit.stdoutText().contains("create mode 100644 added.txt"),
                kgitCommit.stdoutText()
            )
            assertTrue(
                kgitCommit.stdoutText().contains("delete mode 100644 del.txt"),
                kgitCommit.stdoutText()
            )
            assertTrue(
                kgitCommit.stdoutText().contains("mode change 100644 => 100755 chmod.sh"),
                kgitCommit.stdoutText()
            )
        }
    }

    @Test
    fun addIntentToAddRegistersPlaceholderEntries() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("new.txt"), "n1\nn2\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/other.txt"), "o\n")

            val add = runKg(repo, "add", "-N", "new.txt", "dir/other.txt")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals("", add.stdoutText())
            assertEquals("", add.stderr)

            val stage = git(repo, "ls-files", "-s")
            assertTrue(
                stage.contains("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391 0\tnew.txt"),
                stage
            )
            assertTrue(
                stage.contains("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391 0\tdir/other.txt"),
                stage
            )

            // Git reads the index as intent-to-add: unstaged new files only.
            assertEquals(
                " A dir/other.txt\n A new.txt\n",
                git(repo, "status", "--porcelain=v1")
            )
            assertEquals("", git(repo, "diff", "--cached", "--name-only"))
            assertTrue(
                runKg(repo, "diff", "--name-only").stdoutText().contains("new.txt")
            )
            // A commit does not silently include intent-to-add entries.
            val commit = runKg(repo, "commit", "-m", "nothing staged")
            assertEquals(1, commit.exitCode, commit.stderr)

            // A later normal add clears the flag and stages the content.
            val normal = runKg(repo, "add", "new.txt")
            assertEquals(0, normal.exitCode, normal.stderr)
            assertEquals("A  new.txt\n", git(repo, "status", "--porcelain=v1", "new.txt"))
            assertTrue(!git(repo, "ls-files", "-s", "new.txt").contains("e69de29"))

            // Pathspec typos and ignored paths are reported like git.
            val missing = runKg(repo, "add", "-N", "missing.txt")
            assertEquals(128, missing.exitCode)
            assertTrue(
                missing.stderr.contains("pathspec 'missing.txt' did not match any files"),
                missing.stderr
            )
            Files.writeString(repo.resolve(".gitignore"), "ignored.log\n")
            Files.writeString(repo.resolve("ignored.log"), "x\n")
            val ignored = runKg(repo, "add", "-N", "ignored.log")
            assertEquals(1, ignored.exitCode)
            assertTrue(ignored.stderr.contains("ignored.log"), ignored.stderr)
        }
    }

}
