package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/** `diff --exit-code` / `--quiet` must follow Git's output and exit status. */
@MutationTest
class CliDiffExitCodeInteropTest {
    @Test
    fun diffExitCodeAndQuietMatchGitForEveryDiffForm() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo, "f.txt", "a\n")
            commitFile(repo, "g.txt", "g\n", "second")

            // No differences: both options exit 0 and print nothing.
            assertSameAsGit(repo, "diff", "--exit-code")
            assertSameAsGit(repo, "diff", "--quiet")
            assertSameAsGit(repo, "diff", "--cached", "--exit-code")
            assertSameAsGit(repo, "diff", "HEAD~1", "HEAD", "--exit-code")

            Files.writeString(repo.resolve("f.txt"), "b\n")

            assertSameAsGit(repo, "diff", "--exit-code")
            assertSameAsGit(repo, "diff", "--quiet")
            assertSameAsGit(repo, "diff", "--quiet", "--exit-code")
            assertSameAsGit(repo, "diff", "--exit-code", "--quiet")
            assertSameAsGit(repo, "diff", "--stat", "--exit-code")
            assertSameAsGit(repo, "diff", "--name-only", "--exit-code")
            assertSameAsGit(repo, "diff", "--name-status", "--exit-code")
            assertSameAsGit(repo, "diff", "HEAD", "--exit-code")
            assertSameAsGit(repo, "diff", "HEAD", "--quiet")

            git(repo, "add", "f.txt")
            assertSameAsGit(repo, "diff", "--cached", "--exit-code")
            assertSameAsGit(repo, "diff", "--cached", "--quiet")

            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "change")
            assertSameAsGit(repo, "diff", "HEAD~1", "HEAD", "--exit-code")
            assertSameAsGit(repo, "diff", "HEAD~1", "HEAD", "--quiet")

            // Without the options a difference still exits 0, as in Git.
            assertSameAsGit(repo, "diff", "HEAD~1", "HEAD")
        }
    }

    @Test
    fun quietSuppressesOutputButExitCodeStillReportsDifferences() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo)
            Files.writeString(repo.resolve("hello.txt"), "changed\n")

            val result = runKg(repo, "diff", "--quiet")

            assertEquals(1, result.exitCode, result.stderr)
            assertTrue(result.stdout.isEmpty(), "expected no output, got '${result.stdoutText()}'")
            assertEquals("", result.stderr)
        }
    }

    private fun assertSameAsGit(repo: java.nio.file.Path, vararg args: String) {
        val expected = runGit(repo, *args)
        val actual = runKg(repo, *args)
        assertEquals(expected.exitCode, actual.exitCode, "exit for ${args.joinToString(" ")}: ${actual.stderr}")
        assertContentEquals(expected.stdout, actual.stdout, "stdout for ${args.joinToString(" ")}")
    }
}
