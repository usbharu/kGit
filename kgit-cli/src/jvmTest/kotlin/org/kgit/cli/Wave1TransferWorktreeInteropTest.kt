package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Git interoperability checks for branch, worktree, fetch and push ownership
 * rules across linked worktrees.
 */
@MutationTest
class Wave1TransferWorktreeInteropTest {
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "Wave User",
        "GIT_AUTHOR_EMAIL" to "wave@example.com",
        "GIT_COMMITTER_NAME" to "Wave User",
        "GIT_COMMITTER_EMAIL" to "wave@example.com",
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

    private fun worktreePath(repo: Path, name: String): Path =
        repo.resolveSibling("${repo.fileName}-wt-$name")

    /** Creates identical git-backed repositories with branches topic/spare and a linked topic worktree. */
    private fun createLinkedPair(root: Path, name: String): Pair<Path, Path> {
        fun setup(repo: Path) {
            initGitRepository(repo)
            Files.writeString(repo.resolve("base.txt"), "base\n")
            gitOk(repo, "add", "base.txt")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            gitOk(repo, "branch", "topic")
            gitOk(repo, "branch", "spare")
            val wt = worktreePath(repo, "topic")
            gitOk(repo, "worktree", "add", "-q", wt.toString(), "topic")
        }
        val gitRepo = root.resolve("$name-git")
        val kgitRepo = root.resolve("$name-kgit")
        setup(gitRepo)
        setup(kgitRepo)
        return gitRepo to kgitRepo
    }

    private fun normalize(text: String, repo: Path, worktree: Path): String =
        text.replace(repo.toString(), "<repo>").replace(worktree.toString(), "<wt>")

    @Test
    fun linkedWorktreeBranchDeleteAndForceUpdateMatchGit() {
        requireGit()
        withTempDir { root ->
            val (gitRepo, kgitRepo) = createLinkedPair(root, "branch-ownership")
            val gitWt = worktreePath(gitRepo, "topic")
            val kgitWt = worktreePath(kgitRepo, "topic")
            val kgitTopicTip = gitOk(kgitRepo, "rev-parse", "refs/heads/topic").trim()

            for (flag in listOf("-d", "-D")) {
                val expected = gitRun(gitRepo, "branch", flag, "topic")
                val actual = kg(kgitRepo, "branch", flag, "topic")
                assertEquals(1, expected.exitCode)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(actual.stderr.contains("cannot delete branch 'topic' used by worktree"))
                assertEquals(kgitTopicTip, gitOk(kgitRepo, "rev-parse", "refs/heads/topic").trim())
                assertEquals(
                    "ref: refs/heads/topic\n",
                    Files.readString(kgitRepo.resolve(".git/worktrees/${kgitWt.fileName}/HEAD"))
                )
            }

            val gitForce = gitRun(gitRepo, "branch", "-f", "topic", "HEAD")
            val kgitForce = kg(kgitRepo, "branch", "-f", "topic", "HEAD")
            assertEquals(128, gitForce.exitCode)
            assertEquals(gitForce.exitCode, kgitForce.exitCode, kgitForce.stderr)
            assertEquals(
                normalize(gitForce.stderr, gitRepo, gitWt),
                normalize(kgitForce.stderr, kgitRepo, kgitWt)
            )
            assertEquals(kgitTopicTip, gitOk(kgitRepo, "rev-parse", "refs/heads/topic").trim())

            val allowed = kg(kgitRepo, "branch", "-f", "spare", "HEAD")
            assertEquals(0, allowed.exitCode, allowed.stderr)

            val gitCheckout = gitRun(gitRepo, "checkout", "topic")
            val kgitCheckout = kg(kgitRepo, "checkout", "topic")
            assertEquals(128, gitCheckout.exitCode)
            assertEquals(gitCheckout.exitCode, kgitCheckout.exitCode, kgitCheckout.stderr)
            assertEquals(
                normalize(gitCheckout.stderr, gitRepo, gitWt),
                normalize(kgitCheckout.stderr, kgitRepo, kgitWt)
            )
            assertEquals("main\n", gitOk(kgitRepo, "branch", "--show-current"))

            val gitReset = gitRun(gitRepo, "checkout", "-B", "topic")
            val kgitReset = kg(kgitRepo, "checkout", "-B", "topic")
            assertEquals(128, gitReset.exitCode)
            assertEquals(gitReset.exitCode, kgitReset.exitCode, kgitReset.stderr)
            assertEquals(
                normalize(gitReset.stderr, gitRepo, gitWt),
                normalize(kgitReset.stderr, kgitRepo, kgitWt)
            )
            assertEquals("main\n", gitOk(kgitRepo, "branch", "--show-current"))

            // A worktree still owns its own checked-out branch.
            val selfDelete = kg(kgitWt, "branch", "-D", "topic")
            assertEquals(1, selfDelete.exitCode, selfDelete.stderr)
            assertTrue(selfDelete.stderr.contains("cannot delete branch 'topic' used by worktree"))

            val gitSwitch = gitRun(gitWt, "switch", "main")
            val kgitSwitch = kg(kgitWt, "switch", "main")
            assertEquals(128, gitSwitch.exitCode)
            assertEquals(gitSwitch.exitCode, kgitSwitch.exitCode, kgitSwitch.stderr)
            assertEquals(
                normalize(gitSwitch.stderr, gitRepo, gitWt),
                normalize(kgitSwitch.stderr, kgitRepo, kgitWt)
            )
            assertEquals("topic\n", gitOk(kgitWt, "branch", "--show-current"))
        }
    }

