package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Checkout and reset must treat skip-worktree paths as outside the working
 * tree. The repository is prepared with the real Git CLI so the index flags and
 * index version come from Git, then kGit mutates it and Git verifies the result.
 */
@MutationTest
class SkipWorktreeInteropTest {
    @Test
    fun resetHardLeavesSkipWorktreePathsAbsentAndKeepsTheirFlags() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("deep"))
            Files.writeString(repo.resolve("a.txt"), "a\n")
            Files.writeString(repo.resolve("f"), "one\n")
            Files.writeString(repo.resolve("deep/x"), "one\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(repo, "update-index", "--index-version", "3")
            git(repo, "update-index", "--skip-worktree", "f", "deep/x")
            val indexBefore = git(repo, "ls-files", "-s")
            Files.delete(repo.resolve("f"))
            Files.delete(repo.resolve("deep/x"))

            val reset = runKg(repo, "reset", "--hard")

            assertEquals(0, reset.exitCode, reset.stderr)
            assertFalse(Files.exists(repo.resolve("f")))
            assertFalse(Files.exists(repo.resolve("deep/x")))
            assertEquals(indexBefore, git(repo, "ls-files", "-s"))
            val listed = git(repo, "ls-files", "-t")
            assertTrue("S f" in listed.lineSequence(), listed)
            assertTrue("S deep/x" in listed.lineSequence(), listed)
            assertEquals("", git(repo, "status", "--porcelain"))
            val status = runKg(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun checkoutAndPathCheckoutPreserveSkipWorktreeLocalContent() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "base\n")
            Files.writeString(repo.resolve("f"), "one\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(repo, "checkout", "-q", "-b", "other")
            Files.writeString(repo.resolve("a.txt"), "other\n")
            Files.writeString(repo.resolve("f"), "two\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "other")
            git(repo, "checkout", "-q", "main")
            git(repo, "update-index", "--index-version", "3")
            git(repo, "update-index", "--skip-worktree", "f")
            Files.writeString(repo.resolve("f"), "local\n")

            val checkout = runKg(repo, "checkout", "other")

            assertEquals(0, checkout.exitCode, checkout.stderr)
            assertEquals("other\n", Files.readString(repo.resolve("a.txt")))
            assertEquals("local\n", Files.readString(repo.resolve("f")))
            assertTrue("S f" in git(repo, "ls-files", "-t").lineSequence())
            assertEquals("", git(repo, "status", "--porcelain"))
            assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())

            Files.writeString(repo.resolve("a.txt"), "dirty\n")
            val pathCheckout = runKg(repo, "checkout", "--", ".")

            assertEquals(0, pathCheckout.exitCode, pathCheckout.stderr)
            assertEquals("other\n", Files.readString(repo.resolve("a.txt")))
            assertEquals("local\n", Files.readString(repo.resolve("f")))
            assertTrue("S f" in git(repo, "ls-files", "-t").lineSequence())
            assertEquals("", git(repo, "status", "--porcelain"))
            assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun resetHardRestoresAssumeUnchangedContentAndKeepsTheFlag() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("f"), "one\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(repo, "update-index", "--assume-unchanged", "f")
            Files.writeString(repo.resolve("f"), "local\n")

            val reset = runKg(repo, "reset", "--hard")

            assertEquals(0, reset.exitCode, reset.stderr)
            assertEquals("one\n", Files.readString(repo.resolve("f")))
            val listed = git(repo, "ls-files", "-v")
            assertTrue("h f" in listed.lineSequence(), listed)
            assertEquals("", git(repo, "status", "--porcelain"))
            assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())
        }
    }
}
