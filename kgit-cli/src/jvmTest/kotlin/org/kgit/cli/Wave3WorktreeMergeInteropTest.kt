package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Interoperability coverage for the Wave 3 worktree, diff, merge and
 * attribute fixes (W2-08 .. W2-25), verified against the real git CLI.
 */
class Wave3WorktreeMergeInteropTest {
    private fun gitOk(repo: Path, vararg args: String): String {
        val result = runGit(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun initRepo(repo: Path) {
        Files.createDirectories(repo)
        gitOk(repo, "init", "-q", "-b", "main")
        gitOk(repo, "config", "user.name", "Alice")
        gitOk(repo, "config", "user.email", "alice@example.com")
        gitOk(repo, "config", "commit.gpgsign", "false")
    }

    private fun write(repo: Path, name: String, contents: String) {
        val target = repo.resolve(name)
        target.parent?.let { Files.createDirectories(it) }
        Files.writeString(target, contents)
    }

    private fun commit(repo: Path, message: String): String {
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }

    @Test
    fun mixedResetPreservesSkipWorktreeAndAssumeUnchangedFlags() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, "a.txt", "one\n")
            write(repo, "b.txt", "one\n")
            write(repo, "keep.txt", "keep\n")
            commit(repo, "one")
            write(repo, "a.txt", "two\n")
            write(repo, "b.txt", "two\n")
            commit(repo, "two")
            gitOk(repo, "update-index", "--skip-worktree", "a.txt")
            gitOk(repo, "update-index", "--assume-unchanged", "b.txt")
            write(repo, "a.txt", "local\n")

            val result = runKg(repo, "reset", "--mixed", "HEAD~1")

            assertEquals(0, result.exitCode, result.stderr)
            val listed = gitOk(repo, "ls-files", "-v")
            assertTrue("S a.txt" in listed.lineSequence(), listed)
            assertTrue(listed.lineSequence().any { it == "h b.txt" }, listed)
            assertEquals("", gitOk(repo, "status", "--porcelain").trim())
        }
    }
}
