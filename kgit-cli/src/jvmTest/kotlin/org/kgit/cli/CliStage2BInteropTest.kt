package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage2BInteropTest {
    private val identityEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice Ünïcode",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_NAME" to "Alice Ünïcode",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_DATE" to "@1700000000 +0900"
    )

    @Test
    fun kgitCommitProducesARepositoryGitAccepts() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "-q", "repo").exitCode)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")

            Files.writeString(repo.resolve("hello.txt"), "hello\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
            Files.writeString(repo.resolve("日本語.txt"), "unicode\n")
            val run = repo.resolve("run.sh")
            Files.writeString(run, "#!/bin/sh\nexit 0\n")
            assertTrue(run.toFile().setExecutable(true))
            Files.createSymbolicLink(repo.resolve("link.txt"), Path.of("hello.txt"))

            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val kgitTree = runKg(repo, "write-tree")
            val gitTree = runGit(repo, "write-tree")
            assertEquals(0, kgitTree.exitCode, kgitTree.stderr)
            assertEquals(gitTree.stdoutText(), kgitTree.stdoutText())
            val tree = gitTree.stdoutText().trim()

            val commit = runKg(repo, "commit", "-m", "initial subject", env = identityEnv)
            assertEquals(0, commit.exitCode, commit.stderr)
            val output = commit.stdoutText()
            assertTrue(output.contains("[main (root-commit) "), output)
            assertTrue(output.contains("] initial subject"), output)

            val status = runGit(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())
            assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())

            val gitLog = runGit(repo, "log", "--format=%H %s")
            val kgitLog = runKg(repo, "log", "--format=%H %s")
            assertEquals(0, kgitLog.exitCode, kgitLog.stderr)
            assertEquals(gitLog.stdoutText(), kgitLog.stdoutText())

            val expectedCommit = runGit(
                repo, "commit-tree", tree, "-m", "initial subject",
                environment = identityEnv
            )
            assertEquals(0, expectedCommit.exitCode, expectedCommit.stderr)
            assertEquals(
                expectedCommit.stdoutText().trim(),
                gitLog.stdoutText().substringBefore(' ')
            )

            val lsTree = runGit(
                repo, "-c", "core.quotepath=false", "ls-tree", "-r", "HEAD"
            )
            assertEquals(0, lsTree.exitCode, lsTree.stderr)
            val treeOutput = lsTree.stdoutText()
            assertTrue("100644 blob" in treeOutput && "hello.txt" in treeOutput)
            assertTrue("100755 blob" in treeOutput && "run.sh" in treeOutput)
            assertTrue("120000 blob" in treeOutput && "link.txt" in treeOutput)
            assertTrue("nested.txt" in treeOutput)
            assertTrue("日本語.txt" in treeOutput)
            assertEquals("hello.txt", git(repo, "cat-file", "-p", "HEAD:link.txt"))

            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
            val reflog = runGit(repo, "reflog")
            assertEquals(0, reflog.exitCode, reflog.stderr)
            assertTrue(reflog.stdoutText().contains("commit (initial): initial subject"))

            val gitOneline = runGit(repo, "log", "--oneline")
            val kgitOneline = runKg(repo, "log", "--oneline")
            assertEquals(0, kgitOneline.exitCode, kgitOneline.stderr)
            assertEquals(gitOneline.stdoutText(), kgitOneline.stdoutText())
        }
    }

    @Test
    fun statusMatchesGitForModificationsDeletionsModeAndTypeChanges() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")
            Files.writeString(repo.resolve(".gitignore"), "*.log\n")
            Files.writeString(repo.resolve("modify.txt"), "one\n")
            Files.writeString(repo.resolve("delete.txt"), "delete\n")
            Files.writeString(repo.resolve("keep.txt"), "keep\n")
            Files.writeString(repo.resolve("mode.sh"), "#!/bin/sh\n")
            Files.createSymbolicLink(repo.resolve("link.txt"), Path.of("keep.txt"))
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("modify.txt"), "two\n")
            Files.delete(repo.resolve("delete.txt"))
            Files.writeString(repo.resolve("untracked.txt"), "untracked\n")
            Files.writeString(repo.resolve("ignored.log"), "ignored\n")
            assertTrue(repo.resolve("mode.sh").toFile().setExecutable(true))
            Files.delete(repo.resolve("link.txt"))
            Files.writeString(repo.resolve("link.txt"), "regular now\n")
            Files.createDirectories(repo.resolve("newdir/sub"))
            Files.writeString(repo.resolve("newdir/sub/file.txt"), "new\n")

            assertStatusMatchesGit(repo)
            assertStatusMatchesGit(repo, "--untracked-files=all")
            assertStatusMatchesGit(repo, "--branch")

            assertEquals(0, runKg(repo, "add", "-A").exitCode)
            assertStatusMatchesGit(repo)

            val commit = runKg(repo, "commit", "-m", "second", env = identityEnv)
            assertEquals(0, commit.exitCode, commit.stderr)
            assertEquals("", runGit(repo, "status", "--porcelain").stdoutText())
            assertEquals("2", git(repo, "rev-list", "--count", "HEAD").trim())
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun commitTreeIdsMatchGitForMessagesAndFiles() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            git(repo, "add", ".")
            val tree = git(repo, "write-tree").trim()
            val messageFile = root.resolve("message.txt")
            Files.writeString(messageFile, "file line\n\nbody  \n\n\n")
            val noNewlineFile = root.resolve("no-newline.txt")
            Files.writeString(noNewlineFile, "nonl")

            val cases = listOf(
                listOf("-m", "one", "-m", "two"),
                listOf("-F", messageFile.toString()),
                listOf("-m", "before", "-F", messageFile.toString()),
                listOf("-F", messageFile.toString(), "-m", "after"),
                listOf("-F", noNewlineFile.toString(), "-m", "after"),
                listOf("-m", "before", "-F", noNewlineFile.toString()),
                listOf("-F", noNewlineFile.toString(), "-F", noNewlineFile.toString())
            )
            for (extra in cases) {
                val gitResult = runGit(
                    repo, "commit-tree", tree, *extra.toTypedArray(),
                    environment = identityEnv
                )
                assertEquals(0, gitResult.exitCode, gitResult.stderr)
                val kgitResult = runKg(
                    repo, "commit-tree", tree, *extra.toTypedArray(),
                    env = identityEnv
                )
                assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), extra.toString())
                assertEquals(40, kgitResult.stdoutText().trim().length)
            }
        }
    }

    @Test
    fun commitTreeAcceptsTheSameDateFormatsAsGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            git(repo, "add", ".")
            val tree = git(repo, "write-tree").trim()

            val dates = listOf(
                "@1700000000 +0900",
                "1700000000 +0900",
                "2023-11-14T22:13:20+09:00",
                "2023-11-14T22:13:20Z",
                "Tue, 14 Nov 2023 22:13:20 +0900",
                "Tue Nov 14 22:13:20 2023 +0900"
            )
            for (date in dates) {
                val environment = identityEnv + mapOf(
                    "GIT_AUTHOR_DATE" to date,
                    "GIT_COMMITTER_DATE" to date
                )
                val expected = runGit(
                    repo, "commit-tree", tree, "-m", "date format",
                    environment = environment
                )
                assertEquals(0, expected.exitCode, "$date: ${expected.stderr}")
                val actual = runKg(
                    repo, "commit-tree", tree, "-m", "date format",
                    env = environment
                )
                assertEquals(0, actual.exitCode, "$date: ${actual.stderr}")
                assertEquals(expected.stdoutText(), actual.stdoutText(), date)
            }
        }
    }

    @Test
    fun writeTreeRejectsUnmergedIndexWithTheAffectedPaths() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            val one = git(repo, "hash-object", "-w", "--stdin", input = "one\n".encodeToByteArray())
                .trim()
            val two = git(repo, "hash-object", "-w", "--stdin", input = "two\n".encodeToByteArray())
                .trim()
            val three = git(repo, "hash-object", "-w", "--stdin", input = "three\n".encodeToByteArray())
                .trim()
            val info = buildString {
                append("100644 $one 1\tconflict.txt\n")
                append("100644 $two 2\tconflict.txt\n")
                append("100644 $three 3\tconflict.txt\n")
            }
            git(repo, "update-index", "--index-info", input = info.encodeToByteArray())

            val result = runKg(repo, "write-tree")
            assertEquals(128, result.exitCode)
            assertTrue(result.stderr.startsWith("fatal: "), result.stderr)
            assertTrue(result.stderr.contains("conflict.txt"), result.stderr)
        }
    }

    @Test
    fun commitFileMessagesProduceTheSameObjectIdAsGitCommit() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            Files.createDirectories(gitRepo)
            Files.createDirectories(kgitRepo)
            git(gitRepo, "init", "-q", "-b", "main")
            assertEquals(0, runKg(root, "init", "-q", "kgit-repo").exitCode)
            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(repo.resolve("a.txt"), "same\n")
            }
            git(gitRepo, "add", ".")
            assertEquals(0, runKg(kgitRepo, "add", ".").exitCode)

            val messageFile = root.resolve("message.txt")
            Files.writeString(
                messageFile,
                "\n\n  subject line  \n\n\nbody line  \n\n"
            )
            val gitCommit = runGit(
                gitRepo,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-F", messageFile.toString(),
                environment = identityEnv
            )
            assertEquals(0, gitCommit.exitCode, gitCommit.stderr)
            val kgitCommit = runKg(
                kgitRepo, "commit", "-F", messageFile.toString(), env = identityEnv
            )
            assertEquals(0, kgitCommit.exitCode, kgitCommit.stderr)

            assertEquals(
                git(gitRepo, "rev-parse", "HEAD").trim(),
                git(kgitRepo, "rev-parse", "HEAD").trim()
            )
            assertEquals(
                git(gitRepo, "log", "-1", "--format=%B"),
                git(kgitRepo, "log", "-1", "--format=%B")
            )
        }
    }

    @Test
    fun untrackedDirectoryCollapseAndIgnoredFilesMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve(".gitignore"), "*.log\nignored-dir/\n")
            Files.createDirectories(repo.resolve("mixed"))
            Files.writeString(repo.resolve("mixed/tracked2"), "tracked\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("mixed/u"), "u\n")
            Files.createDirectories(repo.resolve("mixed/sub"))
            Files.writeString(repo.resolve("mixed/sub/z"), "z\n")
            Files.createDirectories(repo.resolve("untracked/sub"))
            Files.writeString(repo.resolve("untracked/a"), "a\n")
            Files.writeString(repo.resolve("untracked/sub/b"), "b\n")
            Files.writeString(repo.resolve("mixed/i.log"), "ignored\n")
            Files.writeString(repo.resolve("untracked/i.log"), "ignored\n")
            Files.writeString(repo.resolve("日本語 untracked.txt"), "unicode\n")
            Files.createDirectories(repo.resolve("ignored-dir"))
            Files.writeString(repo.resolve("ignored-dir/x"), "ignored\n")

            assertStatusMatchesGit(repo)
            assertStatusMatchesGit(repo, "-uall")
            assertStatusMatchesGit(repo, "--untracked-files=no")

            val gitZero = runGit(repo, "-c", "status.renames=false", "status", "--porcelain", "-z")
            val kgitZero = runKg(repo, "status", "--porcelain", "-z")
            assertEquals(0, kgitZero.exitCode, kgitZero.stderr)
            assertContentEquals(gitZero.stdout, kgitZero.stdout)
        }
    }

    @Test
    fun detachedHeadCommitMovesHeadButNotTheBranch() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo, "file.txt", "one\n", "baseline")
            val branchBefore = git(repo, "rev-parse", "refs/heads/main").trim()
            git(repo, "checkout", "-q", "--detach", "HEAD")

            Files.writeString(repo.resolve("file.txt"), "two\n")
            assertEquals(0, runKg(repo, "add", "file.txt").exitCode)
            val commit = runKg(repo, "commit", "-m", "detached commit", env = identityEnv)
            assertEquals(0, commit.exitCode, commit.stderr)
            assertTrue(commit.stdoutText().contains("[detached HEAD "), commit.stdoutText())

            assertEquals(branchBefore, git(repo, "rev-parse", "refs/heads/main").trim())
            assertEquals("", runGit(repo, "status", "--porcelain").stdoutText())
            assertEquals("detached commit", git(repo, "log", "-1", "--format=%s").trim())
            assertEquals(
                runGit(repo, "log", "--oneline").stdoutText(),
                runKg(repo, "log", "--oneline").stdoutText()
            )
            val reflog = runGit(repo, "reflog", "--format=%gs")
            assertTrue(reflog.stdoutText().contains("commit: detached commit"))
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun nothingToCommitExitsOneAndAllowEmptyCreatesAGitReadableCommit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(0, runKg(repo, "commit", "-m", "first", env = identityEnv).exitCode)

            val nothing = runKg(repo, "commit", "-m", "again", env = identityEnv)
            assertEquals(1, nothing.exitCode, nothing.stderr)
            assertTrue(nothing.stdoutText().contains("nothing to commit"))

            val empty = runKg(
                repo, "commit", "--allow-empty", "-m", "empty", env = identityEnv
            )
            assertEquals(0, empty.exitCode, empty.stderr)
            assertEquals("2", git(repo, "rev-list", "--count", "HEAD").trim())
            assertEquals("empty", git(repo, "log", "-1", "--format=%s").trim())
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
            assertEquals("", runGit(repo, "status", "--porcelain").stdoutText())
        }
    }

    private fun assertStatusMatchesGit(repo: Path, vararg options: String) {
        val gitResult = runGit(
            repo,
            "-c", "status.renames=false",
            "status", "--porcelain", *options
        )
        assertEquals(0, gitResult.exitCode, gitResult.stderr)
        val kgitResult = runKg(repo, "status", "--porcelain", *options)
        assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
        assertEquals(
            gitResult.stdoutText(),
            kgitResult.stdoutText(),
            "status options: ${options.joinToString(" ")}"
        )
    }

    private fun assumePosix() {
        assumeTrue(
            !System.getProperty("os.name").lowercase().contains("win"),
            "POSIX permissions are required"
        )
    }

    private fun supportsSymlinks(repo: Path): Boolean = try {
        Files.createDirectories(repo)
        val probe = repo.resolve(".symlink-probe")
        Files.createSymbolicLink(probe, Path.of("target"))
        Files.delete(probe)
        true
    } catch (_: Exception) {
        false
    }
}
