package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage3AUnitTest {
    @Test
    fun diffWithoutChangesAndWithBadArguments() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            val empty = runKg(repo, "diff")
            assertEquals(0, empty.exitCode, empty.stderr)
            assertEquals("", empty.stdoutText())

            val unknownOption = runKg(repo, "diff", "--not-an-option")
            assertEquals(129, unknownOption.exitCode)
            assertTrue(unknownOption.stderr.startsWith("error: "), unknownOption.stderr)

            val missingRevision = runKg(repo, "diff", "no-such-revision")
            assertEquals(128, missingRevision.exitCode)
            assertTrue(missingRevision.stderr.startsWith("fatal: "), missingRevision.stderr)

            val unknownCachedRevision = runKg(repo, "diff", "--cached", "HEAD")
            assertEquals(128, unknownCachedRevision.exitCode)
        }
    }

    @Test
    fun diffTreatsAnExistingPathAsAPathAndAFailureAsARevision() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("tracked.txt"), "one\n")
            assertEquals(0, runKg(repo, "add", "tracked.txt").exitCode)
            Files.writeString(repo.resolve("tracked.txt"), "two\n")

            val pathOnly = runKg(repo, "diff", "tracked.txt")
            assertEquals(0, pathOnly.exitCode, pathOnly.stderr)
            assertTrue("-one" in pathOnly.stdoutText(), pathOnly.stdoutText())
            assertTrue("+two" in pathOnly.stdoutText(), pathOnly.stdoutText())

            val badRevision = runKg(repo, "diff", "missing-path-or-rev")
            assertEquals(128, badRevision.exitCode)
            assertTrue(badRevision.stderr.startsWith("fatal: "))
        }
    }

    @Test
    fun showAndLogRequireResolvableRevisions() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            assertEquals(128, runKg(repo, "show").exitCode)
            assertEquals(128, runKg(repo, "show", "HEAD").exitCode)
            assertEquals(128, runKg(repo, "show", "HEAD^..HEAD").exitCode)

            val log = runKg(repo, "log")
            assertEquals(128, log.exitCode)
            assertTrue(log.stderr.contains("does not have any commits"), log.stderr)

            val all = runKg(repo, "log", "--all")
            assertEquals(0, all.exitCode, all.stderr)
            assertEquals("", all.stdoutText())
        }
    }

    @Test
    fun worktreeDiffRequiresAWorkTreeButCachedDiffDoesNot() {
        withTempDir { root ->
            val bare = root.resolve("bare.git")
            assertEquals(0, runKg(root, "init", "-q", "--bare", bare.toString()).exitCode)

            val worktreeDiff = runKg(bare, "diff")
            assertEquals(128, worktreeDiff.exitCode)
            assertTrue(worktreeDiff.stderr.contains("work tree"), worktreeDiff.stderr)

            val cached = runKg(bare, "diff", "--cached")
            assertEquals(0, cached.exitCode, cached.stderr)
            assertEquals("", cached.stdoutText())
        }
    }

    @Test
    fun diffAcceptsSymmetricRanges() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(
                0,
                runKg(
                    repo, "commit", "-m", "first",
                    env = mapOf(
                        "GIT_AUTHOR_NAME" to "A",
                        "GIT_AUTHOR_EMAIL" to "a@example.com",
                        "GIT_COMMITTER_NAME" to "A",
                        "GIT_COMMITTER_EMAIL" to "a@example.com"
                    )
                ).exitCode
            )

            val result = runKg(repo, "diff", "HEAD...HEAD")
            assertEquals(0, result.exitCode, result.stderr)
            assertEquals("", result.stdoutText())
        }
    }
}
