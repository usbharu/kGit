package org.kgit.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage3CUnitTest {
    @Test
    fun mergeRequiresATargetAndRejectsMutuallyExclusiveOptions() {
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)

            val missing = runKg(repo, "merge")
            assertEquals(129, missing.exitCode)
            assertTrue(missing.stderr.contains("usage:"), missing.stderr)

            val contradictory = runKg(repo, "merge", "--no-ff", "--ff-only", "HEAD")
            assertEquals(128, contradictory.exitCode, contradictory.stderr)
            assertTrue(
                contradictory.stderr.contains("cannot be used together"),
                contradictory.stderr
            )

            val unknown = runKg(repo, "merge", "--octopus", "HEAD")
            assertEquals(129, unknown.exitCode, unknown.stderr)
            assertTrue(unknown.stderr.contains("unknown option"), unknown.stderr)
            assertTrue(unknown.stderr.contains("usage: kgit merge"), unknown.stderr)
        }
    }

    @Test
    fun abortWithoutMergeStateFailsAndAbortCannotTakeATarget() {
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)

            val missing = runKg(repo, "merge", "--abort")
            assertEquals(128, missing.exitCode, missing.stderr)
            assertTrue(missing.stderr.contains("MERGE_HEAD"), missing.stderr)

            val combined = runKg(repo, "merge", "--abort", "main")
            assertEquals(128, combined.exitCode, combined.stderr)
            assertTrue(combined.stderr.contains("--abort"), combined.stderr)
        }
    }

    @Test
    fun noCommitLeavesMergeStateForTheNextCommit() {
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo, "f.txt", "a\nb\nc\n", "base")
            git(repo, "checkout", "-q", "-b", "side")
            commitFile(repo, "f.txt", "a\nb\nC\n", "side")
            git(repo, "checkout", "-q", "main")
            commitFile(repo, "f.txt", "A\nb\nc\n", "main")

            val merged = runKg(repo, "merge", "--no-commit", "side")
            assertEquals(0, merged.exitCode, merged.stderr)
            assertTrue(
                merged.stderr.contains(
                    "Automatic merge went well; stopped before committing as requested"
                ),
                merged.stderr
            )
            assertTrue(java.nio.file.Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertEquals("A\nb\nC\n", java.nio.file.Files.readString(repo.resolve("f.txt")))
            assertEquals(1, git(repo, "status", "--porcelain").count { it == '\n' })

            val committed = runKg(repo, "commit")
            assertEquals(0, committed.exitCode, committed.stderr)
            assertEquals(
                2,
                git(repo, "log", "-1", "--format=%P").trim().split(' ').size
            )
            assertTrue(!java.nio.file.Files.exists(repo.resolve(".git/MERGE_HEAD")))
        }
    }
}
