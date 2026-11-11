package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliStage2InteropTest {
    @Test
    fun addMatchesGitForExecutablesAndSymlinks() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")

            Files.writeString(repo.resolve("hello.txt"), "hello\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
            Files.writeString(repo.resolve("run.sh"), "#!/bin/sh\nexit 0\n")
            assertTrue(repo.resolve("run.sh").toFile().setExecutable(true))
            Files.createSymbolicLink(repo.resolve("link.txt"), Path.of("hello.txt"))

            val add = runKg(repo, "add", ".")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals("", add.stdoutText())

            val kgitLs = runKg(repo, "ls-files", "-s")
            val gitLs = runGit(repo, "ls-files", "-s")
            assertEquals(0, kgitLs.exitCode, kgitLs.stderr)
            assertEquals(0, gitLs.exitCode, gitLs.stderr)
            assertEquals(gitLs.stdoutText(), kgitLs.stdoutText())

            val lines = kgitLs.stdoutText().lineSequence().filter { it.isNotEmpty() }.toList()
            assertTrue(lines.any { it.startsWith("100755 ") && it.endsWith("\trun.sh") })
            assertTrue(lines.any { it.startsWith("120000 ") && it.endsWith("\tlink.txt") })
            assertEquals("hello.txt", git(repo, "cat-file", "-p", ":link.txt"))

            val status = runGit(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals(
                listOf(
                    "A  dir/nested.txt",
                    "A  hello.txt",
                    "A  link.txt",
                    "A  run.sh"
                ),
                status.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            val diff = runGit(repo, "diff", "--cached", "--stat")
            assertEquals(0, diff.exitCode, diff.stderr)
            assertTrue(diff.stdoutText().contains("hello.txt"))
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun addStagesModificationsDeletionsAndModeChangesForGit() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("base.txt"), "base\n")
            Files.writeString(repo.resolve("keep.txt"), "keep\n")
            Files.writeString(repo.resolve("run.sh"), "#!/bin/sh\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("base.txt"), "changed\n")
            Files.delete(repo.resolve("keep.txt"))
            Files.writeString(repo.resolve("new.txt"), "new\n")
            assertTrue(repo.resolve("run.sh").toFile().setExecutable(true))

            val add = runKg(repo, "add", "-A")
            assertEquals(0, add.exitCode, add.stderr)

            val status = runGit(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals(
                listOf(
                    "A  new.txt",
                    "D  keep.txt",
                    "M  base.txt",
                    "M  run.sh"
                ),
                status.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            val diff = runGit(repo, "diff", "--cached")
            assertEquals(0, diff.exitCode, diff.stderr)
            assertTrue(diff.stdoutText().contains("+changed"))
            assertTrue(diff.stdoutText().contains("+new"))
            val summary = runGit(repo, "diff", "--cached", "--summary")
            assertTrue(summary.stdoutText().contains("mode change 100644 => 100755 run.sh"))

            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun gitignoreMatrixMatchesGitAndForceOverridesIt() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(
                repo.resolve(".gitignore"),
                """
                # comment
                *.log
                !keep.log
                /build/
                /root-only.txt
                doc/*.txt
                a/**/b
                a/**
                **/anywhere.txt
                """.trimIndent() + "\n"
            )
            Files.createDirectories(repo.resolve("sub"))
            Files.writeString(
                repo.resolve("sub/.gitignore"),
                "*.tmp\n!important.tmp\n/deep/anchored.txt\n"
            )

            val files = listOf(
                "a.log", "keep.log", "root-only.txt", "sub/root-only.txt",
                "sub/x.log", "sub/keep.log", "doc/one.txt", "doc/sub/two.txt",
                "a/b", "a/x/b", "a/x/y/b", "anywhere.txt",
                "sub/anywhere.txt", "sub/file.tmp", "sub/important.tmp",
                "sub/deep/anchored.txt", "sub/deep/other/anchored.txt",
                "keep.txt", "dir/file.txt"
            )
            for (name in files) {
                Files.createDirectories(repo.resolve(name).parent)
                Files.writeString(repo.resolve(name), "x\n")
            }
            Files.createDirectories(repo.resolve("build"))
            Files.writeString(repo.resolve("build/out.bin"), "x\n")

            git(repo, "add", ".")
            val expected = runGit(repo, "ls-files").stdoutText()
            Files.delete(repo.resolve(".git/index"))

            val add = runKg(repo, "add", ".")
            assertEquals(0, add.exitCode, add.stderr)
            val actual = runKg(repo, "ls-files").stdoutText()
            assertEquals(
                expected.lineSequence().filter { it.isNotEmpty() }.sorted().toList(),
                actual.lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            Files.writeString(repo.resolve("forced.log"), "forced\n")
            val refused = runKg(repo, "add", "forced.log")
            assertEquals(128, refused.exitCode)
            assertTrue(refused.stderr.contains("ignored"))
            assertTrue("forced.log" !in git(repo, "ls-files"))

            assertEquals(0, runKg(repo, "add", "-f", "forced.log").exitCode)
            assertTrue("forced.log" in git(repo, "ls-files"))

            val ignoredOthers = runKg(repo, "ls-files", "-o")
            assertEquals(0, ignoredOthers.exitCode)
            assertTrue("a.log" in ignoredOthers.stdoutText())
            val standardOthers = runKg(repo, "ls-files", "-o", "--exclude-standard")
            assertEquals(1, standardOthers.exitCode, standardOthers.stderr)
            assertEquals("", standardOthers.stdoutText())
        }
    }

    @Test
    fun indexRoundTripPreservesGitStateAndHandlesCacheTreeAndVersionThree() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/a.txt"), "a\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("dir/b.txt"), "b\n")
            assertEquals(0, runKg(repo, "add", "dir/b.txt").exitCode)
            assertEquals(
                git(repo, "ls-files", "-s"),
                runKg(repo, "ls-files", "-s").stdoutText()
            )
            assertEquals(
                listOf("A  dir/b.txt"),
                runGit(repo, "status", "--porcelain").stdoutText()
                    .lineSequence().filter { it.isNotEmpty() }.toList()
            )
            assertEquals(0, runGit(repo, "write-tree").exitCode)
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)

            git(repo, "update-index", "--index-version", "3")
            git(repo, "update-index", "--skip-worktree", "dir/a.txt")
            Files.writeString(repo.resolve("dir/c.txt"), "c\n")
            assertEquals(0, runKg(repo, "add", "dir/c.txt").exitCode)

            val listed = runGit(repo, "ls-files", "-t")
            assertEquals(0, listed.exitCode, listed.stderr)
            assertTrue(listed.stdoutText().contains("S dir/a.txt"), listed.stdoutText())
            assertEquals(
                git(repo, "ls-files", "-s"),
                runKg(repo, "ls-files", "-s").stdoutText()
            )
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun existingIndexLockIsNeverStolenAndIndexIsUnchanged() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(repo.resolve("a.txt"), "one\n")
            assertEquals(0, runKg(repo, "add", "a.txt").exitCode)
            val indexBefore = Files.readAllBytes(repo.resolve(".git/index"))

            Files.writeString(repo.resolve(".git/index.lock"), "another process\n")
            Files.writeString(repo.resolve("a.txt"), "two\n")

            val failure = runKg(repo, "add", "a.txt")
            assertEquals(128, failure.exitCode)
            assertTrue(failure.stderr.startsWith("fatal: "))
            assertTrue(failure.stderr.contains("index.lock"))
            assertEquals("another process\n", Files.readString(repo.resolve(".git/index.lock")))
            assertTrue(indexBefore.contentEquals(Files.readAllBytes(repo.resolve(".git/index"))))

            Files.delete(repo.resolve(".git/index.lock"))
            assertEquals(0, runKg(repo, "add", "a.txt").exitCode)
        }
    }

    @Test
    fun rmCachedDeleteSafetyAndRecursiveBehaviorMatchGitExpectations() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(repo.resolve("cached.txt"), "cached\n")
            Files.writeString(repo.resolve("deleted.txt"), "deleted\n")
            Files.writeString(repo.resolve("modified.txt"), "original\n")
            Files.createDirectories(repo.resolve("tree/sub"))
            Files.writeString(repo.resolve("tree/a.txt"), "a\n")
            Files.writeString(repo.resolve("tree/sub/b.txt"), "b\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)

            assertEquals(0, runKg(repo, "rm", "--cached", "cached.txt").exitCode)
            assertTrue(Files.exists(repo.resolve("cached.txt")))
            assertTrue("cached.txt" !in git(repo, "ls-files"))

            assertEquals(0, runKg(repo, "rm", "deleted.txt").exitCode)
            assertTrue(!Files.exists(repo.resolve("deleted.txt")))
            assertTrue("deleted.txt" !in git(repo, "ls-files"))

            Files.writeString(repo.resolve("modified.txt"), "locally changed\n")
            val refused = runKg(repo, "rm", "modified.txt")
            assertEquals(128, refused.exitCode)
            assertTrue(refused.stderr.contains("local changes"))
            assertTrue(Files.exists(repo.resolve("modified.txt")))
            assertTrue("modified.txt" in git(repo, "ls-files"))

            assertEquals(0, runKg(repo, "rm", "-f", "modified.txt").exitCode)
            assertTrue(!Files.exists(repo.resolve("modified.txt")))

            val nonRecursive = runKg(repo, "rm", "tree")
            assertEquals(128, nonRecursive.exitCode)
            assertTrue(Files.exists(repo.resolve("tree/a.txt")))

            assertEquals(0, runKg(repo, "rm", "-r", "tree").exitCode)
            assertTrue(!Files.exists(repo.resolve("tree")))
        }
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
