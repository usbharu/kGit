package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interoperability coverage for `status` pathspecs, porcelain v2, staged
 * case-only renames and the `ls-files` selector grouping rules.
 */
@MutationTest
class CliStatusPathspecV2InteropTest {
    private fun assertSameOutput(repo: Path, cwd: Path = repo, vararg args: String) {
        val expected = runGit(cwd, *args)
        val actual = runKg(cwd, *args)
        val command = args.joinToString(" ")
        assertEquals(expected.exitCode, actual.exitCode, "$command: ${actual.stderr}")
        assertEquals(
            normalizeGitStatusHintsForKgit(expected.stdoutText()),
            actual.stdoutText(),
            command
        )
    }

    private fun assertSameBytes(repo: Path, cwd: Path = repo, vararg args: String) {
        val expected = runGit(cwd, *args)
        val actual = runKg(cwd, *args)
        val command = args.joinToString(" ")
        assertEquals(expected.exitCode, actual.exitCode, "$command: ${actual.stderr}")
        assertContentEquals(expected.stdout, actual.stdout, command)
    }

    private fun commitAll(repo: Path, message: String) {
        git(repo, "add", ".")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

    @Test
    fun statusPathspecsMatchGitForEveryOutputFormat() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("dir/deep"))
            for ((path, content) in listOf(
                "keep.txt" to "keep\n",
                "changed.txt" to "one\n",
                "gone.txt" to "gone\n",
                "dir/changed.txt" to "one\n",
                "dir/deep/file.txt" to "one\n"
            )) {
                Files.writeString(repo.resolve(path), content)
            }
            commitAll(repo, "base")

            Files.writeString(repo.resolve("changed.txt"), "two\n")
            Files.writeString(repo.resolve("dir/changed.txt"), "two\n")
            Files.delete(repo.resolve("gone.txt"))
            Files.createDirectories(repo.resolve("u/sub"))
            Files.writeString(repo.resolve("u/a"), "a\n")
            Files.writeString(repo.resolve("u/sub/b"), "b\n")
            Files.writeString(repo.resolve("plain"), "plain\n")

            for (args in listOf(
                arrayOf("status", "--porcelain", "changed.txt"),
                arrayOf("status", "--short", "dir"),
                arrayOf("status", "--porcelain", "--", "changed.txt", "dir/changed.txt"),
                arrayOf("status", "--porcelain", "u"),
                arrayOf("status", "--porcelain", "u/a"),
                arrayOf("status", "--porcelain", "nope"),
                arrayOf("status", "--porcelain", "-b", "nope"),
                arrayOf("status", "--porcelain=v2", "--branch", "--", "dir"),
                arrayOf("status", "--porcelain=v2", "u/a"),
                arrayOf("status", "dir")
            )) {
                assertSameOutput(repo, repo, *args)
            }

            assertSameBytes(repo, repo, "status", "--porcelain", "-z", "--", "u")
            assertSameBytes(repo, repo, "status", "--porcelain=v2", "-z", "--", "u")

