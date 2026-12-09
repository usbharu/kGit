package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Compares `kgit rev-list` output with the Git CLI for the syntax kGit
 * implements: walks, ranges, ref selectors, limiting, formatting and paths.
 */
@MutationTest
class CliRevListInteropTest {
    private fun dateEnvironment(epoch: Long): Map<String, String> = mapOf(
        "GIT_AUTHOR_DATE" to "@$epoch +0000",
        "GIT_COMMITTER_DATE" to "@$epoch +0000"
    )

    private fun commitAt(repo: Path, epoch: Long, message: String) {
        val result = runGit(
            repo,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", message,
            environment = dateEnvironment(epoch)
        )
        check(result.exitCode == 0) {
            "git commit failed: ${result.stderr}"
        }
    }

    private fun mergeAt(repo: Path, epoch: Long, branch: String) {
        val result = runGit(
            repo,
            "merge", "-q", "--no-ff", branch, "-m", "merge $branch",
            environment = dateEnvironment(epoch)
        )
        check(result.exitCode == 0) {
            "git merge failed: ${result.stderr}"
        }
    }

    /**
     * History with a side branch and a merge:
     *
     * c1 (base.txt) -> c2 (main.txt) -> merge -> c4 (main.txt)
     *          \-> side (side.txt) -/
     *
     * Committer times are distinct so date order is not ambiguous.
     */
    private fun prepareMergeHistory(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("base.txt"), "base\n")
        git(repo, "add", ".")
        commitAt(repo, 1000, "c1")

        Files.writeString(repo.resolve("main.txt"), "one\n")
        git(repo, "add", ".")
        commitAt(repo, 1100, "c2")
        git(repo, "tag", "v-light")
        git(repo, "tag", "-a", "v-annotated", "-m", "annotated")
        git(repo, "update-ref", "refs/remotes/origin/main", "HEAD")

        git(repo, "checkout", "-q", "-b", "side", "HEAD~1")
        Files.writeString(repo.resolve("side.txt"), "side\n")
        git(repo, "add", ".")
        commitAt(repo, 1050, "side")
        git(repo, "branch", "feature")

