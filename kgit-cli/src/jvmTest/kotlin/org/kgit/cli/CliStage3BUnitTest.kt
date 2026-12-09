package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage3BUnitTest {
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_DATE" to "@1700000000 +0900"
    )

    private fun kg(repo: java.nio.file.Path, vararg args: String): CliResult =
        runKg(repo, *args, env = env)

    private fun initWithCommit(repo: java.nio.file.Path): String {
        assertEquals(0, kg(repo, "init", "-q", "-b", "main").exitCode)
        Files.writeString(repo.resolve("a.txt"), "a\n")
        assertEquals(0, kg(repo, "add", ".").exitCode)
        val commit = kg(repo, "commit", "-m", "initial")
        assertEquals(0, commit.exitCode, commit.stderr)
        return kg(repo, "rev-parse", "HEAD").stdoutText().trim()
    }

    @Test
    fun checkoutAndSwitchUseGitLikeErrorsAndExitCodes() {
        withTempDir { repo ->
            initWithCommit(repo)
            val missing = kg(repo, "checkout", "missing")
            assertEquals(1, missing.exitCode)
            assertTrue(missing.stderr.startsWith("error: pathspec"), missing.stderr)

            val wrongSwitch = kg(repo, "switch", "HEAD~0")
            assertEquals(128, wrongSwitch.exitCode)
            assertTrue(wrongSwitch.stderr.contains("a branch is expected"), wrongSwitch.stderr)

            val noTarget = kg(repo, "checkout", "--detach")
            assertEquals(129, noTarget.exitCode, noTarget.stderr)

            val noPath = kg(repo, "checkout", "--", "missing")
            assertEquals(1, noPath.exitCode)
            assertTrue(noPath.stderr.contains("did not match any file(s)"), noPath.stderr)

            val quiet = kg(repo, "checkout", "-q", "-b", "quiet-branch")
            assertEquals(0, quiet.exitCode, quiet.stderr)
            assertEquals("", quiet.stderr)
        }
    }

    @Test
    fun branchErrorsAndListingUseGitLikeExitCodes() {
        withTempDir { repo ->
            initWithCommit(repo)
            assertEquals(0, kg(repo, "branch", "alpha").exitCode)
            assertEquals("  alpha\n* main\n", kg(repo, "branch").stdoutText())

            val current = kg(repo, "branch", "-d", "main")
            assertEquals(1, current.exitCode)
            assertTrue(current.stderr.contains("used by worktree"), current.stderr)

            val missing = kg(repo, "branch", "-d", "missing")
            assertEquals(1, missing.exitCode)
            assertTrue(missing.stderr.contains("not found"), missing.stderr)

            val forceCurrent = kg(repo, "branch", "-f", "main", "HEAD")
            assertEquals(128, forceCurrent.exitCode)
            assertTrue(forceCurrent.stderr.contains("used by worktree"), forceCurrent.stderr)

            val invalid = kg(repo, "branch", "bad..name")
            assertEquals(128, invalid.exitCode)
            assertTrue(invalid.stderr.startsWith("fatal: "), invalid.stderr)
        }
    }

    @Test
    fun tagErrorsAndAnnotatedMessageRules() {
        withTempDir { repo ->
            initWithCommit(repo)
            assertEquals(0, kg(repo, "tag", "light").exitCode)
            assertEquals("light\n", kg(repo, "tag").stdoutText())
            assertEquals("commit\n", kg(repo, "cat-file", "-t", "light").stdoutText())

            val duplicate = kg(repo, "tag", "light", "HEAD")
            assertEquals(128, duplicate.exitCode)
            assertTrue(duplicate.stderr.contains("already exists"), duplicate.stderr)

            val noMessage = kg(repo, "tag", "-a", "ann")
            assertEquals(128, noMessage.exitCode)
            assertTrue(noMessage.stderr.contains("message"), noMessage.stderr)

            val implied = kg(repo, "tag", "-m", "message", "implied")
            assertEquals(0, implied.exitCode, implied.stderr)
            assertEquals("tag\n", kg(repo, "cat-file", "-t", "implied").stdoutText())
            assertTrue(
                kg(repo, "cat-file", "-p", "implied").stdoutText().contains("message")
            )

            val missing = kg(repo, "tag", "-d", "missing")
            assertEquals(1, missing.exitCode)
            assertTrue(missing.stderr.contains("not found"), missing.stderr)

            val invalid = kg(repo, "tag", "bad..name")
            assertEquals(128, invalid.exitCode)
            assertTrue(invalid.stderr.contains("not a valid tag name"), invalid.stderr)

            assertEquals("implied\nlight\n", kg(repo, "tag", "-l").stdoutText())
            assertEquals("implied\n", kg(repo, "tag", "-l", "imp*").stdoutText())
        }
    }

    @Test
    fun resetReportsUnknownRevisionsAndBareRepositoriesFailCleanlyForCheckout() {
        withTempDir { repo ->
            initWithCommit(repo)
            val missing = kg(repo, "reset", "missing")
            assertEquals(128, missing.exitCode)
            assertTrue(missing.stderr.contains("Failed to resolve"), missing.stderr)

            val bareRoot = Files.createDirectories(repo.resolve("bare.git"))
            assertEquals(0, kg(bareRoot, "init", "-q", "--bare").exitCode)
            val checkout = kg(bareRoot, "checkout", "main")
            assertEquals(128, checkout.exitCode)
            assertTrue(checkout.stderr.contains("work tree"), checkout.stderr)
        }
    }

    @Test
    fun checkoutWritesHeadReflogAndQuietSuppressesOnlyInformationalOutput() {
        withTempDir { repo ->
            val initial = initWithCommit(repo)
            assertEquals(0, kg(repo, "branch", "other").exitCode)
            val switched = kg(repo, "checkout", "other")
            assertEquals(0, switched.exitCode, switched.stderr)
            assertTrue(switched.stderr.contains("Switched to branch 'other'"), switched.stderr)
            val reflog = Files.readString(repo.resolve(".git/logs/HEAD"))
            assertTrue(reflog.contains("checkout: moving from main to other"), reflog)
            assertEquals(initial, kg(repo, "rev-parse", "HEAD").stdoutText().trim())

            val already = kg(repo, "checkout", "other")
            assertTrue(already.stderr.contains("Already on 'other'"), already.stderr)
            val quiet = kg(repo, "checkout", "-q", "main")
            assertEquals(0, quiet.exitCode, quiet.stderr)
            assertEquals("", quiet.stderr)
        }
    }
}
