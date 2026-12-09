package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Stage 3B interoperability: kGit's checkout/switch/branch/reset/tag commands
 * must leave a repository that the real Git CLI considers clean and identical.
 */
@MutationTest
class CliStage3BInteropTest {
    private val fixedEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_DATE" to "@1700000000 +0900"
    )

    private fun kg(repo: Path, vararg args: String): CliResult =
        runKg(repo, *args, env = fixedEnv)

    private fun gitRun(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = fixedEnv)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = gitRun(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun kgOk(repo: Path, vararg args: String): CliResult {
        val result = kg(repo, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }

    private fun commitAll(repo: Path, message: String): String {
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }

    private fun initialRepo(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("a.txt"), "a\n")
        Files.writeString(repo.resolve("b.txt"), "b\n")
        commitAll(repo, "initial")
    }

    private fun assertClean(repo: Path) {
        val status = gitOk(repo, "status", "--porcelain")
        assertEquals("", status)
        val kgitStatus = kgOk(repo, "status", "--porcelain").stdoutText()
        assertEquals("", kgitStatus)
    }

    private fun statusMatches(repo: Path) {
        assertEquals(
            gitOk(repo, "status", "--porcelain"),
            kgOk(repo, "status", "--porcelain").stdoutText()
        )
    }

    private fun copyTree(from: Path, to: Path) {
        Files.walk(from).use { stream ->
            stream.forEach { source ->
                val relative = from.relativize(source)
                val target = to.resolve(relative)
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun assumeSymlinksSupported(repo: Path) {
        assumeTrue(
            System.getProperty("os.name").lowercase().let { "mac" in it || "linux" in it },
            "POSIX symlink semantics required"
        )
        val probe = repo.resolve(".kgit-symlink-probe")
        try {
            Files.createSymbolicLink(probe, Path.of("target"))
            assumeTrue(Files.isSymbolicLink(probe), "symbolic links are not supported")
        } catch (_: Exception) {
            assumeTrue(false, "symbolic links are not supported")
        } finally {
            Files.deleteIfExists(probe)
        }
    }

    @Test
    fun checkoutSwitchesTwoBranchesInBothDirectionsAndGitSeesCleanTrees() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            val mainTip = gitOk(repo, "rev-parse", "HEAD").trim()
            gitOk(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("a.txt"), "side\n")
            Files.writeString(repo.resolve("side.txt"), "side\n")
            val sideTip = commitAll(repo, "side")
            gitOk(repo, "checkout", "-q", "main")

            val toSide = kgOk(repo, "checkout", "side")
            assertTrue(toSide.stderr.contains("Switched to branch 'side'"), toSide.stderr)
            assertEquals(sideTip, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals("side\n", Files.readString(repo.resolve("a.txt")))
            assertEquals("side\n", Files.readString(repo.resolve("side.txt")))
            assertEquals("side", gitOk(repo, "branch", "--show-current").trim())
            assertClean(repo)
            assertTrue(gitOk(repo, "reflog", "--format=%gs").contains("checkout: moving from main to side"))

            val toMain = kgOk(repo, "checkout", "main")
            assertTrue(toMain.stderr.contains("Switched to branch 'main'"), toMain.stderr)
            assertEquals(mainTip, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals("a\n", Files.readString(repo.resolve("a.txt")))
            assertFalse(Files.exists(repo.resolve("side.txt")))
            assertEquals("main", gitOk(repo, "branch", "--show-current").trim())
            assertClean(repo)
            assertTrue(gitOk(repo, "reflog", "--format=%gs").contains("checkout: moving from side to main"))

            assertEquals(sideTip, gitOk(repo, "rev-parse", "refs/heads/side").trim())
            assertEquals(mainTip, gitOk(repo, "rev-parse", "refs/heads/main").trim())
        }
    }

    @Test
    fun checkoutCreatesResetsDetachesAndSwitchCreatesBranches() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            val initial = gitOk(repo, "rev-parse", "HEAD").trim()

            val created = kgOk(repo, "checkout", "-b", "feature", "main")
            assertTrue(created.stderr.contains("Switched to a new branch 'feature'"), created.stderr)
            assertEquals("feature", gitOk(repo, "branch", "--show-current").trim())
            assertEquals(initial, gitOk(repo, "rev-parse", "refs/heads/feature").trim())

            Files.writeString(repo.resolve("feature.txt"), "feature\n")
            val featureTip = commitAll(repo, "feature")
            kgOk(repo, "checkout", "main")
            val reset = kgOk(repo, "checkout", "-B", "feature", "main")
            assertTrue(reset.stderr.contains("Switched to and reset branch 'feature'"), reset.stderr)
            assertEquals(initial, gitOk(repo, "rev-parse", "refs/heads/feature").trim())
            assertClean(repo)

            val detached = kgOk(repo, "checkout", "--detach", featureTip)
            assertTrue(detached.stderr.contains("HEAD is now at"), detached.stderr)
            assertEquals(featureTip, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals(1, gitRun(repo, "symbolic-ref", "-q", "HEAD").exitCode)
            assertClean(repo)

            kgOk(repo, "checkout", "main")
            val switched = kgOk(repo, "switch", "-c", "switchy", mainTipOrHead(repo))
            assertTrue(switched.stderr.contains("Switched to a new branch 'switchy'"), switched.stderr)
            assertEquals("switchy", gitOk(repo, "branch", "--show-current").trim())
            assertClean(repo)

            val already = kgOk(repo, "switch", "switchy")
            assertTrue(already.stderr.contains("Already on 'switchy'"), already.stderr)
        }
    }

    private fun mainTipOrHead(repo: Path): String = gitOk(repo, "rev-parse", "HEAD").trim()

    @Test
    fun localModificationsAndUntrackedFilesBlockCheckoutUntilForced() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            gitOk(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("a.txt"), "side\n")
            Files.writeString(repo.resolve("u.txt"), "committed\n")
            val sideTip = commitAll(repo, "side")
            gitOk(repo, "checkout", "-q", "main")

            Files.writeString(repo.resolve("a.txt"), "local\n")
            val refused = kg(repo, "checkout", "side")
            assertEquals(1, refused.exitCode, refused.stderr)
            assertTrue(refused.stderr.contains("local changes"), refused.stderr)
            assertTrue(refused.stderr.contains("a.txt"), refused.stderr)
            assertEquals("main", gitOk(repo, "branch", "--show-current").trim())
            assertEquals("local\n", Files.readString(repo.resolve("a.txt")))

            val forced = kgOk(repo, "checkout", "-f", "side")
            assertTrue(forced.stderr.contains("Switched to branch 'side'"), forced.stderr)
            assertEquals("side\n", Files.readString(repo.resolve("a.txt")))
            assertEquals("committed\n", Files.readString(repo.resolve("u.txt")))
            assertEquals(sideTip, gitOk(repo, "rev-parse", "HEAD").trim())
            assertClean(repo)

            gitOk(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("u.txt"), "untracked\n")
            val untracked = kg(repo, "checkout", "side")
            assertEquals(1, untracked.exitCode, untracked.stderr)
            assertTrue(untracked.stderr.contains("untracked"), untracked.stderr)
            assertTrue(untracked.stderr.contains("u.txt"), untracked.stderr)
            assertEquals("main", gitOk(repo, "branch", "--show-current").trim())
            assertEquals("untracked\n", Files.readString(repo.resolve("u.txt")))

            kgOk(repo, "checkout", "-f", "side")
            assertEquals("committed\n", Files.readString(repo.resolve("u.txt")))
            assertClean(repo)

            gitOk(repo, "rm", "-q", "a.txt")
            val stagedDeletion = kg(repo, "checkout", "main")
            assertEquals(1, stagedDeletion.exitCode, stagedDeletion.stderr)
            assertTrue(stagedDeletion.stderr.contains("local changes"), stagedDeletion.stderr)
            assertEquals("side", gitOk(repo, "branch", "--show-current").trim())
            assertFalse(Files.exists(repo.resolve("a.txt")))
            kgOk(repo, "reset", "--hard")
            assertClean(repo)
        }
    }

    @Test
    fun pathCheckoutRestoresTheIndexAndARevisionWithoutTouchingOtherPaths() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            val initial = gitOk(repo, "rev-parse", "HEAD").trim()

            Files.writeString(repo.resolve("a.txt"), "local\n")
            kgOk(repo, "checkout", "--", "a.txt")
            assertEquals("a\n", Files.readString(repo.resolve("a.txt")))
            assertClean(repo)

            Files.writeString(repo.resolve("a.txt"), "again\n")
            kgOk(repo, "checkout", "HEAD", "--", "a.txt")
            assertEquals("a\n", Files.readString(repo.resolve("a.txt")))
            assertClean(repo)

            val missing = kg(repo, "checkout", "--", "missing.txt")
            assertEquals(1, missing.exitCode)
            assertTrue(missing.stderr.contains("did not match any file(s)"), missing.stderr)

            // Revisions: a path that exists only in the current commit is not
            // in the source tree. Git rejects the pathspec and leaves the
            // committed file in place instead of treating it as a deletion.
            Files.writeString(repo.resolve("keep.txt"), "keep\n")
            commitAll(repo, "add keep")
            val added = gitOk(repo, "rev-parse", "HEAD").trim()
            val absentFromSource = kg(repo, "checkout", initial, "--", "keep.txt")
            assertEquals(1, absentFromSource.exitCode, absentFromSource.stderr)
            assertTrue(
                absentFromSource.stderr.contains("did not match any file(s)"),
                absentFromSource.stderr
            )
            assertEquals("keep\n", Files.readString(repo.resolve("keep.txt")))
            assertEquals(
                0,
                gitRun(repo, "ls-files", "--error-unmatch", "keep.txt").exitCode
            )
            assertEquals(added, gitOk(repo, "rev-parse", "HEAD").trim())
            assertNotEquals(added, initial)
        }
    }

    @Test
    fun branchCreateListDeleteAndVerboseOutputMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            val initial = gitOk(repo, "rev-parse", "HEAD").trim()
            Files.writeString(repo.resolve("a.txt"), "second\n")
            commitAll(repo, "second")

            kgOk(repo, "branch", "alpha")
            assertEquals(
                gitOk(repo, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "refs/heads/alpha").trim()
            )
            assertEquals(gitOk(repo, "branch"), kgOk(repo, "branch").stdoutText())
            assertEquals(gitOk(repo, "branch", "-v"), kgOk(repo, "branch", "-v").stdoutText())
            assertEquals(
                gitOk(repo, "branch", "--list", "a*"),
                kgOk(repo, "branch", "--list", "a*").stdoutText()
            )

            gitOk(repo, "update-ref", "refs/remotes/origin/main", "HEAD")
            assertEquals(
                gitOk(repo, "branch", "-a"),
                kgOk(repo, "branch", "-a").stdoutText()
            )

            val deleted = kgOk(repo, "branch", "-d", "alpha")
            assertTrue(deleted.stdoutText().startsWith("Deleted branch alpha (was "), deleted.stdoutText())
            assertEquals(gitOk(repo, "branch"), kgOk(repo, "branch").stdoutText())
            assertEquals(1, gitRun(repo, "rev-parse", "--verify", "-q", "refs/heads/alpha").exitCode)

            gitOk(repo, "checkout", "-q", "-b", "unmerged", "HEAD~1")
            Files.writeString(repo.resolve("unmerged.txt"), "x\n")
            commitAll(repo, "unmerged")
            gitOk(repo, "checkout", "-q", "main")
            val refused = kg(repo, "branch", "-d", "unmerged")
            assertEquals(1, refused.exitCode, refused.stderr)
            assertTrue(refused.stderr.contains("not fully merged"), refused.stderr)
            assertEquals(0, gitRun(repo, "rev-parse", "--verify", "-q", "refs/heads/unmerged").exitCode)
            kgOk(repo, "branch", "-D", "unmerged")
            assertEquals(1, gitRun(repo, "rev-parse", "--verify", "-q", "refs/heads/unmerged").exitCode)

            val current = kg(repo, "branch", "-d", "main")
            assertEquals(1, current.exitCode, current.stderr)
            assertTrue(current.stderr.contains("used by worktree"), current.stderr)
        }
    }

    @Test
    fun resetSoftMixedAndHardMatchGitStatusAndReflog() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            val first = gitOk(repo, "rev-parse", "HEAD").trim()
            Files.writeString(repo.resolve("a.txt"), "second\n")
            val second = commitAll(repo, "second")

            val soft = kgOk(repo, "reset", "--soft", "HEAD~1")
            assertTrue(soft.stdoutText().isEmpty(), soft.stdoutText())
            assertEquals(first, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals(second, gitOk(repo, "rev-parse", "refs/heads/main@{1}").trim())
            statusMatches(repo)
            assertTrue(gitOk(repo, "diff", "--cached", "--name-only").contains("a.txt"))
            assertTrue(gitOk(repo, "reflog", "-1", "--format=%gs").contains("reset: moving to HEAD~1"))

            kgOk(repo, "reset", "--hard", second)
            assertClean(repo)

            Files.writeString(repo.resolve("a.txt"), "staged\n")
            kgOk(repo, "add", "a.txt")
            Files.writeString(repo.resolve("b.txt"), "worktree\n")
            val mixed = kgOk(repo, "reset", "--mixed", "HEAD")
            assertTrue(mixed.stdoutText().contains("Unstaged changes after reset:"), mixed.stdoutText())
            assertEquals(0, gitRun(repo, "diff", "--cached", "--quiet").exitCode)
            assertEquals(
                " M a.txt\n M b.txt\n",
                gitOk(repo, "status", "--porcelain")
            )
            statusMatches(repo)
            assertTrue(gitOk(repo, "reflog", "-1", "--format=%gs").contains("reset: moving to HEAD"))

            // reset to HEAD unstages without touching the worktree
            kgOk(repo, "reset")
            assertEquals(0, gitRun(repo, "diff", "--cached", "--quiet").exitCode)
            statusMatches(repo)

            Files.writeString(repo.resolve("a.txt"), "modified\n")
            Files.delete(repo.resolve("b.txt"))
            Files.writeString(repo.resolve("untracked.txt"), "keep\n")
            val hard = kgOk(repo, "reset", "--hard", "HEAD")
            assertTrue(hard.stdoutText().contains("HEAD is now at"), hard.stdoutText())
            assertEquals("second\n", Files.readString(repo.resolve("a.txt")))
            assertEquals("b\n", Files.readString(repo.resolve("b.txt")))
            assertEquals("keep\n", Files.readString(repo.resolve("untracked.txt")))
            assertTrue(gitOk(repo, "status", "--porcelain").contains("?? untracked.txt"))

            val hardOld = kgOk(repo, "reset", "--hard", first)
            assertTrue(hardOld.stdoutText().contains("HEAD is now at"), hardOld.stdoutText())
            assertEquals(first, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals("a\n", Files.readString(repo.resolve("a.txt")))
            assertFalse(Files.exists(repo.resolve("c.txt")))
            statusMatches(repo)

            kgOk(repo, "reset", "--hard", second)
            kgOk(repo, "checkout", "--detach", second)
            kgOk(repo, "reset", "--hard", first)
            assertEquals(first, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals(second, gitOk(repo, "rev-parse", "refs/heads/main").trim())
            Files.deleteIfExists(repo.resolve("untracked.txt"))
            assertClean(repo)
        }
    }

    @Test
    fun checkoutAfterMixedResetTreatsZeroStatIndexEntriesAsClean() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            gitOk(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("a.txt"), "side\n")
            commitAll(repo, "side")
            gitOk(repo, "checkout", "-q", "main")

            // The target file is unchanged in the worktree, but reset --mixed
            // leaves zero stat data in the index. Checkout must hash content and
            // not treat the clean file as a local modification.
            kgOk(repo, "reset", "--mixed", "HEAD")
            assertClean(repo)
            val switched = kgOk(repo, "checkout", "side")
            assertTrue(switched.stderr.contains("Switched to branch 'side'"), switched.stderr)
            assertEquals("side\n", Files.readString(repo.resolve("a.txt")))
            assertClean(repo)
        }
    }

    @Test
    fun annotatedAndLightweightTagsMatchGitObjectIdsListsAndFsck() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initialRepo(repo)
            val first = gitOk(repo, "rev-parse", "HEAD").trim()
            Files.writeString(repo.resolve("a.txt"), "second\n")
            val second = commitAll(repo, "second")

            val reference = root.resolve("reference")
            copyTree(repo, reference)

            Files.writeString(repo.resolve("msg.txt"), "file message\n\n")
            Files.writeString(reference.resolve("msg.txt"), "file message\n\n")

            kgOk(repo, "tag", "light", first)
            gitOk(reference, "tag", "light", first)
            kgOk(repo, "tag", "-a", "ann", "-m", "message", second)
            gitOk(reference, "tag", "-a", "ann", "-m", "message", second)
            kgOk(repo, "tag", "-a", "filetag", "-F", "msg.txt", second)
            gitOk(reference, "tag", "-a", "filetag", "-F", "msg.txt", second)
            kgOk(repo, "tag", "-a", "multi", "-m", "one", "-m", "two", second)
            gitOk(reference, "tag", "-a", "multi", "-m", "one", "-m", "two", second)

            for (name in listOf("light", "ann", "filetag", "multi")) {
                assertEquals(
                    gitOk(reference, "rev-parse", name).trim(),
                    gitOk(repo, "rev-parse", name).trim(),
                    "tag $name object id"
                )
            }
            assertEquals(gitOk(reference, "tag"), kgOk(repo, "tag").stdoutText())
            assertEquals(
                gitOk(reference, "show-ref", "--tags"),
                kgOk(repo, "show-ref", "--tags").stdoutText()
            )
            assertEquals(0, gitRun(repo, "fsck", "--strict", "--no-dangling").exitCode)
            assertEquals(gitOk(repo, "cat-file", "-p", "ann"), gitOk(reference, "cat-file", "-p", "ann"))

            kgOk(repo, "tag", "-f", "ann", first)
            gitOk(reference, "tag", "-f", "ann", first)
            assertEquals(
                gitOk(reference, "rev-parse", "ann").trim(),
                gitOk(repo, "rev-parse", "ann").trim()
            )

            val duplicate = kg(repo, "tag", "ann", "HEAD")
            assertEquals(128, duplicate.exitCode, duplicate.stderr)
            assertTrue(duplicate.stderr.contains("already exists"), duplicate.stderr)

            val deleted = kgOk(repo, "tag", "-d", "light", "filetag")
            assertTrue(deleted.stdoutText().contains("Deleted tag 'light'"), deleted.stdoutText())
            val gitDeleted = gitOk(reference, "tag", "-d", "light", "filetag")
            assertTrue(gitDeleted.contains("Deleted tag 'light'"), gitDeleted)
            assertEquals(gitOk(reference, "tag"), kgOk(repo, "tag").stdoutText())
            assertEquals(1, kg(repo, "tag", "-d", "missing").exitCode)
            assertEquals(0, gitRun(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun checkoutPreservesExecutableBitsAndSymlinks() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            assumeSymlinksSupported(repo)
            Files.writeString(repo.resolve("script.sh"), "#!/bin/sh\necho main\n")
            assertTrue(repo.resolve("script.sh").toFile().setExecutable(true))
            Files.createSymbolicLink(repo.resolve("link"), Path.of("script.sh"))
            commitAll(repo, "main mode")

            gitOk(repo, "checkout", "-q", "-b", "plain")
            repo.resolve("script.sh").toFile().setExecutable(false)
            Files.delete(repo.resolve("link"))
            Files.writeString(repo.resolve("link"), "regular file\n")
            commitAll(repo, "plain mode")
            gitOk(repo, "checkout", "-q", "main")

            kgOk(repo, "checkout", "plain")
            assertFalse(Files.isExecutable(repo.resolve("script.sh")))
            assertFalse(Files.isSymbolicLink(repo.resolve("link")))
            assertEquals("regular file\n", Files.readString(repo.resolve("link")))
            assertClean(repo)

            kgOk(repo, "checkout", "main")
            assertTrue(Files.isExecutable(repo.resolve("script.sh")))
            assertTrue(Files.isSymbolicLink(repo.resolve("link")))
            assertEquals("script.sh", Files.readSymbolicLink(repo.resolve("link")).toString())
            assertClean(repo)
        }
    }

    @Test
    fun subdirectoryPathspecRestoresOnlyTheSelectedSubtree() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("sub"))
            Files.writeString(repo.resolve("sub/f.txt"), "sub\n")
            Files.writeString(repo.resolve("top.txt"), "top\n")
            commitAll(repo, "initial")

            Files.writeString(repo.resolve("sub/f.txt"), "changed sub\n")
            Files.writeString(repo.resolve("top.txt"), "changed top\n")

            val restored = kgOk(repo.resolve("sub"), "checkout", "--", "f.txt")
            assertEquals(0, restored.exitCode)
            assertEquals("sub\n", Files.readString(repo.resolve("sub/f.txt")))
            assertEquals("changed top\n", Files.readString(repo.resolve("top.txt")))

            Files.writeString(repo.resolve("sub/f.txt"), "again\n")
            kgOk(repo.resolve("sub"), "checkout", "HEAD", "--", "..")
            assertEquals("sub\n", Files.readString(repo.resolve("sub/f.txt")))
            assertEquals("top\n", Files.readString(repo.resolve("top.txt")))
            assertClean(repo)
        }
    }

    @Test
    fun mixedResetReportsTypeChangesAsTLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("f"), "base\n")
            Files.writeString(repo.resolve("g"), "base\n")
            commitAll(repo, "base")

            gitOk(repo, "checkout", "-q", "-b", "side")
            Files.delete(repo.resolve("f"))
            Files.createSymbolicLink(repo.resolve("f"), Path.of("target"))
            Files.delete(repo.resolve("g"))
            Files.createDirectories(repo.resolve("g"))
            Files.writeString(repo.resolve("g/h"), "inside\n")
            commitAll(repo, "side")

            gitOk(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("f"), "new\n")
            Files.writeString(repo.resolve("g"), "newg\n")
            commitAll(repo, "main")

            val reference = root.resolve("reference")
            gitOk(root, "clone", "-q", repo.toString(), reference.toString())
            gitOk(reference, "checkout", "-q", "-b", "side", "origin/side")
            gitOk(repo, "checkout", "-q", "side")

            val expected = gitRun(reference, "reset", "--mixed", "main")
            val actual = kgOk(repo, "reset", "--mixed", "main")

            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertTrue(actual.stdoutText().contains("T\tf"), actual.stdoutText())
            assertTrue(actual.stdoutText().contains("T\tg"), actual.stdoutText())
            assertFalse(actual.stdoutText().contains("D\tg"), actual.stdoutText())
        }
    }
    @Test
    fun detachedHeadAppearsInBranchListingLikeGit() {
        requireGit()
        withTempDir { root ->
            val reference = root.resolve("reference")
            val repo = root.resolve("repo")
            initGitRepository(reference)
            Files.writeString(reference.resolve("a.txt"), "one\n")
            commitAll(reference, "first")
            Files.writeString(reference.resolve("a.txt"), "two\n")
            commitAll(reference, "second")
            gitOk(reference, "tag", "-a", "v1", "-m", "v1", "HEAD~1")
            copyTree(reference, repo)

            for (target in listOf("HEAD~1", "v1")) {
                gitOk(reference, "checkout", "-q", target)
                kgOk(repo, "checkout", "-q", target)
                assertEquals(
                    gitOk(reference, "branch"),
                    kgOk(repo, "branch").stdoutText(),
                    "branch listing at $target"
                )
                assertEquals(
                    gitOk(reference, "branch", "-v"),
                    kgOk(repo, "branch", "-v").stdoutText(),
                    "verbose branch listing at $target"
                )
            }

            // Moving HEAD after detaching changes "at" to "from".
            gitOk(reference, "reset", "-q", "--hard", "main")
            kgOk(repo, "reset", "-q", "--hard", "main")
            assertEquals(
                gitOk(reference, "branch"),
                kgOk(repo, "branch").stdoutText(),
                "branch listing after reset"
            )
        }
    }

}
