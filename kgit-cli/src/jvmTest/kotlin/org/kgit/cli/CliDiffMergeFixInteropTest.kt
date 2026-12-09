package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/** CLI-level coverage for conflict diffs and merge-state edge cases. */
@MutationTest
class CliDiffMergeFixInteropTest {
    @Test
    fun diffHeadDuringConflictsMatchesGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            write(repo, "f.txt", "a\nb\nc\n")
            write(repo, "md.txt", "base\n")
            write(repo, "dm.txt", "base\n")
            commit(repo, "base")
            git(repo, "checkout", "-q", "-b", "side")
            write(repo, "f.txt", "a\nTHEIRS\nc\n")
            Files.delete(repo.resolve("md.txt"))
            write(repo, "dm.txt", "theirs-dm\n")
            commit(repo, "side")
            git(repo, "checkout", "-q", "main")
            write(repo, "f.txt", "a\nOURS\nc\n")
            write(repo, "md.txt", "ours-md\n")
            Files.delete(repo.resolve("dm.txt"))
            commit(repo, "main")

            val merge = runKg(repo, "merge", "side")
            assertEquals(1, merge.exitCode, merge.stderr)

            val actual = runKg(repo, "diff", "HEAD", "--no-color")
            val expected = runGit(repo, "diff", "HEAD", "--no-color")
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertContentEquals(expected.stdout, actual.stdout, actual.stdoutText())
            assertTrue("+<<<<<<< HEAD" in actual.stdoutText(), actual.stdoutText())
            assertTrue("+theirs-dm" in actual.stdoutText(), actual.stdoutText())
        }
    }

    @Test
    fun mergeEmptyMessageFailsAndLeavesTheMergeUncommitted() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            write(repo, "f.txt", "a\nb\nc\nd\ne\n")
            commit(repo, "base")
            git(repo, "checkout", "-q", "-b", "side")
            write(repo, "f.txt", "A\nb\nc\nd\ne\n")
            commit(repo, "side")
            git(repo, "checkout", "-q", "main")
            write(repo, "f.txt", "a\nb\nc\nd\nE\n")
            commit(repo, "main")
            val head = git(repo, "rev-parse", "HEAD").trim()

            val result = runKg(repo, "merge", "-m", "", "side")

            assertEquals(1, result.exitCode, result.stderr)
            assertTrue("error: Empty commit message." in result.stderr, result.stderr)
            assertEquals(head, git(repo, "rev-parse", "HEAD").trim())
            assertTrue(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertEquals("A\nb\nc\nd\nE\n", Files.readString(repo.resolve("f.txt")))
            assertEquals("\n", Files.readString(repo.resolve(".git/MERGE_MSG")))
            assertEquals("M  f.txt\n", git(repo, "status", "--porcelain"))
        }
    }

    @Test
    fun unrelatedDirtyFileSurvivesAFastForwardMerge() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            write(repo, "f.txt", "base\n")
            write(repo, "u.txt", "u\n")
            commit(repo, "base")
            git(repo, "checkout", "-q", "-b", "side")
            write(repo, "side.txt", "side\n")
            commit(repo, "side")
            git(repo, "checkout", "-q", "main")
            write(repo, "u.txt", "dirty\n")

            val result = runKg(repo, "merge", "side")

            assertEquals(0, result.exitCode, result.stderr)
            assertEquals("dirty\n", Files.readString(repo.resolve("u.txt")))
            assertEquals("side\n", Files.readString(repo.resolve("side.txt")))
        }
    }

    private fun write(directory: Path, name: String, text: String) {
        Files.writeString(directory.resolve(name), text)
    }

    private fun commit(repo: Path, message: String) {
        git(repo, "add", "-A")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }
}
