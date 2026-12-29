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

}
