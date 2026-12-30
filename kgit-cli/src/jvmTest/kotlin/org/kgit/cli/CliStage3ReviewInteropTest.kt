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
 * Review follow-up interoperability: merge abort, reset state, revision ranges,
 * combined diffs and upstream-aware branch deletion compared with Git 2.56.
 */
@MutationTest
class CliStage3ReviewInteropTest {
    private fun env(epoch: Long): Map<String, String> = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@$epoch +0000",
        "GIT_COMMITTER_DATE" to "@$epoch +0000"
    )

    private fun gitRun(repo: Path, epoch: Long, vararg args: String): GitResult =
        runGit(repo, *args, environment = env(epoch))

    private fun kg(repo: Path, epoch: Long, vararg args: String): CliResult =
        runKg(repo, *args, env = env(epoch))

    private fun gitOk(repo: Path, epoch: Long, vararg args: String): String {
        val result = gitRun(repo, epoch, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun commitAll(repo: Path, epoch: Long, message: String): String {
        gitOk(repo, epoch, "add", "-A")
        gitOk(repo, epoch, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, epoch, "rev-parse", "HEAD").trim()
    }

    private fun write(repo: Path, path: String, text: String) {
        Files.createDirectories(repo.resolve(path).parent)
        Files.writeString(repo.resolve(path), text)
    }

    private fun init(repo: Path) {
        initGitRepository(repo)
    }

    private fun withPair(block: (Path, Path) -> Unit) {
        withTempDir { root ->
            val repo = root.resolve("kgit")
            val reference = root.resolve("git")
            Files.createDirectories(repo)
            block(repo, reference)
        }
    }

    private fun copyRepo(from: Path, to: Path) {
        Files.walk(from).use { stream ->
            stream.forEach { source ->
                if (!Files.isDirectory(source) && !Files.isRegularFile(source)) return@forEach
                val relative = from.relativize(source)
                val target = to.resolve(relative)
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(
                        source,
                        target,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                }
            }
        }
    }

    @Test
    fun symmetricRangesMatchGitForTagsOmittedEndpointsAndCrissCross() {
        withTempDir { repo ->
            init(repo)
            write(repo, "base.txt", "base\n")
            commitAll(repo, 1700000000, "base")
            gitOk(repo, 1700000100, "checkout", "-q", "-b", "left")
            write(repo, "left.txt", "left\n")
            val left = commitAll(repo, 1700000100, "left")
            gitOk(repo, 1700000200, "checkout", "-q", "main")
            gitOk(repo, 1700000200, "checkout", "-q", "-b", "right")
            write(repo, "right.txt", "right\n")
            val right = commitAll(repo, 1700000200, "right")
            gitOk(repo, 1700000300, "tag", "-a", "-m", "right tag", "right-tag", right)

            gitOk(repo, 1700000300, "checkout", "-q", "left")
            gitOk(repo, 1700000300, "merge", "--no-ff", "-q", "-m", "merge right", "right")
            val first = gitOk(repo, 1700000300, "rev-parse", "HEAD").trim()
            gitOk(repo, 1700000400, "checkout", "-q", "-b", "right2", "right")
            gitOk(repo, 1700000400, "merge", "--no-ff", "-q", "-m", "merge left", "left")
            val second = gitOk(repo, 1700000400, "rev-parse", "HEAD").trim()
            gitOk(repo, 1700000500, "tag", "-a", "-m", "first tag", "first-tag", first)

            val ranges = listOf(
                "main...right",
                "right...main",
                "right-tag...main",
                "main...right-tag",
                "..right",
                "main..",
                "...right",
                "main...",
                "$second...$first",
                "$first...$second"
            )
            for (range in ranges) {
                val expected = gitRun(repo, 1700000600, "rev-parse", range)
                val actual = kg(repo, 1700000600, "rev-parse", range)
                assertEquals(expected.exitCode, actual.exitCode, "rev-parse exit $range")
                assertContentEquals(
                    expected.stdout,
                    actual.stdout,
                    "rev-parse $range: ${actual.stderr}"
                )
                val expectedLog = gitRun(repo, 1700000600, "log", "--format=%H", range)
                val actualLog = kg(repo, 1700000600, "log", "--format=%H", range)
                assertEquals(expectedLog.exitCode, actualLog.exitCode, "log exit $range")
                assertEquals(
                    expectedLog.stdoutText().lines().filter { it.isNotBlank() },
                    actualLog.stdoutText().lines().filter { it.isNotBlank() },
                    "log $range"
                )
                val expectedDiff = gitRun(repo, 1700000600, "diff", "--no-color", range)
                val actualDiff = kg(repo, 1700000600, "diff", "--no-color", range)
                assertEquals(expectedDiff.exitCode, actualDiff.exitCode, "diff exit $range")
                assertContentEquals(
                    expectedDiff.stdout,
                    actualDiff.stdout,
                    "diff $range: ${actualDiff.stderr}"
                )
            }

            // The annotated tag object itself must never be walked as a commit.
            val tagLog = kg(repo, 1700000600, "log", "--format=%H", "right-tag..main")
            assertFalse(tagLog.stdoutText().contains(right), tagLog.stdoutText())

            for (range in listOf("main...right", "..right")) {
                val expected = gitRun(repo, 1700000600, "rev-parse", "--short", range)
                val actual = kg(repo, 1700000600, "rev-parse", "--short", range)
                assertEquals(expected.exitCode, actual.exitCode, "--short $range")
                // kGit rejects a --short range before printing partial hashes.
                assertEquals("", actual.stdoutText(), "--short $range: ${actual.stderr}")
                assertTrue(
                    actual.stderr.contains("Needed a single revision"),
                    actual.stderr
                )
            }
        }
    }

    @Test
    fun mergeRangeArgumentsAreRejectedWithoutStateChanges() {
        withTempDir { repo ->
            init(repo)
            write(repo, "f.txt", "base\n")
            commitAll(repo, 1700000000, "base")
            gitOk(repo, 1700000100, "checkout", "-q", "-b", "side")
            write(repo, "f.txt", "side\n")
            commitAll(repo, 1700000100, "side")
            gitOk(repo, 1700000200, "checkout", "-q", "main")
            write(repo, "f.txt", "main\n")
            commitAll(repo, 1700000200, "main")
            val head = gitOk(repo, 1700000300, "rev-parse", "HEAD").trim()
            val index = gitOk(repo, 1700000300, "ls-files", "-s")

            for (range in listOf("main..side", "main...side", "..side", "side..")) {
                val result = kg(repo, 1700000300, "merge", range)
                assertEquals(1, result.exitCode, "$range: ${result.stderr}")
                assertTrue(result.stderr.contains("not something we can merge"), result.stderr)
                assertEquals(head, gitOk(repo, 1700000300, "rev-parse", "HEAD").trim())
                assertEquals(index, gitOk(repo, 1700000300, "ls-files", "-s"))
                assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
                assertFalse(Files.exists(repo.resolve(".git/ORIG_HEAD")))
            }
        }
    }

    @Test
    fun mergeAbortPreservesUnrelatedEditsAndMatchesGit() {
        withPair { repo, reference ->
            init(repo)
            write(repo, "f.txt", "a\nb\nc\n")
            write(repo, "keep.txt", "keep\n")
            commitAll(repo, 1700000000, "base")
            gitOk(repo, 1700000100, "checkout", "-q", "-b", "side")
            write(repo, "f.txt", "a\nSIDE\nc\n")
            commitAll(repo, 1700000100, "side")
            gitOk(repo, 1700000200, "checkout", "-q", "main")
            write(repo, "f.txt", "a\nMAIN\nc\n")
            commitAll(repo, 1700000200, "main")
            copyRepo(repo, reference)

            assertEquals(1, kg(repo, 1700000300, "merge", "side").exitCode)
            assertEquals(1, gitRun(reference, 1700000300, "merge", "side").exitCode)
            write(repo, "keep.txt", "edited after merge\n")
            write(reference, "keep.txt", "edited after merge\n")
            write(repo, "f.txt", "resolved only in worktree\n")
            write(reference, "f.txt", "resolved only in worktree\n")

            val actual = kg(repo, 1700000400, "merge", "--abort")
            val expected = gitRun(reference, 1700000400, "merge", "--abort")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(
                gitOk(reference, 1700000400, "status", "--porcelain"),
                gitOk(repo, 1700000400, "status", "--porcelain")
            )
            assertEquals(
                Files.readString(reference.resolve("keep.txt")),
                Files.readString(repo.resolve("keep.txt"))
            )
            assertEquals("a\nMAIN\nc\n", Files.readString(repo.resolve("f.txt")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MSG")))
            assertEquals(
                gitOk(reference, 1700000400, "reflog", "-1", "--format=%gs"),
                gitOk(repo, 1700000400, "reflog", "-1", "--format=%gs")
            )
        }
    }

    @Test
    fun diffUnmergedPathsMatchGitForContentAndAddAddConflicts() {
        withPair { repo, reference ->
            init(repo)
            write(repo, "f.txt", "a\nb\nc\n")
            write(repo, "del.txt", "del\n")
            write(repo, "md.txt", "base\n")
            write(repo, "dm.txt", "base\n")
            commitAll(repo, 1700000000, "base")
            gitOk(repo, 1700000100, "checkout", "-q", "-b", "side")
            write(repo, "f.txt", "a\nTHEIRS\nc\n")
            Files.delete(repo.resolve("del.txt"))
            write(repo, "md.txt", "theirs-md\n")
            Files.delete(repo.resolve("dm.txt"))
            write(repo, "aa.txt", "theirs-add\n")
            commitAll(repo, 1700000100, "side")
            gitOk(repo, 1700000200, "checkout", "-q", "main")
            write(repo, "f.txt", "a\nOURS\nc\n")
            write(repo, "del.txt", "ours-del\n")
            Files.delete(repo.resolve("md.txt"))
            write(repo, "dm.txt", "ours-dm\n")
            write(repo, "aa.txt", "ours-add\n")
            commitAll(repo, 1700000200, "main")
            copyRepo(repo, reference)

            assertEquals(1, kg(repo, 1700000300, "merge", "side").exitCode)
            assertEquals(1, gitRun(reference, 1700000300, "merge", "side").exitCode)

            val expected = gitRun(reference, 1700000400, "diff", "--no-color")
            val actual = kg(repo, 1700000400, "diff", "--no-color")
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertContentEquals(
                expected.stdout,
                actual.stdout,
                "worktree diff\n-- expected --\n${expected.stdoutText()}" +
                    "\n-- actual --\n${actual.stdoutText()}"
            )

            val expectedCached = gitRun(reference, 1700000400, "diff", "--cached", "--no-color")
            val actualCached = kg(repo, 1700000400, "diff", "--cached", "--no-color")
            assertEquals(expectedCached.exitCode, actualCached.exitCode, actualCached.stderr)
            assertContentEquals(
                expectedCached.stdout,
                actualCached.stdout,
                "cached diff\n${actualCached.stdoutText()}"
            )
        }
    }

    @Test
    fun resetDuringConflictWritesGitReadableOrigHeadAndClearsMergeParents() {
        withTempDir { repo ->
            init(repo)
            write(repo, "f.txt", "a\nb\nc\n")
            commitAll(repo, 1700000000, "base")
            gitOk(repo, 1700000100, "checkout", "-q", "-b", "side")
            write(repo, "f.txt", "a\nSIDE\nc\n")
            commitAll(repo, 1700000100, "side")
            gitOk(repo, 1700000200, "checkout", "-q", "main")
            write(repo, "f.txt", "a\nMAIN\nc\n")
            commitAll(repo, 1700000200, "main")
            assertEquals(1, kg(repo, 1700000300, "merge", "side").exitCode)
            val before = gitOk(repo, 1700000300, "rev-parse", "HEAD").trim()

            val reset = kg(repo, 1700000400, "reset", "--hard", "HEAD")
            assertEquals(0, reset.exitCode, reset.stderr)
            assertEquals(before, gitOk(repo, 1700000400, "rev-parse", "ORIG_HEAD").trim())
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MSG")))
            assertEquals("", gitOk(repo, 1700000400, "ls-files", "-u"))
            write(repo, "after.txt", "after\n")
            assertEquals(0, kg(repo, 1700000400, "add", "after.txt").exitCode)

            val commit = kg(
                repo,
                1700000500,
                "commit", "-m", "after reset"
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            val parents = gitOk(repo, 1700000500, "rev-list", "--parents", "-n", "1", "HEAD")
                .trim()
                .split(" ")
                .drop(1)
            assertEquals(1, parents.size, parents.toString())
        }
    }

    @Test
    fun branchDeletionUsesConfiguredUpstreamInBothDirections() {
        withTempDir { repo ->
            init(repo)
            write(repo, "base.txt", "base\n")
            commitAll(repo, 1700000000, "base")
            gitOk(repo, 1700000100, "checkout", "-q", "-b", "up")
            write(repo, "up.txt", "up\n")
            commitAll(repo, 1700000100, "up")

            gitOk(repo, 1700000200, "checkout", "-q", "main")
            gitOk(repo, 1700000200, "checkout", "-q", "-b", "feat")
            write(repo, "feat.txt", "feat\n")
            commitAll(repo, 1700000200, "feat")
            gitOk(repo, 1700000300, "checkout", "-q", "up")
            gitOk(repo, 1700000300, "merge", "--no-ff", "-q", "-m", "merge feat", "feat")
            gitOk(repo, 1700000300, "config", "branch.feat.remote", ".")
            gitOk(repo, 1700000300, "config", "branch.feat.merge", "refs/heads/up")
            gitOk(repo, 1700000300, "checkout", "-q", "main")

            val deleted = kg(repo, 1700000400, "branch", "-d", "feat")
            assertEquals(0, deleted.exitCode, deleted.stderr)
            assertTrue(deleted.stderr.contains("merged to"), deleted.stderr)
            assertTrue(gitRun(repo, 1700000400, "rev-parse", "--verify", "refs/heads/feat")
                .exitCode != 0)

            // Reachable from HEAD but not from the configured upstream.
            gitOk(repo, 1700000400, "checkout", "-q", "-b", "feat2", "up")
            write(repo, "feat2.txt", "feat2\n")
            commitAll(repo, 1700000400, "feat2")
            gitOk(repo, 1700000400, "checkout", "-q", "main")
            gitOk(repo, 1700000400, "merge", "--ff-only", "-q", "feat2")
            gitOk(repo, 1700000400, "config", "branch.feat2.remote", ".")
            gitOk(repo, 1700000400, "config", "branch.feat2.merge", "refs/heads/up")

            val refused = kg(repo, 1700000500, "branch", "-d", "feat2")
            assertEquals(1, refused.exitCode, refused.stderr)
            assertTrue(refused.stderr.contains("not fully merged"), refused.stderr)
            assertEquals(
                0,
                gitRun(repo, 1700000500, "rev-parse", "--verify", "refs/heads/feat2").exitCode
            )
        }
    }
}
