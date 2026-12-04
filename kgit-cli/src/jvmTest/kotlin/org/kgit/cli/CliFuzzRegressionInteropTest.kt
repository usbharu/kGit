package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Focused regressions discovered by [CliDifferentialFuzzInteropTest].
 *
 * Each test keeps the fuzz case small and compares the observable Git result
 * directly, so a failure points at one compatibility rule instead of a random
 * operation log.
 */
class CliFuzzRegressionInteropTest {
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "Fuzz User",
        "GIT_AUTHOR_EMAIL" to "fuzz@example.com",
        "GIT_COMMITTER_NAME" to "Fuzz User",
        "GIT_COMMITTER_EMAIL" to "fuzz@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0000",
        "GIT_COMMITTER_DATE" to "@1700000000 +0000"
    )

    private fun kg(repo: Path, vararg args: String): CliResult =
        runKg(repo, *args, env = env)

    private fun gitRun(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = env)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = gitRun(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun initPair(root: Path): Pair<Path, Path> {
        val reference = root.resolve("git")
        val repo = root.resolve("kgit")
        initGitRepository(reference)
        copyTree(reference, repo)
        return reference to repo
    }

    private fun copyTree(from: Path, to: Path) {
        Files.walk(from).use { stream ->
            stream.forEach { source ->
                val target = to.resolve(from.relativize(source).toString())
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun commitAll(repo: Path, message: String): String {
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }

    @Test
    fun checkoutRejectsTreeAndBlobRevisionsLikeGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.writeString(reference.resolve("a.txt"), "a\n")
            commitAll(reference, "base")
            copyTree(reference, repo)

            for (target in listOf("HEAD^{tree}", "HEAD:a.txt")) {
                val expected = gitRun(reference, "checkout", target)
                val actual = kg(repo, "checkout", target)
                assertEquals(expected.exitCode, actual.exitCode, "$target: ${actual.stderr}")
                assertEquals(128, actual.exitCode, actual.stderr)
                assertTrue(
                    actual.stderr.contains(
                        if (target.endsWith("^{tree}")) {
                            "Cannot switch branch to a non-commit"
                        } else {
                            "unable to read tree"
                        }
                    ),
                    actual.stderr
                )

                val expectedDetach = gitRun(reference, "checkout", "--detach", target)
                val actualDetach = kg(repo, "checkout", "--detach", target)
                assertEquals(expectedDetach.exitCode, actualDetach.exitCode, actualDetach.stderr)
                assertEquals(128, actualDetach.exitCode, actualDetach.stderr)
            }
        }
    }

    @Test
    fun ignoredExplicitAndWildcardPathsFailWithExitOne() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve(".gitignore"), "dir/\n!dir/keep.txt\n")
                Files.createDirectories(directory.resolve("dir"))
                Files.writeString(directory.resolve("dir/nested.txt"), "nested\n")
                Files.writeString(directory.resolve("dir/keep.txt"), "keep\n")
            }
            gitOk(reference, "add", "-f", "dir/nested.txt")
            gitOk(reference, "add", ".gitignore")
            commitAll(reference, "base")
            copyTree(reference, repo)

            for (pathspec in listOf("dir/nested.txt", "dir/*", "dir")) {
                val expected = gitRun(reference, "add", "-A", pathspec)
                val actual = kg(repo, "add", "-A", pathspec)
                assertEquals(1, expected.exitCode, "$pathspec: ${expected.stderr}")
                assertEquals(expected.exitCode, actual.exitCode, "$pathspec: ${actual.stderr}")
                assertTrue(actual.stderr.contains("ignored"), actual.stderr)
                assertTrue(actual.stderr.contains("dir"), actual.stderr)
                assertFalse(actual.stderr.startsWith("fatal:"), actual.stderr)
            }

            assertEquals(0, gitRun(reference, "add", "-f", "dir/*").exitCode)
            assertEquals(0, kg(repo, "add", "-f", "dir/*").exitCode)
        }
    }

    @Test
    fun failedCommitAllLeavesTheIndexByteIdentical() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.writeString(reference.resolve("base.txt"), "base\n")
            commitAll(reference, "base")
            copyTree(reference, repo)

            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("x.txt"), "x\n")
                gitOk(directory, "add", "x.txt")
                Files.delete(directory.resolve("x.txt"))
            }
            val indexBefore = Files.readAllBytes(repo.resolve(".git/index"))

            val expected = gitRun(reference, "commit", "-a", "-m", "failed")
            val actual = kg(repo, "commit", "-a", "-m", "failed")
            assertEquals(1, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertContentEquals(indexBefore, Files.readAllBytes(repo.resolve(".git/index")))
            assertEquals("AD x.txt\n", gitOk(repo, "status", "--porcelain"))
        }
    }

    @Test
    fun fastForwardCarriesStagedChangesOnUntouchedPaths() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                Files.writeString(directory.resolve("u.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                Files.writeString(directory.resolve("s.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("u.txt"), "staged\n")
                gitOk(directory, "add", "u.txt")
            }

            val expected = gitRun(reference, "merge", "--ff-only", "side")
            val actual = kg(repo, "merge", "--ff-only", "side")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(gitOk(reference, "rev-parse", "HEAD"), gitOk(repo, "rev-parse", "HEAD"))
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
        }
    }

    @Test
    fun fastForwardAcceptsAStagedDeletionThatTheTargetAlsoDeletes() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.createDirectories(directory.resolve("dir"))
                Files.writeString(directory.resolve("dir/nested.txt"), "nested\n")
                Files.writeString(directory.resolve("other.txt"), "other\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                gitOk(directory, "rm", "-q", "dir/nested.txt")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "delete")
                gitOk(directory, "checkout", "-q", "main")
                gitOk(directory, "rm", "-q", "--cached", "dir/nested.txt")
                Files.delete(directory.resolve("dir/nested.txt"))
            }

            val expected = gitRun(reference, "merge", "--ff-only", "side")
            val actual = kg(repo, "merge", "--ff-only", "side")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(gitOk(reference, "rev-parse", "HEAD"), gitOk(repo, "rev-parse", "HEAD"))
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
        }
    }

    @Test
    fun fastForwardAcceptsAnUnstagedDeletionThatTheTargetAlsoDeletes() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                Files.writeString(directory.resolve("other.txt"), "other\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                gitOk(directory, "rm", "-q", "f.txt")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "delete")
                gitOk(directory, "checkout", "-q", "main")
                Files.delete(directory.resolve("f.txt"))
            }

            val expected = gitRun(reference, "merge", "--ff-only", "side")
            val actual = kg(repo, "merge", "--ff-only", "side")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
        }
    }

    @Test
    fun fastForwardRefusesAStagedDeletionWhenTheTargetModifiesThePath() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                gitOk(directory, "rm", "-q", "--cached", "f.txt")
                Files.delete(directory.resolve("f.txt"))
            }

            val expected = gitRun(reference, "merge", "--ff-only", "side")
            val actual = kg(repo, "merge", "--ff-only", "side")
            assertEquals(1, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertTrue(actual.stderr.contains("local changes"), actual.stderr)
            assertEquals("D  f.txt\n", gitOk(repo, "status", "--porcelain"))
            assertFalse(Files.exists(repo.resolve("f.txt")))
        }
    }

    @Test
    fun fastForwardStillRefusesAStagedChangeOnATouchedPath() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("f.txt"), "staged\n")
                gitOk(directory, "add", "f.txt")
            }

            val expected = gitRun(reference, "merge", "--ff-only", "side")
            val actual = kg(repo, "merge", "--ff-only", "side")
            assertEquals(1, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertTrue(actual.stderr.contains("local changes"), actual.stderr)
            assertEquals("staged\n", Files.readString(repo.resolve("f.txt")))
        }
    }

    @Test
    fun checkoutRefusesToRemoveAnUntrackedFileLeftByAStagedDeletion() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.createDirectories(directory.resolve("a/b"))
                Files.writeString(directory.resolve("a/b/c.txt"), "tracked\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                gitOk(directory, "rm", "-q", "a/b/c.txt")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "delete")
                gitOk(directory, "checkout", "-q", "main")
                gitOk(directory, "rm", "-q", "--cached", "a/b/c.txt")
            }

            val expected = gitRun(reference, "checkout", "side")
            val actual = kg(repo, "checkout", "side")
            assertEquals(1, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertTrue(actual.stderr.contains("would be removed by checkout"), actual.stderr)
            assertEquals("tracked\n", Files.readString(repo.resolve("a/b/c.txt")))
            assertEquals("main\n", gitOk(repo, "branch", "--show-current"))
        }
    }

    @Test
    fun checkoutPreservesAnIgnoredUntrackedFileLeftByAStagedDeletion() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve(".gitignore"), "ignored/\n")
                Files.createDirectories(directory.resolve("ignored/a"))
                Files.writeString(directory.resolve("ignored/a/c.txt"), "tracked\n")
                gitOk(directory, "add", ".gitignore")
                gitOk(directory, "add", "-f", "ignored/a/c.txt")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                gitOk(directory, "rm", "-q", "ignored/a/c.txt")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "delete")
                gitOk(directory, "checkout", "-q", "main")
                gitOk(directory, "rm", "-q", "--cached", "ignored/a/c.txt")
            }

            val expected = gitRun(reference, "checkout", "side")
            val actual = kg(repo, "checkout", "side")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals("tracked\n", Files.readString(repo.resolve("ignored/a/c.txt")))
            assertEquals("side\n", gitOk(repo, "branch", "--show-current"))
        }
    }

    @Test
    fun ignoredPathspecStillStagesTrackedFilesBeforeExitingOne() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve(".gitignore"), "dir/\n!dir/keep.txt\n")
                Files.createDirectories(directory.resolve("dir"))
                Files.writeString(directory.resolve("dir/nested.txt"), "base\n")
                gitOk(directory, "add", "-f", "dir/nested.txt")
                gitOk(directory, "add", ".gitignore")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                Files.writeString(directory.resolve("dir/nested.txt"), "changed\n")
            }

            val expected = gitRun(reference, "add", "dir/*")
            val actual = kg(repo, "add", "dir/*")
            assertEquals(1, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertTrue(actual.stderr.contains("ignored"), actual.stderr)
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
        }
    }

    @Test
    fun gcExpiresOldReflogEntriesLikeGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "a\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
                Files.writeString(directory.resolve("b.txt"), "b\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
            }
            val headLogBefore = Files.readAllBytes(reference.resolve(".git/logs/HEAD"))
            assertTrue(headLogBefore.isNotEmpty())

            assertEquals(0, gitRun(reference, "gc", "--quiet").exitCode)
            val kgGc = kg(repo, "gc", "-q")
            assertEquals(0, kgGc.exitCode, kgGc.stderr)
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                Files.readAllBytes(repo.resolve(".git/logs/HEAD"))
            )
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/refs/heads/main")),
                Files.readAllBytes(repo.resolve(".git/logs/refs/heads/main"))
            )
            assertEquals(0, Files.size(repo.resolve(".git/logs/HEAD")))
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-progress", "--no-dangling").exitCode)
        }
    }

    @Test
    fun gcReflogExpireNeverKeepsEntries() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "a\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
                gitOk(directory, "config", "gc.reflogExpire", "never")
                gitOk(directory, "config", "gc.reflogExpireUnreachable", "never")
            }
            val before = Files.readAllBytes(repo.resolve(".git/logs/HEAD"))

            assertEquals(0, gitRun(reference, "gc", "--quiet").exitCode)
            val kgGc = kg(repo, "gc", "-q")
            assertEquals(0, kgGc.exitCode, kgGc.stderr)
            assertContentEquals(before, Files.readAllBytes(repo.resolve(".git/logs/HEAD")))
        }
    }

    @Test
    fun exactRenamesMatchGitInStatusAndDiff() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("old.txt"), "content\n")
                Files.writeString(directory.resolve("keep.txt"), "keep\n")
                Files.createDirectories(directory.resolve("dir"))
                Files.writeString(directory.resolve("dir/old.txt"), "dir content\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "mv", "old.txt", "new.txt")
                gitOk(directory, "mv", "dir/old.txt", "dir/new.txt")
            }

            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                kg(repo, "status", "--porcelain").stdoutText()
            )
            assertEquals(
                gitRun(reference, "status", "--porcelain=v2", "-z").stdoutText(),
                kg(repo, "status", "--porcelain=v2", "-z").stdoutText()
            )
            for (args in listOf(
                listOf("diff", "--cached", "--name-status"),
                listOf("diff", "--cached", "--stat"),
                listOf("diff", "--cached")
            )) {
                assertEquals(
                    gitOk(reference, *args.toTypedArray()),
                    kg(repo, *args.toTypedArray()).stdoutText(),
                    args.joinToString(" ")
                )
            }

            for (directory in listOf(reference, repo)) {
                gitOk(directory, "config", "diff.renames", "false")
                gitOk(directory, "config", "status.renames", "false")
            }
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                kg(repo, "status", "--porcelain").stdoutText()
            )
            assertEquals(
                gitOk(reference, "diff", "--cached", "--name-status"),
                kg(repo, "diff", "--cached", "--name-status").stdoutText()
            )
        }
    }

    @Test
    fun reflogEdgeCasesMatchGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "one\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
            }
            assertEquals(0, gitRun(reference, "checkout", "-B", "main").exitCode)
            assertEquals(0, kg(repo, "checkout", "-B", "main").exitCode)
            assertEquals(0, gitRun(reference, "checkout", "HEAD").exitCode)
            assertEquals(0, kg(repo, "checkout", "HEAD").exitCode)
            assertEquals(0, gitRun(reference, "checkout", "--detach", "HEAD").exitCode)
            assertEquals(0, kg(repo, "checkout", "--detach", "HEAD").exitCode)
            assertEquals(0, gitRun(reference, "branch", "-f", "main", "HEAD").exitCode)
            assertEquals(0, kg(repo, "branch", "-f", "main", "HEAD").exitCode)

            Files.writeString(reference.resolve("a.txt"), "two\n")
            Files.writeString(repo.resolve("a.txt"), "two\n")
            gitOk(reference, "add", "a.txt")
            assertEquals(0, kg(repo, "add", "a.txt").exitCode)
            gitOk(
                reference,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "--amend", "-m", "subject\nbody"
            )
            val amended = kg(repo, "commit", "-q", "--amend", "-m", "subject\nbody")
            assertEquals(0, amended.exitCode, amended.stderr)

            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                Files.readAllBytes(repo.resolve(".git/logs/HEAD"))
            )
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/refs/heads/main")),
                Files.readAllBytes(repo.resolve(".git/logs/refs/heads/main"))
            )
        }
    }

    @Test
    fun autoMergeLeftByRefusedMergeMatchesGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("f.txt"), "main\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
                Files.writeString(directory.resolve("f.txt"), "dirty\n")
            }

            val expected = gitRun(reference, "merge", "side")
            val actual = kg(repo, "merge", "side")
            assertEquals(2, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/AUTO_MERGE")),
                Files.readAllBytes(repo.resolve(".git/AUTO_MERGE"))
            )
        }
    }

    @Test
    fun statusIgnoredMatchesGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve(".gitignore"), "*.log\nignored-dir/\nbuild/\n!keep.log\n")
                Files.createDirectories(directory.resolve("ignored-dir/sub"))
                Files.createDirectories(directory.resolve("build"))
                Files.writeString(directory.resolve("ignored.log"), "ignored\n")
                Files.writeString(directory.resolve("keep.log"), "keep\n")
                Files.writeString(directory.resolve("ignored-dir/x"), "x\n")
                Files.writeString(directory.resolve("ignored-dir/sub/y"), "y\n")
                Files.writeString(directory.resolve("build/out"), "out\n")
                Files.writeString(directory.resolve("untracked.txt"), "u\n")
                gitOk(directory, "add", ".gitignore")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            }

            for (args in listOf(
                listOf("status", "--porcelain", "--ignored"),
                listOf("status", "--porcelain", "--ignored", "-uall"),
                listOf("status", "--porcelain", "--ignored=matching", "-uall"),
                listOf("status", "--porcelain=v2", "--ignored"),
                listOf("status", "--short", "--ignored"),
                listOf("status", "--ignored")
            )) {
                assertEquals(
                    gitOk(reference, *args.toTypedArray()),
                    kg(repo, *args.toTypedArray()).stdoutText(),
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun reflogShowAndExpireMatchGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "one\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("b.txt"), "two\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
                gitOk(directory, "checkout", "-q", "main")
            }
            for (args in listOf(
                listOf("reflog"),
                listOf("reflog", "side", "-n", "2"),
                listOf("reflog", "--format=%h|%gD|%gs|%gn|%ge|%ct")
            )) {
                assertEquals(
                    gitOk(reference, *args.toTypedArray()),
                    kg(repo, *args.toTypedArray()).stdoutText(),
                    args.joinToString(" ")
                )
            }
            assertEquals(0, gitRun(reference, "reflog", "expire", "--expire=now", "--all").exitCode)
            assertEquals(0, kg(repo, "reflog", "expire", "--expire=now", "--all").exitCode)
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                Files.readAllBytes(repo.resolve(".git/logs/HEAD"))
            )
        }
    }

    @Test
    fun cloneBranchAndNoCheckoutMatchGit() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            Files.writeString(source.resolve("a.txt"), "a\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
            gitOk(source, "branch", "side")
            Files.writeString(source.resolve("b.txt"), "b\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")

            val gitBranch = root.resolve("git-branch")
            val kgBranch = root.resolve("kg-branch")
            assertEquals(0, gitRun(root, "clone", "-q", "-b", "side", source.toString(), gitBranch.toString()).exitCode)
            assertEquals(0, kg(root, "clone", "-q", "-b", "side", source.toString(), kgBranch.toString()).exitCode)
            assertEquals(
                gitOk(gitBranch, "branch", "--show-current"),
                gitOk(kgBranch, "branch", "--show-current")
            )
            assertEquals(
                gitOk(gitBranch, "status", "--porcelain"),
                gitOk(kgBranch, "status", "--porcelain")
            )
            assertEquals(
                gitOk(gitBranch, "rev-parse", "HEAD"),
                gitOk(kgBranch, "rev-parse", "HEAD")
            )

            val gitNoCheckout = root.resolve("git-no-checkout")
            val kgNoCheckout = root.resolve("kg-no-checkout")
            assertEquals(
                0,
                gitRun(root, "clone", "-q", "--no-checkout", source.toString(), gitNoCheckout.toString()).exitCode
            )
            assertEquals(
                0,
                kg(root, "clone", "-q", "--no-checkout", source.toString(), kgNoCheckout.toString()).exitCode
            )
            assertEquals(
                gitOk(gitNoCheckout, "status", "--porcelain"),
                gitOk(kgNoCheckout, "status", "--porcelain")
            )
            assertFalse(Files.exists(kgNoCheckout.resolve(".git/index")))
            assertFalse(Files.exists(kgNoCheckout.resolve("a.txt")))
        }
    }

    @Test
    fun mergeQuitClearsMergeStateWithoutTouchingTheWorktree() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("f.txt"), "main\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
            }
            assertEquals(1, gitRun(reference, "merge", "side").exitCode)
            assertEquals(1, kg(repo, "merge", "side").exitCode)
            assertEquals(0, gitRun(reference, "merge", "--quit").exitCode)
            assertEquals(0, kg(repo, "merge", "--quit").exitCode)
            for (name in listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "AUTO_MERGE", "SQUASH_MSG")) {
                assertFalse(Files.exists(repo.resolve(".git/$name")), name)
            }
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
            assertEquals(
                Files.readString(reference.resolve("f.txt")),
                Files.readString(repo.resolve("f.txt"))
            )
        }
    }

    @Test
    fun mergeContinueMatchesGitAfterConflictResolution() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                Files.writeString(directory.resolve("s.txt"), "side-only\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("f.txt"), "main\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
            }
            val mergeEnv = env + mapOf("GIT_EDITOR" to "true")
            assertEquals(1, gitRun(reference, "merge", "side").exitCode)
            assertEquals(1, kg(repo, "merge", "side").exitCode)

            val unresolvedGit = runGit(
                reference,
                "merge",
                "--continue",
                environment = mergeEnv
            )
            val unresolvedKg = kg(repo, "merge", "--continue")
            assertEquals(128, unresolvedGit.exitCode)
            assertEquals(unresolvedGit.exitCode, unresolvedKg.exitCode)
            assertEquals(unresolvedGit.stdoutText(), unresolvedKg.stdoutText())

            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "resolved\n")
                gitOk(directory, "add", "-A")
            }
            val continuedGit = runGit(
                reference,
                "merge",
                "--continue",
                environment = mergeEnv
            )
            val continuedKg = kg(repo, "merge", "--continue")
            assertEquals(continuedGit.exitCode, continuedKg.exitCode)
            assertEquals(continuedGit.stdoutText(), continuedKg.stdoutText())
            assertEquals(
                gitOk(reference, "for-each-ref", "--format=%(refname) %(objectname)"),
                gitOk(repo, "for-each-ref", "--format=%(refname) %(objectname)")
            )
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                Files.readAllBytes(repo.resolve(".git/logs/HEAD"))
            )
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
            for (name in listOf("MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "AUTO_MERGE")) {
                assertFalse(Files.exists(repo.resolve(".git/$name")), name)
            }
        }
    }

    @Test
    fun mergeContinueCommitsACleanNoCommitMerge() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("s.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("m.txt"), "main\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
            }
            val mergeEnv = env + mapOf("GIT_EDITOR" to "true")
            assertEquals(0, gitRun(reference, "merge", "--no-commit", "side").exitCode)
            assertEquals(0, kg(repo, "merge", "--no-commit", "side").exitCode)
            val continuedGit = runGit(
                reference,
                "merge",
                "--continue",
                environment = mergeEnv
            )
            val continuedKg = kg(repo, "merge", "--continue")
            assertEquals(continuedGit.exitCode, continuedKg.exitCode)
            assertEquals(continuedGit.stdoutText(), continuedKg.stdoutText())
            assertEquals(
                gitOk(reference, "log", "-1", "--pretty=%P"),
                gitOk(repo, "log", "-1", "--pretty=%P")
            )
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                Files.readAllBytes(repo.resolve(".git/logs/HEAD"))
            )
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
        }
    }

    @Test
    fun mergeContinueWithoutMergeAndWithArgumentsFails() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.writeString(reference.resolve("a.txt"), "a\n")
            Files.writeString(repo.resolve("a.txt"), "a\n")
            for (directory in listOf(reference, repo)) {
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            }
            val missingGit = runGit(
                reference,
                "merge",
                "--continue",
                environment = env + mapOf("GIT_EDITOR" to "true")
            )
            val missingKg = kg(repo, "merge", "--continue")
            assertEquals(128, missingGit.exitCode)
            assertEquals(missingGit.exitCode, missingKg.exitCode)
            assertEquals(missingGit.stdoutText(), missingKg.stdoutText())

            val argumentsGit = runGit(
                reference,
                "merge",
                "--continue",
                "-m",
                "message",
                environment = env + mapOf("GIT_EDITOR" to "true")
            )
            val argumentsKg = kg(repo, "merge", "--continue", "-m", "message")
            assertEquals(129, argumentsGit.exitCode)
            assertEquals(argumentsGit.exitCode, argumentsKg.exitCode)
        }
    }

    @Test
    fun octopusMergeMatchesGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()

            fun setupWorld(
                name: String,
                diverge: Boolean,
                feature: Boolean = false,
                chain: Boolean = false
            ): Pair<Path, Path> {
                val source = root.resolve("$name-source")
                initGitRepository(source)
                Files.writeString(source.resolve("base.txt"), "base\n")
                commitAll(source, "base")
                for (branch in listOf("b", "c", "d")) {
                    gitOk(source, "branch", branch)
                }
                for (branch in listOf("b", "c", "d")) {
                    gitOk(source, "checkout", "-q", branch)
                    Files.writeString(source.resolve("$branch.txt"), "$branch\n")
                    commitAll(source, branch)
                }
                if (chain) {
                    gitOk(source, "checkout", "-q", "c")
                    gitOk(source, "merge", "-q", "b")
                }
                gitOk(source, "checkout", "-q", "main")
                if (feature) {
                    gitOk(source, "checkout", "-q", "-b", "feature")
                }
                if (diverge) {
                    Files.writeString(source.resolve("main.txt"), "main\n")
                    commitAll(source, "main")
                }
                val gitRepository = root.resolve("$name-git")
                val kgitRepository = root.resolve("$name-kgit")
                copyTree(source, gitRepository)
                copyTree(source, kgitRepository)
                return gitRepository to kgitRepository
            }

            fun stripMergeDiffstat(text: String): String =
                text.lines().filterNot { line ->
                    line.startsWith("Updating ") ||
                        (line.startsWith(" ") && line.contains(" | ")) ||
                        line.matches(Regex("^ \\d+ files? changed.*")) ||
                        line.startsWith(" create mode ") ||
                        line.startsWith(" delete mode ") ||
                        line.startsWith(" rename ") ||
                        line.startsWith(" mode change ")
                }.joinToString("\n").trimEnd()

            fun mergeState(repository: Path): String = buildString {
                appendLine(
                    gitOk(repository, "for-each-ref", "--format=%(refname) %(objectname)")
                )
                appendLine(gitOk(repository, "log", "-1", "--format=%H%n%P%n%B"))
                appendLine(gitOk(repository, "status", "--porcelain"))
                appendLine(gitOk(repository, "ls-files", "--stage"))
                appendLine(gitOk(repository, "reflog", "-1", "--format=%gs"))
                for (name in listOf(
                    "MERGE_HEAD",
                    "MERGE_MSG",
                    "MERGE_MODE",
                    "ORIG_HEAD",
                    "SQUASH_MSG"
                )) {
                    val path = repository.resolve(".git").resolve(name)
                    if (Files.exists(path)) {
                        appendLine("$name\n${Files.readString(path)}")
                    }
                }
            }

            fun scenario(
                label: String,
                world: Pair<Path, Path>,
                vararg args: String,
                ignoreStderr: Boolean = false,
                commitAfter: Boolean = false
            ) {
                val (gitRepository, kgitRepository) = world
                val gitResult = runGit(
                    gitRepository,
                    "merge",
                    *args,
                    environment = env
                )
                val kgitResult = kg(
                    kgitRepository,
                    "merge",
                    *args
                )
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    stripMergeDiffstat(gitResult.stdoutText()),
                    stripMergeDiffstat(kgitResult.stdoutText()),
                    label
                )
                if (ignoreStderr) {
                    assertEquals(
                        gitResult.stderr.trimEnd().lines().last(),
                        kgitResult.stderr.trimEnd().lines().last(),
                        label
                    )
                } else {
                    assertEquals(gitResult.stderr, kgitResult.stderr, label)
                }
                assertEquals(mergeState(gitRepository), mergeState(kgitRepository), label)
                if (commitAfter) {
                    val gitCommit = runGit(
                        gitRepository,
                        "commit",
                        "--no-edit",
                        environment = env
                    )
                    val kgitCommit = kg(kgitRepository, "commit", "--no-edit")
                    assertEquals(gitCommit.exitCode, kgitCommit.exitCode, "$label commit")
                    assertEquals(
                        mergeState(gitRepository),
                        mergeState(kgitRepository),
                        "$label commit"
                    )
                }
            }

            scenario("two-heads", setupWorld("two", diverge = true), "b", "c")
            scenario(
                "three-heads",
                setupWorld("three", diverge = true),
                "b",
                "c",
                "d"
            )
            scenario(
                "custom-message",
                setupWorld("message", diverge = true),
                "-m",
                "custom octopus",
                "b",
                "c",
                "d"
            )
            scenario("fast-forward-first", setupWorld("ff", diverge = false), "b", "c")
            scenario(
                "no-ff",
                setupWorld("noff", diverge = false),
                "--no-ff",
                "b",
                "c"
            )
            scenario(
                "into-feature",
                setupWorld("feature", diverge = true, feature = true),
                "b",
                "c"
            )
            scenario(
                "redundant-head",
                setupWorld("chain", diverge = false, chain = true),
                "b",
                "c"
            )
            scenario(
                "duplicate-head",
                setupWorld("duplicate", diverge = true),
                "b",
                "b"
            )
            scenario(
                "ff-only-refusal",
                setupWorld("ffonly", diverge = false),
                "--ff-only",
                "b",
                "c",
                ignoreStderr = true
            )
            scenario(
                "no-commit-diverge",
                setupWorld("nocommit", diverge = true),
                "--no-commit",
                "b",
                "c",
                commitAfter = true
            )
            scenario(
                "no-commit-fast-forward",
                setupWorld("nocommitff", diverge = false),
                "--no-commit",
                "b",
                "c",
                commitAfter = true
            )
            scenario(
                "no-commit-no-ff",
                setupWorld("nocommitnoff", diverge = false),
                "--no-ff",
                "--no-commit",
                "b",
                "c",
                commitAfter = true
            )

            scenario(
                "squash-two-heads",
                setupWorld("squash-two", diverge = true),
                "--squash",
                "b",
                "c",
                commitAfter = true
            )
            scenario(
                "squash-three-heads",
                setupWorld("squash-three", diverge = true),
                "--squash",
                "b",
                "c",
                "d",
                commitAfter = true
            )
            scenario(
                "squash-fast-forward-first",
                setupWorld("squash-ff", diverge = false),
                "--squash",
                "b",
                "c",
                commitAfter = true
            )
            scenario(
                "squash-no-commit",
                setupWorld("squash-nocommit", diverge = true),
                "--squash",
                "--no-commit",
                "b",
                "c",
                commitAfter = true
            )
            scenario(
                "squash-custom-message",
                setupWorld("squash-message", diverge = true),
                "--squash",
                "-m",
                "custom squash",
                "b",
                "c",
                commitAfter = true
            )
            scenario(
                "squash-duplicate-head",
                setupWorld("squash-duplicate", diverge = true),
                "--squash",
                "b",
                "b",
                commitAfter = true
            )
            scenario(
                "squash-no-ff-error",
                setupWorld("squash-noff", diverge = true),
                "--squash",
                "--no-ff",
                "b",
                "c"
            )
            scenario(
                "squash-ff-only-refusal",
                setupWorld("squash-ffonly", diverge = true),
                "--squash",
                "--ff-only",
                "b",
                "c",
                ignoreStderr = true
            )

            // A second merge of the same heads is a no-op but still refreshes
            // ORIG_HEAD.
            val already = setupWorld("already", diverge = true)
            val firstGit = runGit(already.first, "merge", "b", "c", environment = env)
            val firstKgit = kg(already.second, "merge", "b", "c")
            assertEquals(firstGit.exitCode, firstKgit.exitCode)
            assertEquals(
                mergeState(already.first),
                mergeState(already.second),
                "already first merge"
            )
            scenario("already-up-to-date", already, "b", "c")

            // Aborting a --no-commit octopus restores HEAD/index/worktree and
            // removes every MERGE_HEAD line.
            val abortWorld = setupWorld("abort", diverge = true)
            runGit(abortWorld.first, "merge", "--no-commit", "b", "c", environment = env)
            kg(abortWorld.second, "merge", "--no-commit", "b", "c")
            val abortGit = runGit(abortWorld.first, "merge", "--abort", environment = env)
            val abortKgit = kg(abortWorld.second, "merge", "--abort")
            assertEquals(abortGit.exitCode, abortKgit.exitCode)
            assertEquals(
                mergeState(abortWorld.first),
                mergeState(abortWorld.second)
            )
        }
    }

    @Test
    fun fileUrlTransportMatchesGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()

            fun setup(side: String): Pair<Path, Path> {
                val base = root.resolve(side)
                val source = base.resolve("src repo")
                initGitRepository(source)
                Files.writeString(source.resolve("a.txt"), "a\n")
                commitAll(source, "one")
                return base to source
            }

            fun fileUrl(path: Path): String =
                "file://" + path.toString().replace(" ", "%20")

            fun normalize(text: String, base: Path): String =
                text.replace(base.toString(), "<root>")
                    .replace(root.toString(), "<root>")

            fun state(repository: Path, base: Path): String = buildString {
                appendLine(
                    normalize(
                        gitOk(repository, "config", "remote.origin.url"),
                        base
                    )
                )
                appendLine(gitOk(repository, "rev-parse", "HEAD"))
                appendLine(gitOk(repository, "for-each-ref", "--format=%(refname) %(objectname)"))
                appendLine(gitOk(repository, "status", "--porcelain"))
                appendLine(gitOk(repository, "reflog", "-1", "--format=%gs").let {
                    normalize(it, base)
                })
            }

            val (gitBase, gitSource) = setup("git")
            val (kgitBase, kgitSource) = setup("kgit")
            val gitUrl = fileUrl(gitSource)
            val kgitUrl = fileUrl(kgitSource)

            val gitClone = runGit(
                gitBase,
                "clone",
                gitUrl,
                gitBase.resolve("clone").toString(),
                environment = env
            )
            val kgitClone = kg(
                kgitBase,
                "clone",
                kgitUrl,
                kgitBase.resolve("clone").toString()
            )
            assertEquals(gitClone.exitCode, kgitClone.exitCode)
            assertEquals(
                normalize(gitClone.stderr, gitBase),
                normalize(kgitClone.stderr, kgitBase)
            )
            assertEquals(
                state(gitBase.resolve("clone"), gitBase),
                state(kgitBase.resolve("clone"), kgitBase)
            )

            // Default clone directory keeps the URL's percent-encoded basename.
            val gitDefault = gitBase.resolve("default")
            val kgitDefault = kgitBase.resolve("default")
            Files.createDirectories(gitDefault)
            Files.createDirectories(kgitDefault)
            val gitDefaultClone = runGit(
                gitDefault,
                "clone",
                gitUrl,
                environment = env
            )
            val kgitDefaultClone = kg(
                kgitDefault,
                "clone",
                kgitUrl
            )
            assertEquals(gitDefaultClone.exitCode, kgitDefaultClone.exitCode)
            assertEquals(
                Files.list(gitDefault).use { stream ->
                    stream.map { it.fileName.toString() }.sorted().toList()
                },
                Files.list(kgitDefault).use { stream ->
                    stream.map { it.fileName.toString() }.sorted().toList()
                }
            )

            // localhost is accepted while a remote host remains unsupported.
            val gitLocalhost = runGit(
                gitBase,
                "clone",
                "file://localhost" + gitSource.toString().replace(" ", "%20"),
                gitBase.resolve("localhost").toString(),
                environment = env
            )
            val kgitLocalhost = kg(
                kgitBase,
                "clone",
                "file://localhost" + kgitSource.toString().replace(" ", "%20"),
                kgitBase.resolve("localhost").toString()
            )
            assertEquals(gitLocalhost.exitCode, kgitLocalhost.exitCode)
            assertEquals(
                state(gitBase.resolve("localhost"), gitBase),
                state(kgitBase.resolve("localhost"), kgitBase)
            )

            // A missing file URL reports the decoded path after "Cloning into".
            val gitMissing = runGit(
                gitBase,
                "clone",
                fileUrl(gitBase.resolve("nope x")),
                gitBase.resolve("missing").toString(),
                environment = env
            )
            val kgitMissing = kg(
                kgitBase,
                "clone",
                fileUrl(kgitBase.resolve("nope x")),
                kgitBase.resolve("missing").toString()
            )
            assertEquals(gitMissing.exitCode, kgitMissing.exitCode)
            assertEquals(
                normalize(gitMissing.stderr, gitBase),
                normalize(kgitMissing.stderr, kgitBase)
            )

            fun remoteState(repository: Path, remote: Path, base: Path): String =
                buildString {
                    appendLine(gitOk(repository, "for-each-ref", "--format=%(refname) %(objectname)"))
                    appendLine(gitOk(remote, "for-each-ref", "--format=%(refname) %(objectname)"))
                    appendLine(gitOk(repository, "config", "--local", "--list")
                        .lines().filterNot { it.startsWith("remote.r.url=") }.sorted()
                        .joinToString("\n"))
                    val fetchHead = repository.resolve(".git/FETCH_HEAD")
                    if (Files.exists(fetchHead)) {
                        appendLine(normalize(Files.readString(fetchHead), base))
                    }
                }

            val gitRemote = gitBase.resolve("remote bare.git")
            val kgitRemote = kgitBase.resolve("remote bare.git")
            runGit(root, "init", "-q", "--bare", "-b", "main", gitRemote.toString(), environment = env)
            runGit(root, "init", "-q", "--bare", "-b", "main", kgitRemote.toString(), environment = env)
            gitOk(gitSource, "remote", "add", "r", fileUrl(gitRemote))
            gitOk(kgitSource, "remote", "add", "r", fileUrl(kgitRemote))

            val gitPush = runGit(gitSource, "push", "r", "main", environment = env)
            val kgitPush = kg(kgitSource, "push", "r", "main")
            assertEquals(gitPush.exitCode, kgitPush.exitCode)
            assertEquals(
                normalize(gitPush.stderr, gitBase),
                normalize(kgitPush.stderr, kgitBase)
            )
            assertEquals(
                remoteState(gitSource, gitRemote, gitBase),
                remoteState(kgitSource, kgitRemote, kgitBase)
            )

            val gitFetch = runGit(gitSource, "fetch", "r", environment = env)
            val kgitFetch = kg(kgitSource, "fetch", "r")
            assertEquals(gitFetch.exitCode, kgitFetch.exitCode)
            assertEquals(
                normalize(gitFetch.stderr, gitBase),
                normalize(kgitFetch.stderr, kgitBase)
            )
            assertEquals(
                remoteState(gitSource, gitRemote, gitBase),
                remoteState(kgitSource, kgitRemote, kgitBase)
            )
        }
    }

    @Test
    fun worktreeVerboseListAndPruneExpireMatchGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()
            val gitBase = root.resolve("git")
            val kgitBase = root.resolve("kgi")

            fun setup(base: Path): Pair<Path, Path> {
                val main = base.resolve("repo")
                initGitRepository(main)
                Files.writeString(main.resolve("a.txt"), "a\n")
                commitAll(main, "one")
                for (index in 1..3) {
                    gitOk(main, "worktree", "add", "-q", base.resolve("wt$index").toString())
                }
                return base to main
            }

            val (gitWorktrees, gitMain) = setup(gitBase)
            val (kgitWorktrees, kgitMain) = setup(kgitBase)

            fun normalize(text: String, base: Path): String =
                text.replace(base.toString(), "<root>")
                    .replace(root.toString(), "<root>")

            fun metadata(base: Path, main: Path): Map<String, String> {
                val directory = main.resolve(".git/worktrees")
                if (!Files.isDirectory(directory)) return emptyMap()
                val result = LinkedHashMap<String, String>()
                Files.walk(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { it.fileName.toString() != "index" }
                        .sorted()
                        .forEach {
                            result[directory.relativize(it).toString()] =
                                normalize(Files.readString(it), base)
                        }
                }
                return result
            }

            fun compare(
                label: String,
                args: List<String>,
                sortStderr: Boolean = false
            ) {
                val gitResult = runGit(
                    gitMain,
                    "worktree",
                    *args.toTypedArray(),
                    environment = env
                )
                val kgitResult = kg(
                    kgitMain,
                    "worktree",
                    *args.toTypedArray()
                )
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitBase),
                    normalize(kgitResult.stdoutText(), kgitBase),
                    label
                )
                val gitError = normalize(gitResult.stderr, gitBase)
                val kgitError = normalize(kgitResult.stderr, kgitBase)
                if (sortStderr) {
                    assertEquals(gitError.lines().sorted(), kgitError.lines().sorted(), label)
                } else {
                    assertEquals(gitError, kgitError, label)
                }
                assertEquals(
                    metadata(gitBase, gitMain),
                    metadata(kgitBase, kgitMain),
                    label
                )
            }

            fun gitCommand(repo: Path, vararg args: String): String {
                val result = runGit(repo, *args, environment = env)
                check(result.exitCode == 0) {
                    "git ${args.joinToString(" ")} failed: ${result.stderr}"
                }
                return result.stdoutText()
            }

            for ((base, main) in listOf(gitWorktrees to gitMain, kgitWorktrees to kgitMain)) {
                gitCommand(
                    main,
                    "worktree",
                    "lock",
                    "--reason",
                    "hold me",
                    base.resolve("wt1").toString()
                )
                deleteTree(base.resolve("wt2"))
                Files.writeString(
                    main.resolve(".git/worktrees/wt3/gitdir"),
                    "/nonexistent/wt3/.git\n"
                )
            }

            compare("list", listOf("list"))
            compare("list-verbose", listOf("list", "-v"))
            compare("list-verbose-long", listOf("list", "--verbose"))
            compare("list-porcelain", listOf("list", "--porcelain"))
            compare("list-verbose-porcelain", listOf("list", "-v", "--porcelain"))
            compare("prune-dry", listOf("prune", "-n"), sortStderr = true)
            compare(
                "prune-expire-now",
                listOf("prune", "-v", "--expire", "now"),
                sortStderr = true
            )

            for ((base, main) in listOf(gitWorktrees to gitMain, kgitWorktrees to kgitMain)) {
                for (index in 4..5) {
                    val path = base.resolve("wt$index")
                    gitCommand(
                        main,
                        "worktree",
                        "add",
                        "-q",
                        path.toString()
                    )
                    deleteTree(path)
                }
            }
            compare(
                "prune-expire-past",
                listOf("prune", "-n", "--expire", "1000000000"),
                sortStderr = true
            )
            compare(
                "prune-expire-future",
                listOf("prune", "-n", "--expire", "2000000000"),
                sortStderr = true
            )
            compare(
                "prune-expire-never",
                listOf("prune", "-n", "--expire", "never"),
                sortStderr = true
            )
            compare(
                "prune-expire-relative",
                listOf("prune", "-n", "--expire", "2.days.ago"),
                sortStderr = true
            )
            compare(
                "prune-expire-date-past",
                listOf("prune", "-n", "--expire", "2020-01-01"),
                sortStderr = true
            )
            compare(
                "prune-expire-date-future",
                listOf("prune", "-n", "--expire", "2030-01-01"),
                sortStderr = true
            )
            compare(
                "prune-expire-invalid",
                listOf("prune", "--expire", "bogus")
            )
            compare("prune-expire-missing", listOf("prune", "--expire"))
            compare("prune-default", listOf("prune", "-v"), sortStderr = true)
            compare("list-after-prune", listOf("list", "-v"))

            for ((base, main) in listOf(gitWorktrees to gitMain, kgitWorktrees to kgitMain)) {
                val path = base.resolve("lockedwt")
                gitCommand(
                    main,
                    "worktree",
                    "add",
                    "-q",
                    path.toString()
                )
                gitCommand(
                    main,
                    "worktree",
                    "lock",
                    "--reason",
                    "keep",
                    path.toString()
                )
                deleteTree(path)
            }
            compare(
                "prune-locked",
                listOf("prune", "-v", "--expire", "now"),
                sortStderr = true
            )
            compare("list-locked-stale", listOf("list", "-v"))
        }
    }

    @Test
    fun octopusConflictStateMatchesGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()

            fun setupWorld(
                name: String,
                diverge: Boolean,
                three: Boolean = false
            ): Pair<Path, Path> {
                val source = root.resolve("$name-source")
                initGitRepository(source)
                Files.writeString(source.resolve("base.txt"), "base\n")
                Files.writeString(source.resolve("conflict.txt"), "base\n")
                commitAll(source, "base")
                val branches = if (three) listOf("b", "c", "d") else listOf("b", "c")
                for (branch in branches) {
                    gitOk(source, "branch", branch)
                }
                for (branch in branches) {
                    gitOk(source, "checkout", "-q", branch)
                    Files.writeString(source.resolve("conflict.txt"), "from-$branch\n")
                    Files.writeString(source.resolve("$branch.txt"), "$branch\n")
                    commitAll(source, branch)
                }
                gitOk(source, "checkout", "-q", "main")
                if (diverge) {
                    Files.writeString(source.resolve("main.txt"), "main\n")
                    commitAll(source, "main")
                }
                val gitRepo = root.resolve("$name-git")
                val kgitRepo = root.resolve("$name-kgit")
                copyTree(source, gitRepo)
                copyTree(source, kgitRepo)
                return gitRepo to kgitRepo
            }

            fun normalize(text: String, base: Path): String =
                text.replace(base.toString(), "<root>")
                    .replace(root.toString(), "<root>")

            fun normalizeMarkers(text: String): String =
                text.lines().joinToString("\n") { line ->
                    when {
                        line.startsWith("<<<<<<< ") -> "<<<<<<< <label>"
                        line.startsWith(">>>>>>> ") -> ">>>>>>> <label>"
                        else -> line
                    }
                }

            fun state(repo: Path): String = buildString {
                appendLine(gitOk(repo, "for-each-ref", "--format=%(refname) %(objectname)"))
                appendLine(gitOk(repo, "rev-parse", "HEAD"))
                appendLine(gitOk(repo, "log", "-1", "--format=%B"))
                appendLine(gitOk(repo, "status", "--porcelain"))
                appendLine(gitOk(repo, "ls-files", "--stage"))
                appendLine(gitOk(repo, "reflog", "-1", "--format=%gs"))
                val conflict = repo.resolve("conflict.txt")
                if (Files.exists(conflict)) {
                    appendLine(normalizeMarkers(Files.readString(conflict)))
                }
                for (name in listOf(
                    "MERGE_HEAD",
                    "MERGE_MSG",
                    "MERGE_MODE",
                    "ORIG_HEAD",
                    "SQUASH_MSG",
                    "AUTO_MERGE"
                )) {
                    val path = repo.resolve(".git").resolve(name)
                    if (Files.exists(path)) appendLine("$name\n${Files.readString(path)}")
                }
            }

            val continueEnv = env + mapOf(
                "GIT_EDITOR" to "true",
                "GIT_MERGE_AUTOEDIT" to "no"
            )

            fun scenario(
                label: String,
                world: Pair<Path, Path>,
                vararg args: String,
                resolution: String? = null
            ) {
                val (gitRepo, kgitRepo) = world
                val gitResult = runGit(gitRepo, "merge", *args, environment = env)
                val kgitResult = kg(kgitRepo, "merge", *args)
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitRepo),
                    normalize(kgitResult.stdoutText(), kgitRepo),
                    label
                )
                assertEquals(
                    normalize(gitResult.stderr, gitRepo),
                    normalize(kgitResult.stderr, kgitRepo),
                    label
                )
                assertEquals(state(gitRepo), state(kgitRepo), label)

                if (resolution == null) return
                for (repo in listOf(gitRepo, kgitRepo)) {
                    Files.writeString(repo.resolve("conflict.txt"), "resolved\n")
                    gitOk(repo, "add", "-A")
                }
                when (resolution) {
                    "continue" -> {
                        val gitContinue = runGit(
                            gitRepo,
                            "merge",
                            "--continue",
                            environment = continueEnv
                        )
                        val kgitContinue = kg(kgitRepo, "merge", "--continue")
                        assertEquals(gitContinue.exitCode, kgitContinue.exitCode, "$label continue")
                        assertEquals(
                            normalize(gitContinue.stdoutText(), gitRepo),
                            normalize(kgitContinue.stdoutText(), kgitRepo),
                            "$label continue"
                        )
                    }
                    "commit" -> {
                        val gitCommit = runGit(
                            gitRepo,
                            "commit",
                            "--no-edit",
                            environment = env
                        )
                        val kgitCommit = kg(kgitRepo, "commit", "--no-edit")
                        assertEquals(gitCommit.exitCode, kgitCommit.exitCode, "$label commit")
                    }
                    "abort" -> Unit
                }
                assertEquals(state(gitRepo), state(kgitRepo), "$label resolved")
            }

            scenario(
                "two-head-conflict",
                setupWorld("conflict-two", diverge = true),
                "b",
                "c"
            )
            scenario(
                "fast-forward-first-conflict",
                setupWorld("conflict-ff", diverge = false),
                "b",
                "c"
            )
            scenario(
                "no-ff-conflict",
                setupWorld("conflict-noff", diverge = false),
                "--no-ff",
                "b",
                "c"
            )
            scenario(
                "squash-conflict",
                setupWorld("conflict-squash", diverge = false),
                "--squash",
                "b",
                "c"
            )
            scenario(
                "three-head-conflict",
                setupWorld("conflict-three", diverge = true, three = true),
                "b",
                "c",
                "d"
            )
            scenario(
                "continue-after-conflict",
                setupWorld("conflict-continue", diverge = true),
                "b",
                "c",
                resolution = "continue"
            )
            scenario(
                "commit-after-conflict",
                setupWorld("conflict-commit", diverge = true),
                "b",
                "c",
                resolution = "commit"
            )
            scenario(
                "commit-after-squash-conflict",
                setupWorld("conflict-squash-commit", diverge = false),
                "--squash",
                "b",
                "c",
                resolution = "commit"
            )

            val abortWorld = setupWorld("conflict-abort", diverge = true)
            val gitAbort = abortWorld.first
            val kgitAbort = abortWorld.second
            runGit(gitAbort, "merge", "b", "c", environment = env)
            kg(kgitAbort, "merge", "b", "c")
            val gitAbortResult = runGit(gitAbort, "merge", "--abort", environment = env)
            val kgitAbortResult = kg(kgitAbort, "merge", "--abort")
            assertEquals(gitAbortResult.exitCode, kgitAbortResult.exitCode)
            assertEquals(state(gitAbort), state(kgitAbort), "abort")
        }
    }

    @Test
    fun configWorktreeMatchesGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()
            val (gitMain, kgitMain) = initPair(root)
            Files.writeString(gitMain.resolve("a.txt"), "a\n")
            commitAll(gitMain, "one")
            copyTree(gitMain, kgitMain)
            val gitWorktreeRoot = root.resolve("git-worktrees")
            val kgitWorktreeRoot = root.resolve("kgit-worktrees")
            Files.createDirectories(gitWorktreeRoot)
            Files.createDirectories(kgitWorktreeRoot)
            val gitWt = gitWorktreeRoot.resolve("wt")
            val kgitWt = kgitWorktreeRoot.resolve("wt")
            gitOk(gitMain, "worktree", "add", "-q", gitWt.toString())
            gitOk(kgitMain, "worktree", "add", "-q", kgitWt.toString())

            fun normalize(text: String, base: Path): String =
                text.replace(base.toString(), "<root>")
                    .replace(root.toString(), "<root>")

            fun compare(
                label: String,
                args: List<String>,
                gitRepository: Path = gitMain,
                kgitRepository: Path = kgitMain,
                sortStderr: Boolean = false
            ) {
                val gitResult = runGit(
                    gitRepository,
                    "config",
                    *args.toTypedArray(),
                    environment = env
                )
                val kgitResult = kg(
                    kgitRepository,
                    "config",
                    *args.toTypedArray()
                )
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitMain),
                    normalize(kgitResult.stdoutText(), kgitMain),
                    label
                )
                val gitError = normalize(gitResult.stderr, gitMain)
                val kgitError = normalize(kgitResult.stderr, kgitMain)
                if (sortStderr) {
                    assertEquals(gitError.lines().sorted(), kgitError.lines().sorted(), label)
                } else {
                    assertEquals(gitError, kgitError, label)
                }
            }

            fun configFile(gitPath: Path, kgitPath: Path, label: String) {
                val gitValue = if (Files.exists(gitPath)) Files.readString(gitPath) else ""
                val kgitValue = if (Files.exists(kgitPath)) Files.readString(kgitPath) else ""
                assertEquals(
                    normalize(gitValue, gitMain),
                    normalize(kgitValue, kgitMain),
                    label
                )
            }

            compare(
                "worktree-scope-refused",
                listOf("--worktree", "core.foo", "bar"),
                gitWt,
                kgitWt
            )
            compare(
                "worktree-scope-refused-main",
                listOf("--worktree", "core.foo", "bar")
            )
            compare(
                "enable-worktree-config",
                listOf("extensions.worktreeConfig", "true")
            )
            compare(
                "worktree-list-missing",
                listOf("--worktree", "--list"),
                gitWt,
                kgitWt
            )
            compare(
                "linked-set",
                listOf("--worktree", "core.foo", "bar"),
                gitWt,
                kgitWt
            )
            configFile(
                gitMain.resolve(".git/worktrees/wt/config.worktree"),
                kgitMain.resolve(".git/worktrees/wt/config.worktree"),
                "linked config.worktree"
            )
            compare("linked-get", listOf("--get", "core.foo"), gitWt, kgitWt)
            compare(
                "linked-local-get",
                listOf("--local", "--get", "core.foo"),
                gitWt,
                kgitWt
            )
            compare(
                "linked-worktree-get",
                listOf("--worktree", "--get", "core.foo"),
                gitWt,
                kgitWt
            )
            compare(
                "linked-worktree-list",
                listOf("--worktree", "--list"),
                gitWt,
                kgitWt
            )
            compare("linked-local-list", listOf("--local", "--list"), gitWt, kgitWt)
            compare("linked-all-list", listOf("--list"), gitWt, kgitWt)
            compare("main-get", listOf("--get", "core.foo"))
            compare(
                "main-set",
                listOf("--worktree", "core.main", "yes")
            )
            configFile(
                gitMain.resolve(".git/config.worktree"),
                kgitMain.resolve(".git/config.worktree"),
                "main config.worktree"
            )

            // New worktrees inherit the current worktree's config.worktree.
            val gitSecond = gitWorktreeRoot.resolve("wt2")
            val kgitSecond = kgitWorktreeRoot.resolve("wt2")
            gitOk(gitWt, "worktree", "add", "-q", gitSecond.toString())
            kg(kgitWt, "worktree", "add", "-q", kgitSecond.toString())
            configFile(
                gitMain.resolve(".git/worktrees/wt2/config.worktree"),
                kgitMain.resolve(".git/worktrees/wt2/config.worktree"),
                "inherited config.worktree"
            )

            // The repository services must see worktree overrides too.
            compare(
                "status-renames-off",
                listOf("--worktree", "status.renames", "false"),
                gitWt,
                kgitWt
            )
            gitOk(gitWt, "mv", "a.txt", "renamed.txt")
            gitOk(kgitWt, "mv", "a.txt", "renamed.txt")
            Files.writeString(gitWt.resolve("renamed.txt"), "changed\n")
            Files.writeString(kgitWt.resolve("renamed.txt"), "changed\n")
            gitOk(gitWt, "add", "-A")
            gitOk(kgitWt, "add", "-A")
            val gitStatus = runGit(gitWt, "status", "--porcelain", environment = env)
            val kgitStatus = kg(kgitWt, "status", "--porcelain")
            assertEquals(gitStatus.exitCode, kgitStatus.exitCode)
            assertEquals(gitStatus.stdoutText(), kgitStatus.stdoutText())

            compare(
                "unset",
                listOf("--worktree", "--unset", "core.foo"),
                gitWt,
                kgitWt
            )
            compare("after-unset", listOf("--get", "core.foo"), gitWt, kgitWt)

            // Disabling the extension hides config.worktree and makes
            // --worktree fail again while linked worktrees exist.
            compare(
                "disable-worktree-config",
                listOf("extensions.worktreeConfig", "false")
            )
            compare("hidden-after-disable", listOf("--get", "core.foo"), gitWt, kgitWt)
            compare(
                "worktree-refused-after-disable",
                listOf("--worktree", "--get", "core.foo"),
                gitWt,
                kgitWt
            )

            // With no linked worktree, --worktree falls back to the local file.
            val singleGit = root.resolve("single-git")
            val singleKgit = root.resolve("single-kgit")
            initGitRepository(singleGit)
            Files.writeString(singleGit.resolve("a.txt"), "a\n")
            commitAll(singleGit, "one")
            copyTree(singleGit, singleKgit)
            val singleGitResult = runGit(
                singleGit,
                "config",
                "--worktree",
                "core.single",
                "yes",
                environment = env
            )
            val singleKgitResult = kg(
                singleKgit,
                "config",
                "--worktree",
                "core.single",
                "yes"
            )
            assertEquals(singleGitResult.exitCode, singleKgitResult.exitCode)
            assertEquals(
                runGit(singleGit, "config", "--local", "--get", "core.single", environment = env)
                    .stdoutText(),
                kg(singleKgit, "config", "--local", "--get", "core.single").stdoutText()
            )
            assertFalse(Files.exists(singleGit.resolve(".git/config.worktree")))
            assertFalse(Files.exists(singleKgit.resolve(".git/config.worktree")))
        }
    }

    @Test
    fun worktreeMoveRepairMatchesGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()
            val gitBaseRoot = root.resolve("git")
            val kgitBaseRoot = root.resolve("kgit")

            fun makeWorld(name: String): Triple<Path, Path, List<Path>> {
                val source = root.resolve("$name-source")
                initGitRepository(source)
                Files.writeString(source.resolve("a.txt"), "a\n")
                commitAll(source, "one")
                gitOk(source, "branch", "side")
                val gitBase = gitBaseRoot.resolve(name)
                val kgitBase = kgitBaseRoot.resolve(name)
                copyTree(source, gitBase.resolve("repo"))
                copyTree(source, kgitBase.resolve("repo"))
                val worktrees = ArrayList<Path>()
                for (base in listOf(gitBase, kgitBase)) {
                    val main = base.resolve("repo")
                    val first = base.resolve("wt1")
                    val second = base.resolve("wt2")
                    gitOk(main, "worktree", "add", "-q", first.toString())
                    gitOk(main, "worktree", "add", "-q", second.toString(), "side")
                    if (base == gitBase) {
                        worktrees.add(first)
                        worktrees.add(second)
                    }
                }
                return Triple(gitBase, gitBase.resolve("repo"), worktrees)
            }

            fun normalize(text: String, base: Path): String =
                text.replace(base.toString(), "<root>")
                    .replace(gitBaseRoot.toString(), "<root>")
                    .replace(kgitBaseRoot.toString(), "<root>")
                    .replace(root.toString(), "<root>")

            fun metadata(base: Path, main: Path): Map<String, String> {
                val directory = main.resolve(".git/worktrees")
                if (!Files.isDirectory(directory)) return emptyMap()
                val result = LinkedHashMap<String, String>()
                Files.walk(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { it.fileName.toString() != "index" }
                        .sorted()
                        .forEach {
                            result[directory.relativize(it).toString()] =
                                normalize(Files.readString(it), base)
                        }
                }
                return result
            }

            fun dotGitFiles(base: Path): Map<String, String> {
                val result = LinkedHashMap<String, String>()
                Files.list(base).use { stream ->
                    stream.filter { Files.isDirectory(it) }
                        .sorted()
                        .forEach { directory ->
                            val dotGit = directory.resolve(".git")
                            if (Files.isRegularFile(dotGit)) {
                                result[directory.fileName.toString()] =
                                    normalize(Files.readString(dotGit), base)
                            }
                        }
                }
                return result
            }

            fun state(base: Path, main: Path): String = buildString {
                appendLine(normalize(gitOk(main, "worktree", "list"), base))
                appendLine(
                    normalize(gitOk(main, "worktree", "list", "--porcelain"), base)
                )
                appendLine(gitOk(main, "for-each-ref", "--format=%(refname) %(objectname)"))
                for ((name, value) in metadata(base, main)) {
                    appendLine("$name\n$value")
                }
                for ((name, value) in dotGitFiles(base)) {
                    appendLine("$name\n$value")
                }
            }

            fun assertSameState(
                label: String,
                gitBase: Path,
                gitMain: Path,
                kgitBase: Path,
                kgitMain: Path
            ) {
                assertEquals(
                    state(gitBase, gitMain),
                    state(kgitBase, kgitMain),
                    label
                )
            }

            fun runPair(
                label: String,
                gitRepo: Path,
                kgitRepo: Path,
                gitArgs: List<String>,
                kgitArgs: List<String>,
                gitBase: Path,
                kgitBase: Path,
                gitMain: Path,
                kgitMain: Path,
                sortStderr: Boolean = false
            ) {
                val gitResult = runGit(
                    gitRepo,
                    "worktree",
                    *gitArgs.toTypedArray(),
                    environment = env
                )
                val kgitResult = kg(
                    kgitRepo,
                    "worktree",
                    *kgitArgs.toTypedArray()
                )
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitBase),
                    normalize(kgitResult.stdoutText(), kgitBase),
                    label
                )
                val gitError = normalize(gitResult.stderr, gitBase)
                val kgitError = normalize(kgitResult.stderr, kgitBase)
                if (sortStderr) {
                    assertEquals(
                        gitError.lines().sorted(),
                        kgitError.lines().sorted(),
                        label
                    )
                } else {
                    assertEquals(gitError, kgitError, label)
                }
                assertSameState(label, gitBase, gitMain, kgitBase, kgitMain)
            }

            fun moveWorld(name: String): Pair<Triple<Path, Path, List<Path>>, Triple<Path, Path, List<Path>>> {
                val (gitBase, gitMain, _) = makeWorld("$name-git")
                val (kgitBase, kgitMain, _) = makeWorld("$name-kgit")
                return Triple(gitBase, gitMain, emptyList<Path>()) to
                    Triple(kgitBase, kgitMain, emptyList<Path>())
            }

            val (gitWorld, kgitWorld) = moveWorld("move")
            val gitMoveBase = gitWorld.first
            val kgitMoveBase = kgitWorld.first
            val gitMoveMain = gitWorld.second
            val kgitMoveMain = kgitWorld.second

            runPair(
                "move-basic",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", gitMoveBase.resolve("wt1").toString(),
                    gitMoveBase.resolve("moved1").toString()),
                listOf("move", kgitMoveBase.resolve("wt1").toString(),
                    kgitMoveBase.resolve("moved1").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )

            Files.createDirectories(gitMoveBase.resolve("dest"))
            Files.createDirectories(kgitMoveBase.resolve("dest"))
            runPair(
                "move-into-directory",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", gitMoveBase.resolve("wt2").toString(),
                    gitMoveBase.resolve("dest").toString()),
                listOf("move", kgitMoveBase.resolve("wt2").toString(),
                    kgitMoveBase.resolve("dest").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )

            gitOk(
                gitMoveMain,
                "worktree",
                "lock",
                "--reason",
                "hold",
                gitMoveBase.resolve("moved1").toString()
            )
            kg(
                kgitMoveMain,
                "worktree",
                "lock",
                "--reason",
                "hold",
                kgitMoveBase.resolve("moved1").toString()
            )
            runPair(
                "move-locked",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", "-f", gitMoveBase.resolve("moved1").toString(),
                    gitMoveBase.resolve("moved1b").toString()),
                listOf("move", "-f", kgitMoveBase.resolve("moved1").toString(),
                    kgitMoveBase.resolve("moved1b").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )
            runPair(
                "move-locked-force-force",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", "-f", "-f", gitMoveBase.resolve("moved1").toString(),
                    gitMoveBase.resolve("moved1b").toString()),
                listOf("move", "-f", "-f", kgitMoveBase.resolve("moved1").toString(),
                    kgitMoveBase.resolve("moved1b").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )

            Files.writeString(gitMoveBase.resolve("moved1b/u.txt"), "u\n")
            Files.writeString(kgitMoveBase.resolve("moved1b/u.txt"), "u\n")
            Files.writeString(gitMoveBase.resolve("moved1b/a.txt"), "dirty\n")
            Files.writeString(kgitMoveBase.resolve("moved1b/a.txt"), "dirty\n")
            runPair(
                "move-dirty",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", gitMoveBase.resolve("moved1b").toString(),
                    gitMoveBase.resolve("dirty-wt").toString()),
                listOf("move", kgitMoveBase.resolve("moved1b").toString(),
                    kgitMoveBase.resolve("dirty-wt").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )

            runPair(
                "move-main",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", gitMoveMain.toString(),
                    gitMoveBase.resolve("main-moved").toString()),
                listOf("move", kgitMoveMain.toString(),
                    kgitMoveBase.resolve("main-moved").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )
            runPair(
                "move-missing-parent",
                gitMoveMain,
                kgitMoveMain,
                listOf("move", gitMoveBase.resolve("dirty-wt").toString(),
                    gitMoveBase.resolve("missing/parent/wt").toString()),
                listOf("move", kgitMoveBase.resolve("dirty-wt").toString(),
                    kgitMoveBase.resolve("missing/parent/wt").toString()),
                gitMoveBase,
                kgitMoveBase,
                gitMoveMain,
                kgitMoveMain
            )

            // A manually moved worktree is repaired from the main worktree.
            val repairWorld = moveWorld("repair-linked")
            val repairGitBase = repairWorld.first.first
            val repairKgBase = repairWorld.second.first
            val repairGitMain = repairWorld.first.second
            val repairKgMain = repairWorld.second.second
            Files.move(
                repairGitBase.resolve("wt1"),
                repairGitBase.resolve("moved-wt")
            )
            Files.move(
                repairKgBase.resolve("wt1"),
                repairKgBase.resolve("moved-wt")
            )
            runPair(
                "repair-moved-worktree",
                repairGitMain,
                repairKgMain,
                listOf("repair", repairGitBase.resolve("moved-wt").toString()),
                listOf("repair", repairKgBase.resolve("moved-wt").toString()),
                repairGitBase,
                repairKgBase,
                repairGitMain,
                repairKgMain
            )
            runPair(
                "repair-noargs-after-move",
                repairGitMain,
                repairKgMain,
                listOf("repair"),
                listOf("repair"),
                repairGitBase,
                repairKgBase,
                repairGitMain,
                repairKgMain
            )

            // Moving the common repository breaks linked worktree .git files;
            // repair from the new main location. Message order follows the
            // filesystem, so compare sorted diagnostics.
            val mainWorld = moveWorld("repair-main")
            val mainGitBase = mainWorld.first.first
            val mainKgBase = mainWorld.second.first
            val mainGit = mainWorld.first.second
            val mainKg = mainWorld.second.second
            val movedGitMain = mainGitBase.resolve("moved-repo")
            val movedKgMain = mainKgBase.resolve("moved-repo")
            Files.move(mainGit, movedGitMain)
            Files.move(mainKg, movedKgMain)
            runPair(
                "repair-moved-main",
                movedGitMain,
                movedKgMain,
                listOf("repair"),
                listOf("repair"),
                mainGitBase,
                mainKgBase,
                movedGitMain,
                movedKgMain,
                sortStderr = true
            )

            val brokenWorld = moveWorld("repair-broken")
            val brokenGitBase = brokenWorld.first.first
            val brokenKgBase = brokenWorld.second.first
            val brokenGitMain = brokenWorld.first.second
            val brokenKgMain = brokenWorld.second.second
            Files.delete(brokenGitBase.resolve("wt1/.git"))
            Files.delete(brokenKgBase.resolve("wt1/.git"))
            runPair(
                "repair-missing-gitfile",
                brokenGitMain,
                brokenKgMain,
                listOf("repair", brokenGitBase.resolve("wt1").toString()),
                listOf("repair", brokenKgBase.resolve("wt1").toString()),
                brokenGitBase,
                brokenKgBase,
                brokenGitMain,
                brokenKgMain
            )

            val corruptWorld = moveWorld("repair-corrupt")
            val corruptGitBase = corruptWorld.first.first
            val corruptKgBase = corruptWorld.second.first
            val corruptGitMain = corruptWorld.first.second
            val corruptKgMain = corruptWorld.second.second
            Files.writeString(
                corruptGitBase.resolve("wt1/.git"),
                "gitdir: /nonexistent/worktrees/other\n"
            )
            Files.writeString(
                corruptKgBase.resolve("wt1/.git"),
                "gitdir: /nonexistent/worktrees/other\n"
            )
            runPair(
                "repair-corrupt-gitfile",
                corruptGitMain,
                corruptKgMain,
                listOf("repair", corruptGitBase.resolve("wt1").toString()),
                listOf("repair", corruptKgBase.resolve("wt1").toString()),
                corruptGitBase,
                corruptKgBase,
                corruptGitMain,
                corruptKgMain
            )
            runPair(
                "repair-invalid-path",
                corruptGitMain,
                corruptKgMain,
                listOf("repair", corruptGitBase.resolve("missing").toString()),
                listOf("repair", corruptKgBase.resolve("missing").toString()),
                corruptGitBase,
                corruptKgBase,
                corruptGitMain,
                corruptKgMain
            )
        }
    }

    @Test
    fun worktreeAddListRemoveMatchesGit() {
        requireGit()
        withTempDir { temporary ->
            val root = temporary.toRealPath()
            val gitBase = root.resolve("git")
            val kgitBase = root.resolve("kgit")
            val gitMain = gitBase.resolve("repo")
            val kgitMain = kgitBase.resolve("repo")
            initGitRepository(gitMain)
            Files.writeString(gitMain.resolve("a.txt"), "a\n")
            commitAll(gitMain, "one")
            gitOk(gitMain, "branch", "side")
            copyTree(gitMain, kgitMain)

            fun worktreePath(repository: Path, name: String): Path =
                repository.resolveSibling(name)

            fun normalize(text: String, base: Path): String =
                text.replace(base.toString(), "<root>")
                    .replace(root.toString(), "<root>")

            fun worktreeMetadata(base: Path): Map<String, String> {
                val directory = listOf(
                    base.resolve(".git/worktrees"),
                    base.resolve("worktrees")
                ).firstOrNull { Files.isDirectory(it) } ?: return emptyMap()
                val result = LinkedHashMap<String, String>()
                Files.walk(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .filter { it.fileName.toString() != "index" }
                        .sorted()
                        .forEach {
                            result[directory.relativize(it).toString()] =
                                normalize(Files.readString(it), base)
                        }
                }
                return result
            }

            fun reflogs(base: Path): Map<String, String> {
                val directory = listOf(
                    base.resolve(".git/logs"),
                    base.resolve("logs")
                ).firstOrNull { Files.isDirectory(it) } ?: return emptyMap()
                val result = LinkedHashMap<String, String>()
                Files.walk(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .sorted()
                        .forEach {
                            result[directory.relativize(it).toString()] =
                                normalize(Files.readString(it), base)
                        }
                }
                return result
            }

            fun refs(repository: Path): String =
                gitOk(repository, "for-each-ref", "--format=%(refname) %(objectname)")

            fun assertRepositoryState(
                label: String,
                gitRepository: Path,
                kgitRepository: Path,
                gitNormalizeBase: Path,
                kgitNormalizeBase: Path
            ) {
                assertEquals(refs(gitRepository), refs(kgitRepository), label)
                assertEquals(
                    worktreeMetadata(gitNormalizeBase),
                    worktreeMetadata(kgitNormalizeBase),
                    label
                )
                assertEquals(
                    reflogs(gitNormalizeBase),
                    reflogs(kgitNormalizeBase),
                    label
                )
            }

            fun scenario(
                label: String,
                gitRepository: Path,
                kgitRepository: Path,
                gitNormalizeBase: Path = gitBase,
                kgitNormalizeBase: Path = kgitBase,
                args: (Path) -> List<String>
            ) {
                val gitResult = runGit(
                    gitRepository,
                    "worktree",
                    *args(gitRepository).toTypedArray(),
                    environment = env
                )
                val kgitResult = kg(
                    kgitRepository,
                    "worktree",
                    *args(kgitRepository).toTypedArray()
                )
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitNormalizeBase),
                    normalize(kgitResult.stdoutText(), kgitNormalizeBase),
                    label
                )
                assertEquals(
                    normalize(gitResult.stderr, gitNormalizeBase),
                    normalize(kgitResult.stderr, kgitNormalizeBase),
                    label
                )
                assertRepositoryState(
                    label,
                    gitRepository,
                    kgitRepository,
                    gitNormalizeBase,
                    kgitNormalizeBase
                )
            }

            fun assertWorktreeMatches(label: String, gitPath: Path, kgitPath: Path) {
                assertEquals(
                    gitOk(gitPath, "ls-files", "--stage"),
                    gitOk(kgitPath, "ls-files", "--stage"),
                    label
                )
                assertEquals(
                    gitOk(gitPath, "status", "--porcelain"),
                    gitOk(kgitPath, "status", "--porcelain"),
                    label
                )
                for (name in listOf("a.txt", "b.txt")) {
                    val gitFile = gitPath.resolve(name)
                    val kgitFile = kgitPath.resolve(name)
                    assertEquals(Files.exists(gitFile), Files.exists(kgitFile), "$label $name")
                    if (Files.exists(gitFile)) {
                        assertEquals(
                            Files.readString(gitFile),
                            Files.readString(kgitFile),
                            "$label $name"
                        )
                    }
                }
            }

            val gitWt1 = worktreePath(gitMain, "wt1")
            val kgitWt1 = worktreePath(kgitMain, "wt1")
            scenario("add-default", gitMain, kgitMain) {
                listOf("add", worktreePath(it, "wt1").toString())
            }
            assertWorktreeMatches("add-default files", gitWt1, kgitWt1)

            scenario("list", gitMain, kgitMain) { listOf("list") }
            scenario("list-porcelain", gitMain, kgitMain) {
                listOf("list", "--porcelain")
            }

            val gitWt2 = worktreePath(gitMain, "wt2")
            val kgitWt2 = worktreePath(kgitMain, "wt2")
            scenario("add-existing", gitMain, kgitMain) {
                listOf("add", worktreePath(it, "wt2").toString(), "side")
            }
            assertWorktreeMatches("add-existing files", gitWt2, kgitWt2)

            val gitWt3 = worktreePath(gitMain, "wt3")
            val kgitWt3 = worktreePath(kgitMain, "wt3")
            scenario("add-detached", gitMain, kgitMain) {
                listOf("add", "--detach", worktreePath(it, "wt3").toString(), "HEAD")
            }
            assertWorktreeMatches("add-detached files", gitWt3, kgitWt3)

            val gitWt4 = worktreePath(gitMain, "wt4")
            val kgitWt4 = worktreePath(kgitMain, "wt4")
            scenario("add-branch", gitMain, kgitMain) {
                listOf("add", "-b", "topic", worktreePath(it, "wt4").toString())
            }
            assertWorktreeMatches("add-branch files", gitWt4, kgitWt4)

            Files.writeString(gitWt1.resolve("b.txt"), "b\n")
            Files.writeString(kgitWt1.resolve("b.txt"), "b\n")
            assertEquals(
                runGit(gitWt1, "add", "-A", environment = env).exitCode,
                kg(kgitWt1, "add", "-A").exitCode
            )
            assertEquals(
                runGit(
                    gitWt1,
                    "commit",
                    "-q",
                    "-m",
                    "two",
                    environment = env
                ).exitCode,
                kg(kgitWt1, "commit", "-q", "-m", "two").exitCode
            )
            assertRepositoryState("commit-in-linked", gitMain, kgitMain, gitBase, kgitBase)
            assertWorktreeMatches("commit-in-linked files", gitWt1, kgitWt1)
            assertEquals(
                gitOk(gitWt1, "log", "--oneline"),
                gitOk(kgitWt1, "log", "--oneline")
            )

            gitOk(gitMain, "branch", "rewind")
            gitOk(kgitMain, "branch", "rewind")
            val gitResetWorktree = worktreePath(gitWt1, "reset-branch")
            val kgitResetWorktree = worktreePath(kgitWt1, "reset-branch")
            scenario("add-reset-branch", gitWt1, kgitWt1) {
                listOf(
                    "add",
                    "-B",
                    "rewind",
                    worktreePath(it, "reset-branch").toString(),
                    "HEAD"
                )
            }
            assertWorktreeMatches(
                "add-reset-branch files",
                gitResetWorktree,
                kgitResetWorktree
            )

            scenario("list-from-linked", gitWt1, kgitWt1) { listOf("list") }

            val gitWt5 = worktreePath(gitWt1, "wt5")
            val kgitWt5 = worktreePath(kgitWt1, "wt5")
            scenario("add-from-linked", gitWt1, kgitWt1) {
                listOf("add", worktreePath(it, "wt5").toString())
            }
            assertWorktreeMatches("add-from-linked files", gitWt5, kgitWt5)

            Files.writeString(gitWt2.resolve("untracked.txt"), "u\n")
            Files.writeString(kgitWt2.resolve("untracked.txt"), "u\n")
            scenario("remove-dirty", gitMain, kgitMain) {
                listOf("remove", worktreePath(it, "wt2").toString())
            }
            scenario("remove-force", gitMain, kgitMain) {
                listOf("remove", "--force", worktreePath(it, "wt2").toString())
            }
            assertFalse(Files.exists(gitWt2))
            assertFalse(Files.exists(kgitWt2))

            scenario("lock", gitMain, kgitMain) {
                listOf(
                    "lock",
                    "--reason",
                    "testing",
                    worktreePath(it, "wt3").toString()
                )
            }
            scenario("list-locked", gitMain, kgitMain) {
                listOf("list", "--porcelain")
            }
            scenario("remove-locked", gitMain, kgitMain) {
                listOf("remove", worktreePath(it, "wt3").toString())
            }
            scenario("unlock", gitMain, kgitMain) {
                listOf("unlock", worktreePath(it, "wt3").toString())
            }
            scenario("remove-unlocked", gitMain, kgitMain) {
                listOf("remove", worktreePath(it, "wt3").toString())
            }

            val gitNoCheckout = worktreePath(gitMain, "no-checkout")
            val kgitNoCheckout = worktreePath(kgitMain, "no-checkout")
            scenario("add-no-checkout", gitMain, kgitMain) {
                listOf("add", "--no-checkout", worktreePath(it, "no-checkout").toString())
            }
            scenario("remove-no-checkout", gitMain, kgitMain) {
                listOf("remove", worktreePath(it, "no-checkout").toString())
            }
            scenario("remove-no-checkout-force", gitMain, kgitMain) {
                listOf(
                    "remove",
                    "--force",
                    worktreePath(it, "no-checkout").toString()
                )
            }
            assertFalse(Files.exists(gitNoCheckout))
            assertFalse(Files.exists(kgitNoCheckout))

            scenario("add-duplicate-main", gitMain, kgitMain) {
                listOf("add", worktreePath(it, "duplicate").toString(), "main")
            }
            val gitNonEmpty = worktreePath(gitMain, "nonempty")
            val kgitNonEmpty = worktreePath(kgitMain, "nonempty")
            Files.createDirectories(gitNonEmpty)
            Files.createDirectories(kgitNonEmpty)
            Files.writeString(gitNonEmpty.resolve("x.txt"), "x\n")
            Files.writeString(kgitNonEmpty.resolve("x.txt"), "x\n")
            scenario("add-nonempty", gitMain, kgitMain) {
                listOf("add", worktreePath(it, "nonempty").toString())
            }

            val gitPrune = worktreePath(gitMain, "prune")
            val kgitPrune = worktreePath(kgitMain, "prune")
            scenario("add-prune-target", gitMain, kgitMain) {
                listOf("add", worktreePath(it, "prune").toString())
            }
            deleteTree(gitPrune)
            deleteTree(kgitPrune)
            scenario("prune", gitMain, kgitMain) { listOf("prune") }
            assertFalse(Files.exists(gitPrune))
            assertFalse(Files.exists(kgitPrune))

            scenario("remove-main", gitMain, kgitMain) { listOf("remove", ".") }
            scenario("remove-missing", gitMain, kgitMain) {
                listOf("remove", it.resolve("missing").toString())
            }

            // A bare common repository can own linked worktrees with an unborn branch.
            val gitBareBase = root.resolve("bare-git")
            val kgitBareBase = root.resolve("bare-kgit")
            val gitBare = gitBareBase.resolve("repo.git")
            val kgitBare = kgitBareBase.resolve("repo.git")
            runGit(root, "init", "-q", "--bare", "-b", "main", gitBare.toString(), environment = env)
            runGit(root, "init", "-q", "--bare", "-b", "main", kgitBare.toString(), environment = env)
            scenario(
                "bare-add",
                gitBare,
                kgitBare,
                gitBareBase,
                kgitBareBase
            ) {
                listOf("add", worktreePath(it, "wt").toString())
            }
            scenario("bare-list", gitBare, kgitBare, gitBareBase, kgitBareBase) {
                listOf("list")
            }
            scenario("bare-list-porcelain", gitBare, kgitBare, gitBareBase, kgitBareBase) {
                listOf("list", "--porcelain")
            }

            val gitUnbornBase = root.resolve("unborn-git")
            val kgitUnbornBase = root.resolve("unborn-kgit")
            val gitUnborn = gitUnbornBase.resolve("repo")
            val kgitUnborn = kgitUnbornBase.resolve("repo")
            runGit(root, "init", "-q", "-b", "main", gitUnborn.toString(), environment = env)
            kg(root, "init", "-q", "-b", "main", kgitUnborn.toString())
            scenario(
                "unborn-add",
                gitUnborn,
                kgitUnborn,
                gitUnbornBase,
                kgitUnbornBase
            ) {
                listOf("add", worktreePath(it, "wt").toString())
            }
            scenario(
                "unborn-list",
                gitUnborn,
                kgitUnborn,
                gitUnbornBase,
                kgitUnbornBase
            ) { listOf("list") }
        }
    }

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach {
                Files.deleteIfExists(it)
            }
        }
    }

    @Test
    fun fetchMatchesGitForLocalRemotes() {
        requireGit()
        withTempDir { root ->
            fun setup(name: String): Triple<Path, Path, Path> {
                val base = root.resolve(name)
                val remote = base.resolve("remote.git")
                val work = base.resolve("work")
                val upstream = base.resolve("upstream")
                Files.createDirectories(base)
                runGit(
                    root,
                    "init",
                    "-q",
                    "--bare",
                    "-b",
                    "main",
                    remote.toString(),
                    environment = env
                )
                runGit(root, "clone", "-q", remote.toString(), work.toString(), environment = env)
                Files.writeString(work.resolve("a.txt"), "a\n")
                gitOk(work, "add", "-A")
                gitOk(work, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
                gitOk(work, "push", "-q", "origin", "main")
                runGit(
                    root,
                    "clone",
                    "-q",
                    remote.toString(),
                    upstream.toString(),
                    environment = env
                )
                return Triple(remote, work, upstream)
            }

            fun normalize(text: String, remote: Path): String =
                text.replace(remote.toString(), "<remote>")
                    .replace(remote.toString().removeSuffix(".git"), "<remote>")

            fun logs(repository: Path): Map<String, String> {
                val directory = if (Files.isDirectory(repository.resolve(".git/logs"))) {
                    repository.resolve(".git/logs")
                } else {
                    repository.resolve("logs")
                }
                if (!Files.isDirectory(directory)) return emptyMap()
                val result = LinkedHashMap<String, String>()
                Files.walk(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .sorted()
                        .forEach {
                            result[directory.relativize(it).toString()] =
                                Files.readString(it)
                        }
                }
                return result
            }

            fun fetchHead(repository: Path, remote: Path): String {
                val file = repository.resolve(".git/FETCH_HEAD")
                return if (Files.exists(file)) {
                    normalize(Files.readString(file), remote)
                } else {
                    ""
                }
            }

            fun scenario(
                name: String,
                prepareWork: (Path) -> Unit = {},
                prepareUpstream: (Path) -> Unit = {},
                useUrl: Boolean = false,
                addSecondRemote: Boolean = false,
                vararg args: String
            ) {
                val (gitRemote, gitWork, gitUpstream) = setup("git-$name")
                val (kgRemote, kgWork, kgUpstream) = setup("kgit-$name")
                if (addSecondRemote) {
                    gitOk(gitWork, "remote", "add", "second", gitRemote.toString())
                    gitOk(kgWork, "remote", "add", "second", kgRemote.toString())
                }
                prepareWork(gitWork)
                prepareWork(kgWork)
                prepareUpstream(gitUpstream)
                prepareUpstream(kgUpstream)
                val gitArgs = if (useUrl) {
                    arrayOf(gitRemote.toString()) + args.drop(1)
                } else {
                    args
                }
                val kgArgs = if (useUrl) {
                    arrayOf(kgRemote.toString()) + args.drop(1)
                } else {
                    args
                }
                val gitResult = runGit(gitWork, "fetch", *gitArgs, environment = env)
                val kgResult = kg(kgWork, "fetch", *kgArgs)
                assertEquals(gitResult.exitCode, kgResult.exitCode, name)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitRemote),
                    normalize(kgResult.stdoutText(), kgRemote),
                    name
                )
                assertEquals(
                    normalize(gitResult.stderr, gitRemote),
                    normalize(kgResult.stderr, kgRemote),
                    name
                )
                assertEquals(
                    gitOk(gitWork, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgWork, "for-each-ref", "--format=%(refname) %(objectname)"),
                    name
                )
                assertEquals(
                    fetchHead(gitWork, gitRemote),
                    fetchHead(kgWork, kgRemote),
                    name
                )
                assertEquals(logs(gitWork), logs(kgWork), name)
            }

            fun advanceMain(directory: Path) {
                Files.writeString(directory.resolve("b.txt"), "b\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
                gitOk(directory, "push", "-q", "origin", "main")
            }

            fun advanceWithSideAndTag(directory: Path) {
                advanceMain(directory)
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("s.txt"), "s\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "push", "-q", "origin", "side")
                gitOk(directory, "tag", "v1")
                gitOk(directory, "push", "-q", "origin", "v1")
                gitOk(directory, "checkout", "-q", "main")
            }

            fun pruneUpstream(directory: Path) {
                advanceWithSideAndTag(directory)
                gitOk(directory, "push", "-q", "origin", ":side")
            }

            fun localDiverge(directory: Path) {
                Files.writeString(directory.resolve("local.txt"), "local\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "local")
                gitOk(directory, "update-ref", "refs/remotes/origin/main", "HEAD")
            }

            fun localTag(directory: Path) {
                gitOk(directory, "tag", "v1")
            }

            fun upstreamTagOnly(directory: Path) {
                gitOk(directory, "tag", "v1")
                gitOk(directory, "push", "-q", "origin", "v1")
            }

            fun upstreamTagDifferent(directory: Path) {
                advanceMain(directory)
                gitOk(directory, "tag", "v1")
                gitOk(directory, "push", "-q", "origin", "v1")
            }

            fun upstreamAnnotatedTag(directory: Path) {
                advanceMain(directory)
                gitOk(directory, "-c", "tag.gpgsign=false", "tag", "-a", "-m", "release", "v1")
                gitOk(directory, "push", "-q", "origin", "v1")
            }

            scenario(
                "default",
                prepareUpstream = ::advanceWithSideAndTag
            )
            scenario("up-to-date")
            scenario("explicit", args = arrayOf("origin", "main"))
            scenario(
                "explicit-destination",
                args = arrayOf("origin", "main:refs/remotes/origin/other")
            )
            scenario(
                "wildcard",
                args = arrayOf("origin", "+refs/heads/*:refs/remotes/origin/*")
            )
            scenario("tags", prepareUpstream = ::upstreamTagOnly, args = arrayOf("--tags"))
            scenario("no-tags", prepareUpstream = ::upstreamTagOnly, args = arrayOf("--no-tags"))
            scenario(
                "tags-then-no-tags",
                prepareUpstream = ::upstreamTagOnly,
                args = arrayOf("--tags", "--no-tags")
            )
            scenario(
                "no-tags-then-tags",
                prepareUpstream = ::upstreamTagOnly,
                args = arrayOf("--no-tags", "--tags")
            )
            scenario("prune", prepareUpstream = ::pruneUpstream, args = arrayOf("--prune"))
            scenario("dry-run", prepareUpstream = ::advanceMain, args = arrayOf("--dry-run"))
            scenario("quiet", prepareUpstream = ::advanceMain, args = arrayOf("-q"))
            scenario(
                "non-fast-forward",
                prepareWork = ::localDiverge,
                prepareUpstream = ::advanceMain,
                args = arrayOf("origin", "main:refs/remotes/origin/main")
            )
            scenario(
                "forced-update",
                prepareWork = ::localDiverge,
                prepareUpstream = ::advanceMain,
                args = arrayOf("--force", "origin", "main:refs/remotes/origin/main")
            )
            scenario(
                "tag-clobber",
                prepareWork = ::localTag,
                prepareUpstream = ::upstreamTagDifferent,
                args = arrayOf("--tags")
            )
            scenario(
                "tag-update",
                prepareWork = ::localTag,
                prepareUpstream = ::upstreamTagDifferent,
                args = arrayOf("--force", "--tags")
            )
            scenario(
                "colon-destination",
                args = arrayOf("origin", ":refs/remotes/origin/zz")
            )
            scenario(
                "url",
                prepareUpstream = ::advanceMain,
                useUrl = true,
                args = arrayOf("url", "main")
            )
            scenario("all", prepareUpstream = ::advanceMain, args = arrayOf("--all"))
            scenario(
                "all-multiple",
                prepareUpstream = ::advanceMain,
                addSecondRemote = true,
                args = arrayOf("--all")
            )
            scenario(
                "all-multiple-quiet",
                prepareUpstream = ::advanceMain,
                addSecondRemote = true,
                args = arrayOf("--all", "-q")
            )
            scenario(
                "quiet-rejection",
                prepareWork = ::localDiverge,
                prepareUpstream = ::advanceMain,
                args = arrayOf("-q", "origin", "main:refs/remotes/origin/main")
            )
            scenario("bad-ref", args = arrayOf("origin", "nope"))
            scenario("bad-remote", args = arrayOf("nope"))
            scenario(
                "explicit-tag",
                prepareUpstream = ::upstreamTagOnly,
                args = arrayOf("origin", "v1")
            )
            scenario(
                "prune-tags",
                prepareUpstream = ::upstreamTagOnly,
                args = arrayOf("--prune", "--tags")
            )
            scenario(
                "annotated-tags",
                prepareUpstream = ::upstreamAnnotatedTag,
                args = arrayOf("--tags")
            )
            scenario(
                "annotated-default",
                prepareUpstream = ::upstreamAnnotatedTag
            )
        }
    }

    @Test
    fun pushMatchesGitForLocalBareRemotes() {
        requireGit()
        withTempDir { root ->
            fun setup(name: String): Pair<Path, Path> {
                val base = root.resolve(name)
                val remote = base.resolve("remote.git")
                val work = base.resolve("work")
                Files.createDirectories(base)
                runGit(root, "init", "-q", "--bare", "-b", "main", remote.toString(), environment = env)
                runGit(root, "clone", "-q", remote.toString(), work.toString(), environment = env)
                Files.writeString(work.resolve("a.txt"), "a\n")
                gitOk(work, "add", "-A")
                gitOk(work, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
                return remote to work
            }

            fun normalize(text: String, remote: Path): String =
                text.replace(remote.toString(), "<remote>")
                    .replace(remote.toString().removeSuffix(".git"), "<remote>")

            fun logs(repository: Path): Map<String, String> {
                val directory = if (Files.isDirectory(repository.resolve(".git/logs"))) {
                    repository.resolve(".git/logs")
                } else {
                    repository.resolve("logs")
                }
                if (!Files.isDirectory(directory)) return emptyMap()
                val result = LinkedHashMap<String, String>()
                Files.walk(directory).use { stream ->
                    stream.filter { Files.isRegularFile(it) }
                        .sorted()
                        .forEach {
                            result[directory.relativize(it).toString()] =
                                Files.readString(it)
                        }
                }
                return result
            }

            fun scenario(
                name: String,
                prepare: (Path) -> Unit = {},
                vararg args: String
            ) {
                val (gitRemote, gitWork) = setup("git-$name")
                val (kgRemote, kgWork) = setup("kgit-$name")
                prepare(gitWork)
                prepare(kgWork)
                val gitResult = runGit(gitWork, "push", *args, environment = env)
                val kgResult = kg(kgWork, "push", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, name)
                assertEquals(
                    normalize(gitResult.stdoutText(), gitRemote),
                    normalize(kgResult.stdoutText(), kgRemote),
                    name
                )
                assertEquals(
                    normalize(gitResult.stderr, gitRemote),
                    normalize(kgResult.stderr, kgRemote),
                    name
                )
                assertEquals(
                    gitOk(gitWork, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgWork, "for-each-ref", "--format=%(refname) %(objectname)"),
                    name
                )
                assertEquals(
                    gitOk(gitRemote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgRemote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    name
                )
                assertEquals(
                    gitOk(gitWork, "config", "--local", "--list").lines()
                        .filterNot { it.startsWith("remote.origin.url=") }
                        .sorted(),
                    gitOk(kgWork, "config", "--local", "--list").lines()
                        .filterNot { it.startsWith("remote.origin.url=") }
                        .sorted(),
                    name
                )
                assertEquals(logs(gitWork), logs(kgWork), name)
                assertEquals(logs(gitRemote), logs(kgRemote), name)
            }

            fun addCommit(directory: Path) {
                Files.writeString(directory.resolve("b.txt"), "b\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
            }

            fun addTag(directory: Path) {
                gitOk(directory, "tag", "v1")
            }

            fun addExistingTag(directory: Path) {
                gitOk(directory, "tag", "v1")
                gitOk(directory, "push", "-q", "origin", "v1")
                addCommit(directory)
                gitOk(directory, "tag", "-f", "v1")
            }

            fun addTopic(directory: Path) {
                gitOk(directory, "checkout", "-q", "-b", "topic")
                Files.writeString(directory.resolve("t.txt"), "t\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "topic")
            }

            fun addSide(directory: Path) {
                gitOk(directory, "branch", "side")
            }

            scenario("new", args = arrayOf("origin", "main"))
            scenario("update", ::addCommit, "origin", "main")
            scenario("up-to-date", args = arrayOf("origin", "main"))
            scenario("force", ::addCommit, "--force", "origin", "main")
            scenario("tag", ::addTag, "origin", "v1")
            scenario("tag-existing", ::addExistingTag, "origin", "v1")
            scenario("tag-force", ::addExistingTag, "--force", "origin", "v1")
            scenario("all", ::addSide, "--all", "origin")
            scenario("tags", ::addTag, "--tags", "origin")
            scenario("upstream", ::addTopic, "-u", "origin", "topic")
            scenario("no-upstream", ::addTopic, "origin")
            scenario("dry-run", ::addCommit, "--dry-run", "origin", "main")
            scenario("quiet", ::addCommit, "-q", "origin", "main")
            scenario("rename-destination", args = arrayOf("origin", "main:other"))
        }
    }

    @Test
    fun similarityRenameDetectionMatchesGit() {
        requireGit()
        withTempDir { root ->
            fun prepare(directory: Path) {
                initGitRepository(directory)
                Files.writeString(
                    directory.resolve("old.txt"),
                    (1..8).joinToString("\n", postfix = "\n")
                )
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "mv", "old.txt", "new.txt")
                Files.writeString(
                    directory.resolve("new.txt"),
                    (1..7).joinToString("\n", postfix = "\n") + "X\n"
                )
                gitOk(directory, "add", "-A")
            }

            fun runDiff(directory: Path, vararg args: String): GitResult =
                runGit(directory, "diff", *args, environment = env)

            val reference = root.resolve("git")
            val repo = root.resolve("kgit")
            prepare(reference)
            prepare(repo)
            for (args in listOf(
                listOf("--cached", "--name-status"),
                listOf("--cached", "--name-status", "-M"),
                listOf("--cached", "--name-status", "-M90"),
                listOf("--cached", "--name-status", "--no-renames"),
                listOf("--cached", "-M"),
                listOf("--cached", "--stat", "-M")
            )) {
                val gitResult = runGit(reference, "diff", *args.toTypedArray(), environment = env)
                val kgResult = kg(repo, "diff", *args.toTypedArray())
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgResult.stderr, args.joinToString(" "))
            }
            for (args in listOf(
                listOf("status", "--short"),
                listOf("status", "--porcelain=v2")
            )) {
                val gitResult = runGit(reference, *args.toTypedArray(), environment = env)
                val kgResult = kg(repo, *args.toTypedArray())
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
            }

            // A rewrite below the 50% threshold stays an add/delete pair.
            val lowGit = root.resolve("low-git")
            val lowKg = root.resolve("low-kg")
            for (directory in listOf(lowGit, lowKg)) {
                initGitRepository(directory)
                Files.writeString(directory.resolve("old.txt"), (1..8).joinToString("\n") + "\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "mv", "old.txt", "new.txt")
                Files.writeString(
                    directory.resolve("new.txt"),
                    "alpha\nbeta\ngamma\ndelta\nepsilon\nzeta\neta\ntheta\n"
                )
                gitOk(directory, "add", "-A")
            }
            val lowGitResult = runGit(
                lowGit,
                "diff",
                "--cached",
                "--name-status",
                "-M",
                environment = env
            )
            val lowKgResult = kg(lowKg, "diff", "--cached", "--name-status", "-M")
            assertEquals(lowGitResult.stdoutText(), lowKgResult.stdoutText())

            // Tree-to-tree and unstaged worktree diffs use the same detector.
            val treeGit = root.resolve("tree-git")
            val treeKg = root.resolve("tree-kg")
            for (directory in listOf(treeGit, treeKg)) {
                initGitRepository(directory)
                Files.writeString(directory.resolve("old.txt"), (1..8).joinToString("\n") + "\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "mv", "old.txt", "new.txt")
                Files.writeString(
                    directory.resolve("new.txt"),
                    (1..7).joinToString("\n", postfix = "\n") + "Y\n"
                )
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "rename")
            }
            val treeGitResult = runGit(
                treeGit,
                "diff",
                "HEAD~1",
                "HEAD",
                "--name-status",
                "-M",
                environment = env
            )
            val treeKgResult = kg(treeKg, "diff", "HEAD~1", "HEAD", "--name-status", "-M")
            assertEquals(treeGitResult.stdoutText(), treeKgResult.stdoutText())

            for (directory in listOf(treeGit, treeKg)) {
                Files.move(directory.resolve("new.txt"), directory.resolve("moved.txt"))
                Files.writeString(
                    directory.resolve("moved.txt"),
                    (1..7).joinToString("\n", postfix = "\n") + "Z\n"
                )
            }
            val worktreeGit = runGit(
                treeGit,
                "diff",
                "--name-status",
                "-M",
                environment = env
            )
            val worktreeKg = kg(treeKg, "diff", "--name-status", "-M")
            assertEquals(worktreeGit.stdoutText(), worktreeKg.stdoutText())
        }
    }

    @Test
    fun fsckMatchesGitForObjectsRefsAndIndex() {
        requireGit()
        withTempDir { root ->
            fun prepare(directory: Path) {
                initGitRepository(directory)
                Files.writeString(directory.resolve("a.txt"), "a\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            }

            fun addDanglingObjects(directory: Path) {
                val tree = gitOk(directory, "mktree").trim()
                runGit(
                    directory,
                    "commit-tree",
                    tree,
                    input = "dangling\n".encodeToByteArray(),
                    environment = env
                )
                runGit(
                    directory,
                    "hash-object",
                    "-w",
                    "--stdin",
                    input = "dangling blob\n".encodeToByteArray(),
                    environment = env
                )
            }

            fun compare(
                name: String,
                configure: (Path) -> Unit = {},
                vararg args: String
            ) {
                val reference = root.resolve("git-$name")
                val repo = root.resolve("kgit-$name")
                prepare(reference)
                prepare(repo)
                configure(reference)
                configure(repo)
                val gitResult = runGit(reference, "fsck", *args, environment = env)
                val kgResult = kg(repo, "fsck", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, name)
                assertEquals(
                    gitResult.stdoutText().lines().filter { it.isNotEmpty() }.sorted(),
                    kgResult.stdoutText().lines().filter { it.isNotEmpty() }.sorted(),
                    name
                )
                assertEquals(gitResult.stderr, kgResult.stderr, name)
            }

            compare("healthy")
            compare("no-dangling", args = arrayOf("--no-dangling"))
            compare("strict", args = arrayOf("--strict"))
            compare("connectivity", args = arrayOf("--connectivity-only"))
            compare("dangling", ::addDanglingObjects)
            compare("dangling-unreachable", ::addDanglingObjects, "--unreachable")
            compare("dangling-root", ::addDanglingObjects, "--root")

            compare(
                "missing-blob",
                { directory ->
                    val blob = gitOk(directory, "rev-parse", "HEAD:a.txt").trim()
                    Files.delete(
                        directory.resolve(".git/objects/${blob.take(2)}/${blob.drop(2)}")
                    )
                }
            )
            compare(
                "bad-ref",
                { directory ->
                    Files.writeString(
                        directory.resolve(".git/refs/heads/broken"),
                        "1111111111111111111111111111111111111111\n"
                    )
                }
            )
            compare(
                "bad-index",
                { directory ->
                    Files.write(directory.resolve(".git/index"), "garbage".encodeToByteArray())
                }
            )

            val corruptReference = root.resolve("git-corrupt-blob")
            val corruptRepo = root.resolve("kgit-corrupt-blob")
            prepare(corruptReference)
            prepare(corruptRepo)
            for (directory in listOf(corruptReference, corruptRepo)) {
                val blob = gitOk(directory, "rev-parse", "HEAD:a.txt").trim()
                val file = directory.resolve(".git/objects/${blob.take(2)}/${blob.drop(2)}")
                file.toFile().setWritable(true)
                Files.write(file, "garbage".encodeToByteArray())
            }
            val gitCorrupt = runGit(corruptReference, "fsck", environment = env)
            val kgCorrupt = kg(corruptRepo, "fsck")
            assertEquals(gitCorrupt.exitCode, kgCorrupt.exitCode)
            assertEquals(
                gitCorrupt.stdoutText().lines().filter { it.isNotEmpty() }.sorted(),
                kgCorrupt.stdoutText().lines().filter { it.isNotEmpty() }.sorted()
            )
            assertTrue(kgCorrupt.stderr.contains("object corrupt"), kgCorrupt.stderr)
        }
    }

    @Test
    fun logGraphMatchesGitForLinearBranchAndMergeHistories() {
        requireGit()
        withTempDir { root ->
            fun commit(directory: Path, message: String, epoch: Long) {
                runGit(
                    directory,
                    "commit",
                    "-q",
                    "--allow-empty",
                    "-m",
                    message,
                    environment = env + mapOf(
                        "GIT_AUTHOR_DATE" to "@$epoch +0000",
                        "GIT_COMMITTER_DATE" to "@$epoch +0000"
                    )
                )
            }

            fun merge(directory: Path, branch: String, message: String, epoch: Long) {
                runGit(
                    directory,
                    "merge",
                    "-q",
                    "--no-ff",
                    branch,
                    "-m",
                    message,
                    environment = env + mapOf(
                        "GIT_AUTHOR_DATE" to "@$epoch +0000",
                        "GIT_COMMITTER_DATE" to "@$epoch +0000"
                    )
                )
            }

            fun prepareMergeHistory(directory: Path) {
                initGitRepository(directory)
                commit(directory, "base", 100)
                gitOk(directory, "checkout", "-q", "-b", "side")
                commit(directory, "side1", 200)
                commit(directory, "side2", 300)
                gitOk(directory, "checkout", "-q", "main")
                commit(directory, "main1", 400)
                merge(directory, "side", "merge1", 500)
                commit(directory, "main2", 600)
                gitOk(directory, "checkout", "-q", "-b", "side2", "HEAD~2")
                commit(directory, "side2a", 700)
                gitOk(directory, "checkout", "-q", "main")
                commit(directory, "main3", 800)
                merge(directory, "side2", "merge2", 900)
            }

            val reference = root.resolve("git")
            val repo = root.resolve("kgit")
            prepareMergeHistory(reference)
            prepareMergeHistory(repo)

            fun runLog(vararg args: String) {
                val gitResult = runGit(reference, "log", *args, environment = env)
                val kgResult = kg(repo, "log", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgResult.stderr, args.joinToString(" "))
            }

            runLog("--graph", "--oneline")
            runLog("--graph")
            runLog("--graph", "--format=%h %s")
            runLog("--graph", "--oneline", "-n", "2")
            runLog("--graph", "--oneline", "-n", "4")
            runLog("--graph", "--first-parent", "--oneline")

            val linearGit = root.resolve("linear-git")
            val linearKg = root.resolve("linear-kgit")
            for (directory in listOf(linearGit, linearKg)) {
                initGitRepository(directory)
                Files.writeString(directory.resolve("a.txt"), "one\n")
                gitOk(directory, "add", "-A")
                commit(directory, "one", 100)
                Files.writeString(directory.resolve("a.txt"), "two\n")
                gitOk(directory, "add", "-A")
                commit(directory, "two", 200)
            }
            for (args in listOf(
                listOf("--graph", "-p", "-1"),
                listOf("--graph", "--stat", "-1"),
                listOf("--graph", "--name-only", "-1"),
                listOf("--graph", "--name-status", "-1")
            )) {
                val gitResult = runGit(linearGit, "log", *args.toTypedArray(), environment = env)
                val kgResult = kg(linearKg, "log", *args.toTypedArray())
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
            }
        }
    }

    @Test
    fun logGraphAllMatchesGitForUnmergedBranches() {
        requireGit()
        withTempDir { root ->
            fun commit(directory: Path, message: String, epoch: Long) {
                runGit(
                    directory,
                    "commit",
                    "-q",
                    "--allow-empty",
                    "-m",
                    message,
                    environment = env + mapOf(
                        "GIT_AUTHOR_DATE" to "@$epoch +0000",
                        "GIT_COMMITTER_DATE" to "@$epoch +0000"
                    )
                )
            }

            fun prepare(directory: Path) {
                initGitRepository(directory)
                commit(directory, "base", 100)
                gitOk(directory, "checkout", "-q", "-b", "a")
                commit(directory, "a1", 200)
                commit(directory, "a2", 300)
                gitOk(directory, "checkout", "-q", "main")
                commit(directory, "m1", 400)
                gitOk(directory, "checkout", "-q", "-b", "b")
                commit(directory, "b1", 500)
                gitOk(directory, "checkout", "-q", "main")
            }

            val reference = root.resolve("git")
            val repo = root.resolve("kgit")
            prepare(reference)
            prepare(repo)
            for (args in listOf(
                listOf("--graph", "--oneline", "--all"),
                listOf("--graph", "--all")
            )) {
                val gitResult = runGit(reference, "log", *args.toTypedArray(), environment = env)
                val kgResult = kg(repo, "log", *args.toTypedArray())
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
            }
        }
    }

    @Test
    fun describeMatchesGitForTagsDistancesAndFilters() {
        requireGit()
        withTempDir { root ->
            fun commit(directory: Path, message: String, epoch: Long) {
                val dateEnv = mapOf(
                    "GIT_AUTHOR_DATE" to "@$epoch +0000",
                    "GIT_COMMITTER_DATE" to "@$epoch +0000"
                )
                runGit(
                    directory,
                    "commit",
                    "-q",
                    "--allow-empty",
                    "-m",
                    message,
                    environment = env + dateEnv
                )
            }

            fun prepare(directory: Path) {
                initGitRepository(directory)
                Files.writeString(directory.resolve("tracked.txt"), "tracked\n")
                gitOk(directory, "add", "-A")
                commit(directory, "one", 1700000100)
                commit(directory, "two", 1700000200)
                commit(directory, "three", 1700000300)
                commit(directory, "four", 1700000400)
                runGit(
                    directory,
                    "tag",
                    "-a",
                    "-m",
                    "t1",
                    "v1",
                    "HEAD~2",
                    environment = env + mapOf("GIT_COMMITTER_DATE" to "@1700000450 +0000")
                )
                runGit(
                    directory,
                    "tag",
                    "-a",
                    "-m",
                    "t2",
                    "v2",
                    "HEAD~1",
                    environment = env + mapOf("GIT_COMMITTER_DATE" to "@1700000460 +0000")
                )
                gitOk(directory, "tag", "light", "HEAD~3")
                gitOk(directory, "checkout", "-q", "-b", "side", "HEAD~3")
                commit(directory, "side", 1700000500)
                gitOk(directory, "checkout", "-q", "main")
                runGit(
                    directory,
                    "merge",
                    "-q",
                    "--no-ff",
                    "side",
                    "-m",
                    "merge",
                    environment = env + mapOf(
                        "GIT_AUTHOR_DATE" to "@1700000600 +0000",
                        "GIT_COMMITTER_DATE" to "@1700000600 +0000"
                    )
                )
            }

            val reference = root.resolve("git")
            val repo = root.resolve("kgit")
            prepare(reference)
            prepare(repo)

            fun runDescribe(vararg args: String) {
                val gitResult = runGit(reference, "describe", *args, environment = env)
                val kgResult = kg(repo, "describe", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgResult.stderr, args.joinToString(" "))
            }

            runDescribe()
            runDescribe("--always")
            runDescribe("--long")
            runDescribe("--tags")
            runDescribe("--abbrev=10")
            runDescribe("--exact-match")
            runDescribe("--match=v*")
            runDescribe("--tags", "--exclude=v2")
            runDescribe("--all")
            runDescribe("--first-parent")
            runDescribe("HEAD", "HEAD~1")
            Files.writeString(repo.resolve("tracked.txt"), "dirty\n")
            Files.writeString(reference.resolve("tracked.txt"), "dirty\n")
            runDescribe("--dirty")
        }
    }

    @Test
    fun cleanMatchesGitForUntrackedAndIgnoredFiles() {
        requireGit()
        withTempDir { root ->
            val base = root.resolve("base")
            initGitRepository(base)
            Files.writeString(base.resolve("tracked.txt"), "tracked\n")
            Files.writeString(base.resolve(".gitignore"), "*.log\nignored-dir/\n")
            gitOk(base, "add", "-A")
            gitOk(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            Files.createDirectories(base.resolve("ud/sub"))
            Files.createDirectories(base.resolve("mix"))
            Files.createDirectories(base.resolve("ignored-dir"))
            Files.createDirectories(base.resolve("empty"))
            Files.createDirectories(base.resolve("nested"))
            Files.writeString(base.resolve("ud/f.txt"), "u\n")
            Files.writeString(base.resolve("ud/sub/f.txt"), "u2\n")
            Files.writeString(base.resolve("ud/i.log"), "i\n")
            Files.writeString(base.resolve("mix/i.log"), "x\n")
            Files.writeString(base.resolve("mix/u.txt"), "y\n")
            Files.writeString(base.resolve("ignored-dir/z"), "z\n")
            Files.writeString(base.resolve("top.log"), "i\n")
            Files.writeString(base.resolve("untracked.txt"), "n\n")
            Files.createSymbolicLink(base.resolve("link"), Path.of("tracked.txt"))
            gitOk(base.resolve("nested"), "init", "-q")
            Files.writeString(base.resolve("nested/n.txt"), "n\n")

            fun fileTree(directory: Path): List<String> {
                val result = ArrayList<String>()
                Files.walk(directory).use { stream ->
                    stream.forEach { path ->
                        if (path == directory) return@forEach
                        val relative = directory.relativize(path).toString()
                        if (relative.split('/').contains(".git")) return@forEach
                        result.add(if (Files.isDirectory(path)) "$relative/" else relative)
                    }
                }
                return result.sorted()
            }

            fun scenario(
                name: String,
                args: List<String>,
                config: String? = null,
                subdirectory: Boolean = false
            ) {
                val reference = root.resolve("git-$name")
                val repo = root.resolve("kgit-$name")
                copyTree(base, reference)
                copyTree(base, repo)
                if (config != null) {
                    gitOk(reference, "config", "clean.requireForce", config)
                    gitOk(repo, "config", "clean.requireForce", config)
                }
                val gitDirectory =
                    if (subdirectory) reference.resolve("sub") else reference
                val kgDirectory = if (subdirectory) repo.resolve("sub") else repo
                if (subdirectory) {
                    Files.createDirectories(gitDirectory)
                    Files.createDirectories(kgDirectory)
                    Files.writeString(gitDirectory.resolve("u.txt"), "u\n")
                    Files.writeString(kgDirectory.resolve("u.txt"), "u\n")
                    Files.createDirectories(gitDirectory.resolve("ud"))
                    Files.createDirectories(kgDirectory.resolve("ud"))
                    Files.writeString(gitDirectory.resolve("ud/x.txt"), "x\n")
                    Files.writeString(kgDirectory.resolve("ud/x.txt"), "x\n")
                }
                val gitResult = runGit(
                    gitDirectory,
                    "clean",
                    *args.toTypedArray(),
                    environment = env
                )
                val kgResult = kg(kgDirectory, "clean", *args.toTypedArray())
                assertEquals(gitResult.exitCode, kgResult.exitCode, name)
                // Git reports paths in filesystem traversal order, which is
                // not stable across otherwise identical directory copies.
                assertEquals(
                    gitResult.stdoutText().lines().sorted(),
                    kgResult.stdoutText().lines().sorted(),
                    name
                )
                assertEquals(gitResult.stderr, kgResult.stderr, name)
                assertEquals(fileTree(reference), fileTree(repo), name)
            }

            scenario("dry", listOf("-n"))
            scenario("dry-d", listOf("-nd"))
            scenario("dry-x", listOf("-ndx"))
            scenario("dry-X", listOf("-ndX"))
            scenario("force", listOf("-f"))
            scenario("force-d", listOf("-fd"))
            scenario("force-x", listOf("-fdx"))
            scenario("force-X", listOf("-fdX"))
            scenario("x-X", listOf("-f", "-x", "-X"))
            scenario("quiet", listOf("-ndq"))
            scenario("path-file", listOf("-n", "--", "ud/f.txt"))
            scenario("path-dir", listOf("-n", "--", "ud/"))
            scenario("nested", listOf("-ndff", "--", "nested"))
            scenario("exclude", listOf("-ndx", "-e", "*.log"))
            scenario("exclude-dir", listOf("-ndx", "-e", "ignored-dir"))
            scenario("no-force-config", listOf("-d"), config = "false")
            scenario("subdir-default", listOf("-n"), subdirectory = true)
            scenario("subdir-d", listOf("-nd"), subdirectory = true)
            scenario("subdir-parent", listOf("-n", "--", "../top.log"), subdirectory = true)
        }
    }

    @Test
    fun forEachRefMatchesGitFormatsAndSorting() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "a\n")
                gitOk(directory, "add", "-A")
                gitOk(
                    directory,
                    "-c",
                    "commit.gpgsign=false",
                    "commit",
                    "-q",
                    "-m",
                    "one subject\n\nbody line"
                )
                gitOk(directory, "tag", "v1")
                gitOk(
                    directory,
                    "-c",
                    "tag.gpgsign=false",
                    "tag",
                    "-a",
                    "-m",
                    "tag subject\n\ntag body",
                    "v2"
                )
                gitOk(directory, "branch", "topic")
                gitOk(directory, "update-ref", "refs/remotes/origin/main", "HEAD")
                gitOk(
                    directory,
                    "symbolic-ref",
                    "refs/remotes/origin/HEAD",
                    "refs/remotes/origin/main"
                )
            }

            fun runFormat(vararg args: String) {
                val gitResult = runGit(reference, "for-each-ref", *args, environment = env)
                val kgResult = kg(repo, "for-each-ref", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgResult.stderr, args.joinToString(" "))
            }

            runFormat()
            runFormat(
                "--format=%(refname) %(objectname) %(objectname:short) %(objecttype) " +
                    "%(subject) %(authorname) %(authoremail) %(HEAD) %(symref)"
            )
            runFormat(
                "--format=%(refname) A=%(authordate) C=%(committerdate) " +
                    "CR=%(creatordate) T=%(taggerdate)"
            )
            runFormat("--format=%(refname:short) %(objectname:short)")
            runFormat("--format=--- %(refname) body=[%(body)] contents=[%(contents)]")
            runFormat("--sort=-refname", "--format=%(refname)")
            runFormat("--count=2", "--format=%(refname)")
            runFormat("--format=%(refname)", "refs/tags/*")
            runFormat("--format=%(refname)", "refs/heads/*", "refs/tags/v1")
            runFormat("--format=%(refname) %(subject)", "--shell")
            runFormat("--format=%(refname)", "--merged")
            runFormat("--format=%(refname)", "--no-merged")
            runFormat("--format=%(refname)", "--contains=HEAD~1")
            runFormat("--format=%(refname)", "--no-contains=HEAD")
            runFormat("--format=%(refname)", "--points-at=HEAD")
            runFormat("--format=%(refname)", "--points-at=refs/tags/v2^{}")
            runFormat("--format=%(refname)", "--merged=nope")
            runFormat("--format=%(refname)", "--contains=nope")
            runFormat("--format=%(refname)", "--points-at=nope")
            runFormat("--format=%(nope)")
            runFormat("--sort=nope")
        }
    }

    @Test
    fun reflogDeleteMatchesGit() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "a\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "two")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "three")
                gitOk(directory, "checkout", "-q", "-b", "side")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "side")
                gitOk(directory, "reset", "-q", "--hard", "HEAD~1")
                gitOk(directory, "checkout", "-q", "main")
            }

            fun runDelete(vararg args: String) {
                val gitResult = runGit(reference, "reflog", "delete", *args, environment = env)
                val kgResult = kg(repo, "reflog", "delete", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgResult.stderr, args.joinToString(" "))
                assertContentEquals(
                    Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                    Files.readAllBytes(repo.resolve(".git/logs/HEAD")),
                    args.joinToString(" ")
                )
                assertEquals(
                    gitOk(reference, "rev-parse", "HEAD"),
                    gitOk(repo, "rev-parse", "HEAD"),
                    args.joinToString(" ")
                )
                assertEquals(
                    gitOk(reference, "rev-parse", "side"),
                    gitOk(repo, "rev-parse", "side"),
                    args.joinToString(" ")
                )
            }

            runDelete("HEAD@{1}")
            runDelete("HEAD@{0}")
            runDelete("HEAD@{99}")
            runDelete("-n", "HEAD@{0}")
            runDelete("side@{0}")
            runDelete("--updateref", "side@{0}")
            runDelete("nope@{0}")
            runDelete("HEAD")
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/refs/heads/side")),
                Files.readAllBytes(repo.resolve(".git/logs/refs/heads/side"))
            )
        }
    }

    @Test
    fun remoteCommandMatchesGitConfigAndTrackingRefs() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.writeString(reference.resolve("a.txt"), "a\n")
            Files.writeString(repo.resolve("a.txt"), "a\n")
            for (directory in listOf(reference, repo)) {
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            }

            fun runRemote(vararg args: String) {
                val gitResult = runGit(reference, "remote", *args, environment = env)
                val kgResult = kg(repo, "remote", *args)
                assertEquals(gitResult.exitCode, kgResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgResult.stderr, args.joinToString(" "))
                assertEquals(
                    gitOk(reference, "config", "--local", "--list").lines().sorted(),
                    gitOk(repo, "config", "--local", "--list").lines().sorted(),
                    args.joinToString(" ")
                )
                assertEquals(
                    gitOk(reference, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(repo, "for-each-ref", "--format=%(refname) %(objectname)"),
                    args.joinToString(" ")
                )
            }

            runRemote("add", "origin", "/tmp/upstream")
            runRemote("-v")
            runRemote("get-url", "origin")
            runRemote("set-url", "origin", "/tmp/moved")
            runRemote("set-url", "--push", "origin", "/tmp/push")
            runRemote("get-url", "--push", "origin")
            runRemote("add", "other", "/tmp/other")
            runRemote()

            for (directory in listOf(reference, repo)) {
                gitOk(directory, "update-ref", "refs/remotes/origin/main", "HEAD")
                gitOk(
                    directory,
                    "symbolic-ref",
                    "refs/remotes/origin/HEAD",
                    "refs/remotes/origin/main"
                )
                gitOk(directory, "config", "branch.main.remote", "origin")
                gitOk(directory, "config", "branch.main.merge", "refs/heads/main")
            }
            runRemote("rename", "origin", "upstream")
            runRemote("get-url", "upstream")
            runRemote("remove", "upstream")
            runRemote("remove", "upstream")
        }
    }

    @Test
    fun partialCommitUsesWorktreeContentAndKeepsOtherStagedChanges() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("a.txt"), "a1\n")
                Files.writeString(directory.resolve("b.txt"), "b1\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                Files.writeString(directory.resolve("a.txt"), "a-worktree\n")
                Files.writeString(directory.resolve("b.txt"), "b-staged\n")
                gitOk(directory, "add", "b.txt")
            }
            val gitCommit = runGit(
                reference,
                "commit",
                "-m",
                "partial",
                "--",
                "a.txt",
                environment = env
            )
            val kgCommit = kg(repo, "commit", "-m", "partial", "--", "a.txt")
            assertEquals(gitCommit.exitCode, kgCommit.exitCode)
            assertEquals(
                gitCommit.stdoutText().lineSequence().first(),
                kgCommit.stdoutText().lineSequence().first()
            )
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD"),
                gitOk(repo, "rev-parse", "HEAD")
            )
            assertEquals(
                gitOk(reference, "cat-file", "-p", "HEAD"),
                gitOk(repo, "cat-file", "-p", "HEAD")
            )
            assertEquals(
                gitOk(reference, "ls-files", "-s"),
                gitOk(repo, "ls-files", "-s")
            )
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
            assertEquals("M  b.txt", gitOk(repo, "status", "--porcelain").trim())
            assertEquals("a-worktree\n", Files.readString(repo.resolve("a.txt")))
            assertEquals(
                Files.readString(reference.resolve("a.txt")),
                Files.readString(repo.resolve("a.txt"))
            )
        }
    }

    @Test
    fun partialCommitEdgeCasesMatchGit() {
        requireGit()
        withTempDir { root ->
            val base = root.resolve("base")
            initGitRepository(base)
            Files.writeString(base.resolve("a.txt"), "a1\n")
            Files.writeString(base.resolve("b.txt"), "b1\n")
            Files.createDirectories(base.resolve("dir"))
            Files.writeString(base.resolve("dir/d.txt"), "d1\n")
            Files.writeString(base.resolve("x.txt"), "x1\n")
            gitOk(base, "add", "-A")
            gitOk(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")

            data class Scenario(
                val name: String,
                val prepare: (Path) -> Unit,
                val args: List<String>,
                val expectSuccess: Boolean
            )

            val scenarios = listOf(
                Scenario(
                    "untracked",
                    { Files.writeString(it.resolve("new.txt"), "new\n") },
                    listOf("commit", "-m", "new", "new.txt"),
                    false
                ),
                Scenario(
                    "deleted",
                    { Files.delete(it.resolve("a.txt")) },
                    listOf("commit", "-m", "delete", "a.txt"),
                    true
                ),
                Scenario(
                    "directory with other unstaged change",
                    {
                        Files.writeString(it.resolve("a.txt"), "a2\n")
                        Files.writeString(it.resolve("dir/d.txt"), "d2\n")
                    },
                    listOf("commit", "-m", "dir", "dir"),
                    true
                ),
                Scenario(
                    "nothing to commit",
                    {
                        Files.writeString(it.resolve("b.txt"), "b2\n")
                        runGit(it, "add", "b.txt", environment = env)
                    },
                    listOf("commit", "-m", "nothing", "a.txt"),
                    false
                ),
                Scenario(
                    "-a with pathspec",
                    { Files.writeString(it.resolve("a.txt"), "a2\n") },
                    listOf("commit", "-a", "-m", "mixed", "a.txt"),
                    false
                )
            )

            for ((index, scenario) in scenarios.withIndex()) {
                val reference = root.resolve("git-$index")
                val repo = root.resolve("kgit-$index")
                copyTree(base, reference)
                copyTree(base, repo)
                scenario.prepare(reference)
                scenario.prepare(repo)
                val gitResult = runGit(
                    reference,
                    *scenario.args.toTypedArray(),
                    environment = env
                )
                val kgResult = kg(repo, *scenario.args.toTypedArray())
                assertEquals(gitResult.exitCode, kgResult.exitCode, scenario.name)
                assertEquals(gitResult.stderr, kgResult.stderr, scenario.name)
                if (scenario.expectSuccess) {
                    assertEquals(
                        gitResult.stdoutText().lineSequence().first(),
                        kgResult.stdoutText().lineSequence().first(),
                        scenario.name
                    )
                } else {
                    assertEquals(gitResult.stdoutText(), kgResult.stdoutText(), scenario.name)
                }
                assertEquals(
                    gitOk(reference, "rev-parse", "HEAD"),
                    gitOk(repo, "rev-parse", "HEAD"),
                    scenario.name
                )
                assertEquals(
                    gitOk(reference, "cat-file", "-p", "HEAD"),
                    gitOk(repo, "cat-file", "-p", "HEAD"),
                    scenario.name
                )
                assertEquals(
                    gitOk(reference, "ls-files", "-s"),
                    gitOk(repo, "ls-files", "-s"),
                    scenario.name
                )
                assertEquals(
                    gitOk(reference, "status", "--porcelain"),
                    gitOk(repo, "status", "--porcelain"),
                    scenario.name
                )
            }
        }
    }

    @Test
    fun mergeSquashMatchesGitForFastForwardAndThreeWay() {
        requireGit()
        withTempDir { root ->
            fun prepare(directory: Path, diverge: Boolean) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("s.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                if (diverge) {
                    Files.writeString(directory.resolve("m.txt"), "main\n")
                    gitOk(directory, "add", "-A")
                    gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
                }
            }

            for (diverge in listOf(false, true)) {
                val caseRoot = root.resolve(if (diverge) "diverge" else "fast-forward")
                val (reference, repo) = initPair(caseRoot)
                prepare(reference, diverge)
                prepare(repo, diverge)
                val beforeHead = gitOk(reference, "rev-parse", "HEAD")

                val gitSquash = runGit(reference, "merge", "--squash", "side")
                val kgSquash = kg(repo, "merge", "--squash", "side")
                assertEquals(gitSquash.exitCode, kgSquash.exitCode, "squash exit ($diverge)")
                assertEquals(gitSquash.stderr, kgSquash.stderr, "squash stderr ($diverge)")
                assertContentEquals(
                    Files.readAllBytes(reference.resolve(".git/SQUASH_MSG")),
                    Files.readAllBytes(repo.resolve(".git/SQUASH_MSG")),
                    "SQUASH_MSG ($diverge)"
                )
                assertEquals(beforeHead, gitOk(repo, "rev-parse", "HEAD"))
                assertEquals(
                    gitOk(reference, "ls-files", "-s"),
                    gitOk(repo, "ls-files", "-s")
                )
                assertEquals(
                    gitOk(reference, "status", "--porcelain"),
                    gitOk(repo, "status", "--porcelain")
                )
                assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
                if (diverge) {
                    assertContentEquals(
                        Files.readAllBytes(reference.resolve(".git/AUTO_MERGE")),
                        Files.readAllBytes(repo.resolve(".git/AUTO_MERGE"))
                    )
                }

                val gitCommit = runGit(
                    reference,
                    "commit",
                    "--no-edit",
                    environment = env
                )
                val kgCommit = kg(repo, "commit", "--no-edit")
                assertEquals(gitCommit.exitCode, kgCommit.exitCode, "commit exit ($diverge)")
                assertEquals(
                    gitCommit.stdoutText().lineSequence().first(),
                    kgCommit.stdoutText().lineSequence().first(),
                    "commit summary ($diverge)"
                )
                assertContentEquals(
                    Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                    Files.readAllBytes(repo.resolve(".git/logs/HEAD")),
                    "commit reflog ($diverge)"
                )
                assertFalse(Files.exists(repo.resolve(".git/SQUASH_MSG")))
            }
        }
    }

    @Test
    fun mergeSquashConflictMatchesGitAndKeepsTheConflictMessage() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "base\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
                gitOk(directory, "checkout", "-q", "-b", "side")
                Files.writeString(directory.resolve("f.txt"), "side\n")
                Files.writeString(directory.resolve("s.txt"), "side\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
                gitOk(directory, "checkout", "-q", "main")
                Files.writeString(directory.resolve("f.txt"), "main\n")
                gitOk(directory, "add", "-A")
                gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
            }
            val gitSquash = runGit(reference, "merge", "--squash", "side")
            val kgSquash = kg(repo, "merge", "--squash", "side")
            assertEquals(gitSquash.exitCode, kgSquash.exitCode)
            assertEquals(gitSquash.stdoutText(), kgSquash.stdoutText())
            for (name in listOf("SQUASH_MSG", "MERGE_MSG", "AUTO_MERGE")) {
                assertContentEquals(
                    Files.readAllBytes(reference.resolve(".git/$name")),
                    Files.readAllBytes(repo.resolve(".git/$name")),
                    name
                )
            }
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )

            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve("f.txt"), "resolved\n")
                gitOk(directory, "add", "-A")
            }
            val gitCommit = runGit(
                reference,
                "commit",
                "--no-edit",
                environment = env
            )
            val kgCommit = kg(repo, "commit", "--no-edit")
            assertEquals(gitCommit.exitCode, kgCommit.exitCode)
            assertEquals(
                gitCommit.stdoutText().lineSequence().first(),
                kgCommit.stdoutText().lineSequence().first()
            )
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD"),
                gitOk(repo, "rev-parse", "HEAD")
            )
            assertEquals(
                gitOk(reference, "log", "-1", "--pretty=%B"),
                gitOk(repo, "log", "-1", "--pretty=%B")
            )
            assertContentEquals(
                Files.readAllBytes(reference.resolve(".git/logs/HEAD")),
                Files.readAllBytes(repo.resolve(".git/logs/HEAD"))
            )
        }
    }

    @Test
    fun cloneOfDetachedSourcePrefersConfiguredDefaultBranch() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            Files.writeString(source.resolve("a.txt"), "a\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
            gitOk(source, "branch", "aaa")
            gitOk(source, "branch", "trunk")
            gitOk(source, "checkout", "-q", "--detach", "HEAD")

            val global = root.resolve("global.gitconfig")
            Files.writeString(global, "[init]\n\tdefaultBranch = trunk\n")
            val cloneEnv = env + mapOf(
                "GIT_CONFIG_GLOBAL" to global.toString(),
                "GIT_CONFIG_NOSYSTEM" to "1"
            )
            val gitClone = root.resolve("git-clone")
            val kgClone = root.resolve("kg-clone")
            assertEquals(
                0,
                runGit(
                    root,
                    "clone",
                    "-q",
                    source.toString(),
                    gitClone.toString(),
                    environment = cloneEnv
                ).exitCode
            )
            assertEquals(
                0,
                runKg(
                    root,
                    "clone",
                    "-q",
                    source.toString(),
                    kgClone.toString(),
                    env = cloneEnv
                ).exitCode
            )
            assertEquals(
                gitOk(gitClone, "symbolic-ref", "--short", "HEAD"),
                gitOk(kgClone, "symbolic-ref", "--short", "HEAD")
            )
            assertEquals("trunk", gitOk(kgClone, "symbolic-ref", "--short", "HEAD").trim())
            assertEquals(
                gitOk(gitClone, "for-each-ref", "--format=%(refname) %(objectname)"),
                gitOk(kgClone, "for-each-ref", "--format=%(refname) %(objectname)")
            )
            assertEquals(
                gitOk(gitClone, "status", "--porcelain"),
                gitOk(kgClone, "status", "--porcelain")
            )
        }
    }

    @Test
    fun updateRefStdinMatchesGitAtomically() {
        requireGit()
        withTempDir { root ->
            val base = root.resolve("base")
            initGitRepository(base)
            Files.writeString(base.resolve("a.txt"), "one\n")
            gitOk(base, "add", "-A")
            gitOk(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
            gitOk(base, "checkout", "-q", "-b", "side")
            Files.writeString(base.resolve("b.txt"), "two\n")
            gitOk(base, "add", "-A")
            gitOk(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
            gitOk(base, "checkout", "-q", "main")
            Files.writeString(base.resolve("c.txt"), "three\n")
            gitOk(base, "add", "-A")
            gitOk(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "three")
            val main = gitOk(base, "rev-parse", "refs/heads/main").trim()
            val side = gitOk(base, "rev-parse", "refs/heads/side").trim()

            fun snapshot(directory: Path): List<String> {
                val refs = gitOk(
                    directory,
                    "for-each-ref",
                    "--format=%(refname) %(objectname)"
                )
                val head = Files.readString(directory.resolve(".git/HEAD"))
                val logs = ArrayList<String>()
                val logsDirectory = directory.resolve(".git/logs")
                if (Files.isDirectory(logsDirectory)) {
                    Files.walk(logsDirectory).use { stream ->
                        stream.filter { Files.isRegularFile(it) }
                            .sorted()
                            .forEach { path ->
                                logs.add(
                                    directory.relativize(path).toString() + ":" +
                                        Files.readAllBytes(path).decodeToString()
                                )
                            }
                    }
                }
                return listOf(refs, head) + logs
            }

            data class Scenario(val name: String, val args: List<String>, val input: String?)

            val scenarios = listOf(
                Scenario(
                    "same current branch",
                    listOf("update-ref", "--stdin", "-m", "same"),
                    "update refs/heads/main $main\n"
                ),
                Scenario(
                    "move current branch",
                    listOf("update-ref", "--stdin"),
                    "update refs/heads/main $side $main\n"
                ),
                Scenario(
                    "create and delete",
                    listOf("update-ref", "--stdin"),
                    "create refs/heads/created $main\ndelete refs/heads/side\n"
                ),
                Scenario(
                    "verify missing",
                    listOf("update-ref", "--stdin"),
                    "verify refs/heads/missing\n"
                ),
                Scenario(
                    "verify existing without old",
                    listOf("update-ref", "--stdin"),
                    "verify refs/heads/main\n"
                ),
                Scenario(
                    "atomic rollback",
                    listOf("update-ref", "--stdin"),
                    "update refs/heads/main $side\n" +
                        "update refs/heads/side " + "deadbeef".repeat(5) + "\n"
                ),
                Scenario(
                    "delete current branch",
                    listOf("update-ref", "--stdin", "-m", "drop"),
                    "delete refs/heads/main\n"
                ),
                Scenario(
                    "no deref HEAD",
                    listOf("update-ref", "--stdin"),
                    "option no-deref\nupdate HEAD $side\n"
                ),
                Scenario(
                    "nul separated",
                    listOf("update-ref", "--stdin", "-z"),
                    "create refs/heads/zed\u0000$main\u0000" +
                        "verify refs/heads/missing\u0000\u0000"
                ),
                Scenario(
                    "positional same value",
                    listOf("update-ref", "-m", "possame", "refs/heads/main", main),
                    null
                ),
                Scenario(
                    "-z requires stdin",
                    listOf("update-ref", "-z"),
                    null
                ),
                Scenario(
                    "stdin cannot delete positionally",
                    listOf("update-ref", "--stdin", "-d"),
                    ""
                )
            )

            scenarios.forEachIndexed { index, scenario ->
                val reference = root.resolve("git-$index")
                val repo = root.resolve("kgit-$index")
                copyTree(base, reference)
                copyTree(base, repo)
                val beforeGit = snapshot(reference)
                val beforeKg = snapshot(repo)
                assertEquals(beforeGit, beforeKg, "${scenario.name}: initial snapshots")

                val input = scenario.input?.toByteArray()
                val gitExit = runGit(
                    reference,
                    *scenario.args.toTypedArray(),
                    input = input,
                    environment = env
                ).exitCode
                val kgExit = runKg(
                    repo,
                    *scenario.args.toTypedArray(),
                    stdin = input ?: ByteArray(0),
                    env = env
                ).exitCode
                assertEquals(gitExit, kgExit, "${scenario.name}: exit code")
                assertEquals(
                    snapshot(reference),
                    snapshot(repo),
                    "${scenario.name}: repository state"
                )
                if (scenario.name == "atomic rollback") {
                    assertEquals(beforeGit, snapshot(reference), "${scenario.name}: git rolled back")
                    assertEquals(beforeKg, snapshot(repo), "${scenario.name}: kGit rolled back")
                }
            }
        }
    }

    @Test
    fun addExistingEmptyDirectoryIsASuccessfulNoOp() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.createDirectories(reference.resolve("empty"))
            Files.createDirectories(repo.resolve("empty"))

            val expected = gitRun(reference, "add", "empty")
            val actual = kg(repo, "add", "empty")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals(gitOk(reference, "ls-files"), kg(repo, "ls-files").stdoutText())
        }
    }

    @Test
    fun emptyTreeObjectIsSynthesizedLikeGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("keep.txt"), "keep\n")
            commitAll(repo, "base")
            Files.delete(repo.resolve("keep.txt"))
            gitOk(repo, "rm", "-q", "keep.txt")
            gitOk(repo, "commit", "-q", "-m", "empty tree")

            val objectPath = repo.resolve(".git/objects/4b/825dc642cb6eb9a060e54bf8d69288fbee4904")
            Files.deleteIfExists(objectPath)

            val show = gitRun(repo, "show", "--stat", "HEAD")
            assertEquals(0, show.exitCode, show.stderr)
            val kgShow = kg(repo, "show", "--stat", "HEAD")
            assertEquals(0, kgShow.exitCode, kgShow.stderr)
            assertEquals(show.stdoutText(), kgShow.stdoutText())

            val type = kg(repo, "cat-file", "-t", "4b825dc642cb6eb9a060e54bf8d69288fbee4904")
            assertEquals(0, type.exitCode, type.stderr)
            assertEquals("tree\n", type.stdoutText())
            val pretty = kg(repo, "cat-file", "-p", "4b825dc642cb6eb9a060e54bf8d69288fbee4904")
            assertEquals(0, pretty.exitCode, pretty.stderr)
            assertEquals("", pretty.stdoutText())
        }
    }

    @Test
    fun revListObjectsIncludesAnnotatedTagTargetsInGitOrder() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.writeString(reference.resolve("base.txt"), "base\n")
            commitAll(reference, "base")
            Files.writeString(reference.resolve("second.txt"), "second\n")
            commitAll(reference, "second")
            gitOk(reference, "tag", "-a", "tree-tag", "-m", "tree tag", "HEAD^{tree}")
            copyTree(reference, repo)

            val expected = gitOk(reference, "rev-list", "--objects", "--all")
            val actual = kg(repo, "rev-list", "--objects", "--all")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(expected, actual.stdoutText())
        }
    }

    @Test
    fun detachedHeadWithoutCheckoutReflogPrintsNoBranch() {
        requireGit()
        withTempDir { root ->
            val (reference, repo) = initPair(root)
            Files.writeString(reference.resolve("a.txt"), "a\n")
            commitAll(reference, "base")
            copyTree(reference, repo)
            gitOk(reference, "checkout", "-q", "--detach", "HEAD")
            val kgCheckout = kg(repo, "checkout", "-q", "--detach", "HEAD")
            assertEquals(0, kgCheckout.exitCode, kgCheckout.stderr)
            for (directory in listOf(reference, repo)) {
                Files.writeString(directory.resolve(".git/logs/HEAD"), "")
            }

            assertEquals(gitOk(reference, "branch"), kg(repo, "branch").stdoutText())
            assertTrue(kg(repo, "branch").stdoutText().contains("(no branch)"))
        }
    }
}