            // Paths are relative to the invocation directory and may climb out
            // of it while staying inside the repository.
            val dir = repo.resolve("dir")
            assertSameOutput(repo, dir, "status", "--porcelain", ".")
            assertSameOutput(repo, dir, "status", "--porcelain", "../changed.txt")
            assertSameOutput(repo, dir, "status", "--porcelain", "deep")
            assertSameOutput(repo, dir, "status", "--porcelain", "--", "..")
            assertSameOutput(repo, repo.resolve("dir/deep"), "status", "--porcelain", "../..")
        }
    }

    @Test
    fun statusPathspecMagicIsRejectedExplicitly() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            commitAll(repo, "base")

            val result = runKg(repo, "status", "--porcelain", ":(top)a.txt")
            assertEquals(128, result.exitCode)
            assertTrue(
                "pathspec magic is not supported yet" in result.stderr,
                result.stderr
            )
        }
    }

    @Test
    fun porcelainV2MatchesGitForChangedAndUntrackedPaths() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            for (path in listOf("modified.txt", "deleted.txt", "staged-delete.txt", "staged.txt")) {
                Files.writeString(repo.resolve(path), "one\n")
            }
            commitAll(repo, "base")

            Files.writeString(repo.resolve("modified.txt"), "two\n")
            Files.delete(repo.resolve("deleted.txt"))
            git(repo, "rm", "-q", "staged-delete.txt")
            Files.writeString(repo.resolve("staged.txt"), "staged\n")
            git(repo, "add", "staged.txt")
            Files.writeString(repo.resolve("added-then-modified.txt"), "added\n")
            git(repo, "add", "added-then-modified.txt")
            Files.writeString(repo.resolve("added-then-modified.txt"), "changed again\n")
            Files.createDirectories(repo.resolve("untracked/sub"))
            Files.writeString(repo.resolve("untracked/a"), "a\n")
            Files.writeString(repo.resolve("untracked/sub/b"), "b\n")
            Files.writeString(repo.resolve("top-untracked"), "u\n")
            Files.writeString(repo.resolve("intent-to-add.txt"), "intent\n")
            git(repo, "add", "-N", "intent-to-add.txt")

            assertSameOutput(repo, repo, "status", "--porcelain=v2", "--branch")
            assertSameOutput(repo, repo, "status", "--porcelain=2", "--branch")
            assertSameBytes(repo, repo, "status", "--porcelain=v2", "--branch", "-z")
            assertSameOutput(
                repo,
                repo,
                "status",
                "--porcelain=v2",
                "--branch",
                "modified.txt",
                "untracked/a"
            )
        }
    }

    @Test
    fun porcelainV2ReportsUpstreamAndAheadBehindCounts() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("tracked.txt"), "base\n")
            commitAll(repo, "base")
            val remote = root.resolve("remote.git")
            git(root, "init", "-q", "--bare", "-b", "main", remote.toString())
            git(repo, "remote", "add", "origin", remote.toString())
            git(repo, "push", "-q", "-u", "origin", "main")

            Files.writeString(repo.resolve("tracked.txt"), "local\n")
            commitAll(repo, "local")

            val peer = root.resolve("peer")
            git(root, "clone", "-q", remote.toString(), peer.toString())
            git(peer, "config", "user.name", "Alice")
            git(peer, "config", "user.email", "alice@example.com")
            Files.writeString(peer.resolve("peer.txt"), "peer\n")
            commitAll(peer, "peer")
            git(peer, "push", "-q", "origin", "main")
            git(repo, "fetch", "-q", "origin")

            assertSameOutput(repo, repo, "status", "--porcelain=v2", "--branch")
            assertSameBytes(repo, repo, "status", "--porcelain=v2", "--branch", "-z")

            // A non-default fetch refspec moves the tracking ref away from
            // refs/remotes/origin/<branch>.
            git(
                repo,
                "config",
                "remote.origin.fetch",
                "+refs/heads/*:refs/remotes/upstream/*"
            )
            git(repo, "fetch", "-q", "origin")
            assertSameOutput(repo, repo, "status", "--porcelain=v2", "--branch")
        }
    }

    @Test
    fun porcelainV2UsesTheIndexModeWhenFilemodeIsNotTrusted() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("f.txt"), "one\n")
            commitAll(repo, "base")
            val file = repo.resolve("f.txt").toFile()
            file.setExecutable(true)
            Files.writeString(repo.resolve("f.txt"), "two\n")

            for (trusted in listOf(false, true)) {
                git(repo, "config", "core.filemode", trusted.toString())
                assertSameOutput(repo, repo, "status", "--porcelain=v2")
            }
        }
    }

    @Test
    fun porcelainV2MatchesGitForUnmergedPaths() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("conflict.txt"), "base\n")
            Files.writeString(repo.resolve("untouched.txt"), "same\n")
            commitAll(repo, "base")
            git(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("conflict.txt"), "side\n")
            commitAll(repo, "side")
            git(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("conflict.txt"), "main\n")
            commitAll(repo, "main")
            val merge = runGit(repo, "merge", "side")
            assertTrue(merge.exitCode != 0, merge.stderr)

            assertSameOutput(repo, repo, "status", "--porcelain=v2", "--branch")
            assertSameBytes(repo, repo, "status", "--porcelain=v2", "--branch", "-z")
            assertSameOutput(repo, repo, "status", "--porcelain=v2", "conflict.txt")
        }
    }

    @Test
    fun stagedCaseOnlyRenameMatchesGitInAllFormats() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            // Force the rename pairing regardless of the host filesystem.
            git(repo, "config", "core.ignorecase", "true")
            Files.writeString(repo.resolve("file.txt"), "one\n")
            commitAll(repo, "base")
            git(repo, "mv", "file.txt", "FILE.txt")

            assertSameOutput(repo, repo, "status", "--porcelain")
            assertSameOutput(repo, repo, "status", "--short")
            assertSameOutput(repo, repo, "status")
            assertSameBytes(repo, repo, "status", "--porcelain", "-z")
            assertSameOutput(repo, repo, "status", "--porcelain=v2", "--branch")
            assertSameBytes(repo, repo, "status", "--porcelain=v2", "--branch", "-z")
            assertSameOutput(repo, repo, "status", "--porcelain", "file.txt")
            assertSameOutput(repo, repo, "status", "--porcelain", "FILE.txt")

            Files.writeString(repo.resolve("FILE.txt"), "two\n")
            assertSameOutput(repo, repo, "status", "--porcelain")
            assertSameOutput(repo, repo, "status")
            assertSameOutput(repo, repo, "status", "--porcelain=v2", "--branch")
        }
    }

    @Test
    fun lsFilesSkipsSkipWorktreeAndAssumeUnchangedEntries() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            for (path in listOf("deleted.txt", "skip.txt", "assume.txt", "modified.txt")) {
                Files.writeString(repo.resolve(path), "one\n")
            }
            commitAll(repo, "base")
            git(repo, "update-index", "--skip-worktree", "skip.txt")
            git(repo, "update-index", "--assume-unchanged", "assume.txt")

            Files.writeString(repo.resolve("skip.txt"), "changed\n")
            Files.writeString(repo.resolve("assume.txt"), "changed\n")
            Files.writeString(repo.resolve("modified.txt"), "changed\n")
            Files.delete(repo.resolve("deleted.txt"))

            for (args in listOf(
                arrayOf("ls-files", "-m"),
                arrayOf("ls-files", "-s", "-m"),
                arrayOf("ls-files", "-d"),
                arrayOf("ls-files", "-d", "-m"),
                arrayOf("ls-files", "-s", "-d", "-m")
            )) {
                assertSameOutput(repo, repo, *args)
            }

            // skip-worktree paths are absent from the worktree on purpose in a
            // sparse checkout, so `-d` must not report them either.
            Files.delete(repo.resolve("skip.txt"))
            for (args in listOf(
                arrayOf("ls-files", "-d"),
                arrayOf("ls-files", "-m"),
                arrayOf("ls-files", "-s", "-d", "-m")
            )) {
                assertSameOutput(repo, repo, *args)
            }
        }
    }

    @Test
    fun lsFilesTrustsAssumeUnchangedEntriesForDeletedAndModifiedSelectors() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("assume.txt"), "one\n")
            commitAll(repo, "base")
            git(repo, "update-index", "--assume-unchanged", "assume.txt")

            Files.writeString(repo.resolve("assume.txt"), "two\n")
            assertEquals("", runKg(repo, "ls-files", "-m").stdoutText())

            Files.delete(repo.resolve("assume.txt"))
            assertEquals("", runKg(repo, "ls-files", "-d").stdoutText())
            assertEquals("", runKg(repo, "ls-files", "-d", "-m").stdoutText())
            assertEquals(
                "100644 " + git(repo, "rev-parse", ":assume.txt").trim() + " 0\tassume.txt\n",
                runKg(repo, "ls-files", "-s").stdoutText()
            )
        }
    }

    @Test
    fun lsFilesStageOutputUsesSelectorGroupsAndPlainOthersPaths() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("d"))
            for (path in listOf("a.txt", "c.txt", "d/x.txt")) {
                Files.writeString(repo.resolve(path), "one\n")
            }
            commitAll(repo, "base")

            Files.writeString(repo.resolve("a.txt"), "two\n")
            Files.delete(repo.resolve("c.txt"))
            Files.createDirectories(repo.resolve("u/sub"))
            Files.writeString(repo.resolve("u/x"), "x\n")
            Files.writeString(repo.resolve("u/sub/y"), "y\n")
            // This sorts after the cached paths: Git still prints all others
            // before any index-derived record.
            Files.writeString(repo.resolve("z.txt"), "z\n")

            for (args in listOf(
                arrayOf("ls-files", "-s", "-o"),
                arrayOf("ls-files", "-o", "-c"),
                arrayOf("ls-files", "-s", "-o", "-m", "-d"),
                arrayOf("ls-files", "-s", "-m", "-d"),
                arrayOf("ls-files", "-o", "-m", "-d")
            )) {
                assertSameOutput(repo, repo, *args)
            }
            assertSameBytes(repo, repo, "ls-files", "-s", "-o", "-z")
        }
    }

    @Test
    fun lsFilesOthersDoesNotReportTrackedSubmoduleDirectories() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("tracked.txt"), "tracked\n")
            commitAll(repo, "base")
            git(
                repo,
                "update-index",
                "--add",
                "--cacheinfo",
                "160000,1111111111111111111111111111111111111111,sub"
            )
            val sub = repo.resolve("sub")
            Files.createDirectories(sub)
            git(sub, "init", "-q", "-b", "main")
            Files.writeString(sub.resolve("new.txt"), "new\n")

            assertSameOutput(repo, repo, "ls-files", "-o")
            assertSameOutput(repo, repo, "ls-files", "-s", "-o")
            assertSameBytes(repo, repo, "ls-files", "-o", "-z")
        }
    }

    @Test
    fun embeddedRepositoriesCollapseAtTheirBoundary() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("tracked.txt"), "tracked\n")
            Files.writeString(repo.resolve(".gitignore"), "ignored/\n")
            commitAll(repo, "base")

            val sub = repo.resolve("sub")
            Files.createDirectories(sub)
            git(sub, "init", "-q", "-b", "main")
            Files.writeString(sub.resolve("new.txt"), "new\n")
            Files.writeString(repo.resolve("top.txt"), "top\n")

            val ignored = repo.resolve("ignored")
            Files.createDirectories(ignored)
            git(ignored, "init", "-q", "-b", "main")
            Files.writeString(ignored.resolve("hidden.txt"), "hidden\n")

            for (args in listOf(
                arrayOf("status", "--porcelain"),
                arrayOf("status", "--porcelain", "-uall"),
                arrayOf("status", "--porcelain", "sub"),
                arrayOf("status"),
                arrayOf("ls-files", "-o"),
                arrayOf("ls-files", "-o", "--exclude-standard"),
                arrayOf("ls-files", "-s", "-o")
            )) {
                assertSameOutput(repo, repo, *args)
            }
            assertSameBytes(repo, repo, "status", "--porcelain", "-z")
            assertSameBytes(repo, repo, "ls-files", "-o", "-z")
        }
    }
}