    @Test
    fun linkedWorktreeBranchRenameRetargetsOtherHeadsLikeGit() {
        requireGit()
        withTempDir { root ->
            val (gitRepo, kgitRepo) = createLinkedPair(root, "branch-rename")
            val gitWt = worktreePath(gitRepo, "topic")
            val kgitWt = worktreePath(kgitRepo, "topic")
            val tip = gitOk(kgitRepo, "rev-parse", "refs/heads/topic").trim()

            for ((repo, wt) in listOf(gitRepo to gitWt, kgitRepo to kgitWt)) {
                if (repo == gitRepo) {
                    val result = gitRun(repo, "branch", "-m", "topic", "renamed")
                    assertEquals(0, result.exitCode, result.stderr)
                } else {
                    val result = kg(repo, "branch", "-m", "topic", "renamed")
                    assertEquals(0, result.exitCode, result.stderr)
                }
                assertEquals("ref: refs/heads/renamed\n", Files.readString(
                    repo.resolve(".git/worktrees/${wt.fileName}/HEAD")
                ))
                assertEquals("renamed\n", gitOk(wt, "branch", "--show-current"))
                assertEquals(tip, gitOk(repo, "rev-parse", "refs/heads/renamed").trim())
                assertEquals(
                    1,
                    gitRun(repo, "rev-parse", "--verify", "-q", "refs/heads/topic").exitCode
                )
            }

            // Renaming the main branch from a linked worktree updates the main HEAD.
            for ((repo, wt) in listOf(gitRepo to gitWt, kgitRepo to kgitWt)) {
                if (repo == gitRepo) {
                    val result = gitRun(wt, "branch", "-m", "main", "trunk")
                    assertEquals(0, result.exitCode, result.stderr)
                } else {
                    val result = kg(wt, "branch", "-m", "main", "trunk")
                    assertEquals(0, result.exitCode, result.stderr)
                }
                assertEquals("ref: refs/heads/trunk\n", Files.readString(repo.resolve(".git/HEAD")))
                assertEquals("trunk\n", gitOk(repo, "branch", "--show-current"))
            }

            // Force-renaming onto a branch checked out in another worktree is refused.
            val gitReject = gitRun(gitRepo, "branch", "-M", "spare", "renamed")
            val kgitReject = kg(kgitRepo, "branch", "-M", "spare", "renamed")
            assertEquals(128, gitReject.exitCode)
            assertEquals(gitReject.exitCode, kgitReject.exitCode, kgitReject.stderr)
            assertEquals(
                normalize(gitReject.stderr, gitRepo, gitWt),
                normalize(kgitReject.stderr, kgitRepo, kgitWt)
            )
            assertEquals("ref: refs/heads/renamed\n", Files.readString(
                kgitRepo.resolve(".git/worktrees/${kgitWt.fileName}/HEAD")
            ))
            assertTrue(gitOk(kgitRepo, "rev-parse", "--verify", "refs/heads/spare").isNotBlank())

            // Without force an existing destination is reported as already existing.
            val gitExists = gitRun(gitRepo, "branch", "-m", "spare", "renamed")
            val kgitExists = kg(kgitRepo, "branch", "-m", "spare", "renamed")
            assertEquals(128, gitExists.exitCode)
            assertEquals(gitExists.exitCode, kgitExists.exitCode, kgitExists.stderr)
            assertEquals(
                normalize(gitExists.stderr, gitRepo, gitWt),
                normalize(kgitExists.stderr, kgitRepo, kgitWt)
            )
            assertTrue(
                gitOk(kgitRepo, "rev-parse", "--verify", "refs/heads/spare").isNotBlank()
            )
            assertTrue(
                gitOk(kgitRepo, "rev-parse", "--verify", "refs/heads/renamed").isNotBlank()
            )
            assertFalse(
                Files.readString(kgitRepo.resolve(".git/worktrees/${kgitWt.fileName}/HEAD"))
                    .contains("spare")
            )
        }
    }
}