        git(repo, "checkout", "-q", "main")
        mergeAt(repo, 1200, "side")
        Files.writeString(repo.resolve("main.txt"), "final\n")
        git(repo, "add", ".")
        commitAt(repo, 1300, "c4")
    }

    private fun prepareLinearHistory(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("a.txt"), "one\n")
        git(repo, "add", ".")
        commitAt(repo, 1000, "one")
        Files.writeString(repo.resolve("a.txt"), "two\n")
        git(repo, "add", ".")
        commitAt(repo, 1100, "two")
        Files.writeString(repo.resolve("b.txt"), "b\n")
        git(repo, "add", ".")
        commitAt(repo, 1200, "three")
    }

    private fun assertMatchesGit(repo: Path, vararg args: String) {
        val expected = runGit(repo, *args)
        val actual = runKg(repo, *args)
        val label = args.joinToString(" ")
        assertEquals(expected.exitCode, actual.exitCode, "$label: ${actual.stderr}")
        assertEquals(expected.stdoutText(), actual.stdoutText(), label)
    }

    @Test
    fun revListWalksLimitsAndParentsMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareMergeHistory(repo)

            for (args in listOf(
                arrayOf("rev-list", "HEAD"),
                arrayOf("rev-list", "--count", "HEAD"),
                arrayOf("rev-list", "--parents", "HEAD"),
                arrayOf("rev-list", "-n", "2", "HEAD"),
                arrayOf("rev-list", "--max-count=3", "HEAD"),
                arrayOf("rev-list", "--reverse", "HEAD"),
                // Git limits before reversing, so this must show the two
                // newest commits oldest-first.
                arrayOf("rev-list", "--reverse", "-n", "2", "HEAD"),
                arrayOf("rev-list", "--first-parent", "HEAD"),
                arrayOf("rev-list", "--count", "--first-parent", "HEAD"),
                arrayOf("rev-list", "--no-merges", "HEAD"),
                arrayOf("rev-list", "--merges", "HEAD"),
                arrayOf("rev-list", "--topo-order", "HEAD"),
                arrayOf("rev-list", "--date-order", "HEAD"),
                arrayOf("rev-list", "--abbrev-commit", "--parents", "HEAD"),
                arrayOf("rev-list", "--objects", "HEAD"),
                arrayOf("rev-list", "--objects", "--reverse", "HEAD"),
                arrayOf("rev-list", "--count", "--objects", "HEAD")
            )) {
                assertMatchesGit(repo, *args)
            }
        }
    }

    @Test
    fun revListRangesExclusionsAndRefSelectorsMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareMergeHistory(repo)

            for (args in listOf(
                arrayOf("rev-list", "HEAD~2..HEAD"),
                arrayOf("rev-list", "--count", "HEAD~2..HEAD"),
                arrayOf("rev-list", "HEAD", "^HEAD~2"),
                arrayOf("rev-list", "HEAD", "--not", "HEAD~2"),
                arrayOf("rev-list", "HEAD", "--not", "HEAD~2", "--not", "HEAD~1"),
                arrayOf("rev-list", "HEAD...feature"),
                arrayOf("rev-list", "--not", "HEAD~2..HEAD"),
                arrayOf("rev-list", "--all"),
                arrayOf("rev-list", "--count", "--all"),
                arrayOf("rev-list", "--branches"),
                arrayOf("rev-list", "--tags"),
                arrayOf("rev-list", "--remotes"),
                arrayOf("rev-list", "--count", "--not", "HEAD")
            )) {
                assertMatchesGit(repo, *args)
            }
        }
    }

    @Test
    fun revListAbbreviationsBoundariesAndObjectsMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareLinearHistory(repo)

            assertMatchesGit(repo, "rev-list", "--abbrev-commit", "HEAD")
            assertEquals(
                0,
                runGit(repo, "config", "core.abbrev", "10").exitCode
            )
            try {
                assertMatchesGit(repo, "rev-list", "--abbrev-commit", "HEAD")
                val configured = runGit(repo, "rev-list", "--abbrev-commit", "HEAD")
                val explicit = runKg(repo, "rev-list", "--abbrev-commit=10", "HEAD")
                assertEquals(configured.exitCode, explicit.exitCode)
                assertEquals(configured.stdoutText(), explicit.stdoutText())
            } finally {
                assertEquals(
                    0,
                    runGit(repo, "config", "--unset", "core.abbrev").exitCode
                )
            }
            assertMatchesGit(
                repo,
                "rev-list", "--abbrev-commit", "--no-abbrev-commit", "HEAD"
            )

            for (args in listOf(
                arrayOf("rev-list", "--objects", "HEAD"),
                arrayOf("rev-list", "--objects", "-n", "2", "HEAD"),
                arrayOf("rev-list", "--objects", "--parents", "-n", "2", "HEAD"),
                arrayOf("rev-list", "--objects", "--abbrev-commit", "-n", "1", "HEAD")
            )) {
                assertMatchesGit(repo, *args)
            }

            assertMatchesGit(repo, "rev-list", "--boundary", "HEAD~2..HEAD")
            assertMatchesGit(repo, "rev-list", "--boundary", "--reverse", "HEAD~2..HEAD")
            assertMatchesGit(repo, "rev-list", "--count", "--boundary", "HEAD~2..HEAD")
            assertMatchesGit(repo, "rev-list", "--objects-edge", "-n", "2", "HEAD~2..HEAD")
        }
    }

    @Test
    fun revListPathsAndFailuresMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareLinearHistory(repo)

            for (args in listOf(
                arrayOf("rev-list", "--count", "HEAD", "--", "a.txt"),
                arrayOf("rev-list", "HEAD", "--", "a.txt"),
                arrayOf("rev-list", "HEAD", "--", "b.txt"),
                arrayOf("rev-list", "HEAD", "--", "missing.txt"),
                arrayOf("rev-list", "--count", "HEAD", "--", "missing.txt"),
                arrayOf("rev-list", "--objects", "HEAD", "--", "a.txt")
            )) {
                assertMatchesGit(repo, *args)
            }

            val unknown = runKg(repo, "rev-list", "nonexistent")
            assertEquals(128, unknown.exitCode)
            assertEquals("", unknown.stdoutText())
            assertTrue(unknown.stderr.contains("unknown revision"), unknown.stderr)

            val unknownRange = runKg(repo, "rev-list", "HEAD..nonexistent")
            assertEquals(128, unknownRange.exitCode)

            // No revision input at all is a usage error, while an explicitly
            // empty result (an exclusion-only walk) exits successfully.
            assertEquals(129, runKg(repo, "rev-list").exitCode)
            val empty = runKg(repo, "rev-list", "--count", "--not", "HEAD")
            assertEquals(0, empty.exitCode)
            assertEquals("0\n", empty.stdoutText())
        }
    }
}
