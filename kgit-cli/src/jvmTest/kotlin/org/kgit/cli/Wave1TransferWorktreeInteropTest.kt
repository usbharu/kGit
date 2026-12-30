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

    private fun normalize(text: String, repo: Path, worktree: Path): String {
        val worktreePaths = setOf(worktree.toString(), worktree.toRealPath().toString())
        val repoPaths = (setOf(repo.toString(), repo.toRealPath().toString()) - worktreePaths)
        val replacements = worktreePaths.map { it to "<wt>" } + repoPaths.map { it to "<repo>" }
        var result = text
        for ((path, token) in replacements.sortedByDescending { it.first.length }) {
            result = result.replace(path, token)
        }
        return result
    }

    private fun addCommit(directory: Path, file: String, contents: String, message: String) {
        Files.writeString(directory.resolve(file), contents)
        gitOk(directory, "add", "-A")
        gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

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

    @Test
    fun fetchRefusesUpdatesToCheckedOutBranchesLikeGit() {
        requireGit()
        withTempDir { root ->
            val remote = root.resolve("remote.git")
            gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
            val seed = root.resolve("seed")
            gitOk(root, "clone", "-q", remote.toString(), seed.toString())
            gitOk(seed, "config", "user.name", "Wave User")
            gitOk(seed, "config", "user.email", "wave@example.com")
            addCommit(seed, "a.txt", "one\n", "one")
            gitOk(seed, "push", "-q", "origin", "main")
            gitOk(seed, "checkout", "-q", "-b", "topic")
            addCommit(seed, "t.txt", "topic\n", "topic")
            gitOk(seed, "push", "-q", "origin", "topic")
            gitOk(seed, "checkout", "-q", "main")

            val gitLocal = root.resolve("local-git")
            val kgitLocal = root.resolve("local-kgit")
            for (local in listOf(gitLocal, kgitLocal)) {
                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Wave User")
                gitOk(local, "config", "user.email", "wave@example.com")
                gitOk(local, "branch", "topic", "origin/topic")
                gitOk(
                    local,
                    "worktree",
                    "add",
                    "-q",
                    worktreePath(local, "topic").toString(),
                    "topic"
                )
            }
            val gitWt = worktreePath(gitLocal, "topic")
            val kgitWt = worktreePath(kgitLocal, "topic")

            val upstream = root.resolve("upstream")
            gitOk(root, "clone", "-q", remote.toString(), upstream.toString())
            gitOk(upstream, "config", "user.name", "Wave User")
            gitOk(upstream, "config", "user.email", "wave@example.com")
            addCommit(upstream, "a.txt", "two\n", "two")
            gitOk(upstream, "push", "-q", "origin", "main")
            gitOk(upstream, "checkout", "-q", "-b", "topic", "origin/topic")
            addCommit(upstream, "t.txt", "topic2\n", "topic2")
            gitOk(upstream, "push", "-q", "origin", "topic")
            gitOk(upstream, "checkout", "-q", "main")
            gitOk(upstream, "branch", "newbranch")
            gitOk(upstream, "push", "-q", "origin", "newbranch")

            val mainBefore = gitOk(kgitLocal, "rev-parse", "refs/heads/main").trim()
            val topicBefore = gitOk(kgitLocal, "rev-parse", "refs/heads/topic").trim()
            val indexBefore = Files.readAllBytes(kgitLocal.resolve(".git/index"))
            val worktreeFileBefore = Files.readString(kgitLocal.resolve("a.txt"))
            val wtHeadPath = kgitLocal.resolve(".git/worktrees/${kgitWt.fileName}/HEAD")
            val wtHeadBefore = Files.readString(wtHeadPath)
            val wtIndexBefore = Files.readAllBytes(
                kgitLocal.resolve(".git/worktrees/${kgitWt.fileName}/index")
            )
            val wtFileBefore = Files.readString(kgitWt.resolve("t.txt"))

            fun assertUnchanged() {
                assertEquals(mainBefore, gitOk(kgitLocal, "rev-parse", "refs/heads/main").trim())
                assertEquals(topicBefore, gitOk(kgitLocal, "rev-parse", "refs/heads/topic").trim())
                assertContentEquals(
                    indexBefore,
                    Files.readAllBytes(kgitLocal.resolve(".git/index"))
                )
                assertEquals(worktreeFileBefore, Files.readString(kgitLocal.resolve("a.txt")))
                assertEquals(wtHeadBefore, Files.readString(wtHeadPath))
                assertContentEquals(
                    wtIndexBefore,
                    Files.readAllBytes(
                        kgitLocal.resolve(".git/worktrees/${kgitWt.fileName}/index")
                    )
                )
                assertEquals(wtFileBefore, Files.readString(kgitWt.resolve("t.txt")))
            }

            for (args in listOf(
                arrayOf("origin", "main:main"),
                arrayOf("origin", "topic:topic"),
                arrayOf("origin", "+topic:topic")
            )) {
                val expected = gitRun(gitLocal, "fetch", *args)
                val actual = kg(kgitLocal, "fetch", *args)
                val targetWt = if (args[1].contains("main")) gitLocal else gitWt
                val kgitTargetWt = if (args[1].contains("main")) kgitLocal else kgitWt
                assertEquals(128, expected.exitCode, args.joinToString(" "))
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertEquals(
                    normalize(expected.stderr, gitLocal, targetWt),
                    normalize(actual.stderr, kgitLocal, kgitTargetWt),
                    args.joinToString(" ")
                )
                assertUnchanged()
            }

            val expectedWildcard = gitRun(
                gitLocal,
                "fetch",
                "origin",
                "+refs/heads/*:refs/heads/*"
            )
            val actualWildcard = kg(
                kgitLocal,
                "fetch",
                "origin",
                "+refs/heads/*:refs/heads/*"
            )
            assertEquals(128, expectedWildcard.exitCode)
            assertEquals(expectedWildcard.exitCode, actualWildcard.exitCode, actualWildcard.stderr)
            assertTrue(actualWildcard.stderr.contains("refusing to fetch into branch"))
            assertEquals(
                normalize(expectedWildcard.stderr, gitLocal, gitLocal),
                normalize(actualWildcard.stderr, kgitLocal, kgitLocal)
            )
            assertEquals(
                1,
                gitRun(kgitLocal, "rev-parse", "--verify", "-q", "refs/heads/newbranch").exitCode
            )
            assertEquals(
                1,
                gitRun(gitLocal, "rev-parse", "--verify", "-q", "refs/heads/newbranch").exitCode
            )
            assertUnchanged()
        }
    }

    @Test
    fun fetchPruneRefusesToDeleteCheckedOutBranchAndKeepsRefs() {
        requireGit()
        withTempDir { root ->
            val remote = root.resolve("remote.git")
            gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
            val seed = root.resolve("seed")
            gitOk(root, "clone", "-q", remote.toString(), seed.toString())
            gitOk(seed, "config", "user.name", "Wave User")
            gitOk(seed, "config", "user.email", "wave@example.com")
            addCommit(seed, "a.txt", "one\n", "one")
            gitOk(seed, "push", "-q", "origin", "main")

            val local = root.resolve("local")
            gitOk(root, "clone", "-q", remote.toString(), local.toString())
            gitOk(local, "config", "user.name", "Wave User")
            gitOk(local, "config", "user.email", "wave@example.com")
            gitOk(local, "checkout", "-q", "--detach")
            gitOk(local, "branch", "stale", "HEAD")
            gitOk(local, "branch", "orphanChecked", "HEAD")
            val wt = worktreePath(local, "orphanChecked")
            gitOk(local, "worktree", "add", "-q", wt.toString(), "orphanChecked")
            val staleBefore = gitOk(local, "rev-parse", "refs/heads/stale").trim()
            val orphanBefore = gitOk(local, "rev-parse", "refs/heads/orphanChecked").trim()
            val wtHeadBefore = Files.readString(
                local.resolve(".git/worktrees/${wt.fileName}/HEAD")
            )
            val wtIndexBefore = Files.readAllBytes(
                local.resolve(".git/worktrees/${wt.fileName}/index")
            )

            val refused = kg(
                local,
                "fetch",
                "--prune",
                "origin",
                "refs/heads/*:refs/heads/*"
            )
            assertEquals(128, refused.exitCode, refused.stderr)
            assertTrue(
                refused.stderr.contains(
                    "fatal: refusing to fetch into branch 'refs/heads/orphanChecked' " +
                        "checked out at"
                ),
                refused.stderr
            )
            assertEquals(staleBefore, gitOk(local, "rev-parse", "refs/heads/stale").trim())
            assertEquals(
                orphanBefore,
                gitOk(local, "rev-parse", "refs/heads/orphanChecked").trim()
            )
            assertEquals(
                wtHeadBefore,
                Files.readString(local.resolve(".git/worktrees/${wt.fileName}/HEAD"))
            )
            assertContentEquals(
                wtIndexBefore,
                Files.readAllBytes(local.resolve(".git/worktrees/${wt.fileName}/index"))
            )

            // Once the branch is no longer checked out, prune still removes stale local heads.
            gitOk(local, "worktree", "remove", wt.toString())
            gitOk(local, "branch", "-D", "orphanChecked")
            val pruned = kg(
                local,
                "fetch",
                "--prune",
                "origin",
                "refs/heads/*:refs/heads/*"
            )
            assertEquals(0, pruned.exitCode, pruned.stderr)
            assertEquals(
                1,
                gitRun(local, "rev-parse", "--verify", "-q", "refs/heads/stale").exitCode
            )
            assertTrue(gitOk(local, "rev-parse", "--verify", "refs/heads/main").isNotBlank())
        }
    }

    private data class PushWorld(
        val remote: Path,
        val local: Path,
        val remoteWt: Path
    )

    @Test
    fun pushRejectsCheckedOutBranchDeleteAndUpdateInNonBareRemote() {
        requireGit()
        withTempDir { root ->
            fun setupWorld(name: String): PushWorld {
                val base = root.resolve(name)
                val remote = base.resolve("remote")
                initGitRepository(remote)
                addCommit(remote, "r.txt", "remote\n", "remote")
                gitOk(remote, "branch", "linked")
                gitOk(remote, "branch", "free")
                val remoteWt = worktreePath(remote, "linked")
                gitOk(remote, "worktree", "add", "-q", remoteWt.toString(), "linked")

                val local = base.resolve("local")
                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Wave User")
                gitOk(local, "config", "user.email", "wave@example.com")
                gitOk(local, "checkout", "-q", "-b", "other")
                addCommit(local, "l.txt", "local\n", "local")
                return PushWorld(remote, local, remoteWt)
            }

            val gitWorld = setupWorld("git")
            val kgitWorld = setupWorld("kgit")

            fun snapshot(world: PushWorld): List<Any> = listOf(
                gitOk(world.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                Files.readAllBytes(world.remote.resolve(".git/index")).toList(),
                Files.readAllBytes(
                    world.remote.resolve(".git/worktrees/${world.remoteWt.fileName}/index")
                ).toList(),
                Files.readString(
                    world.remote.resolve(".git/worktrees/${world.remoteWt.fileName}/HEAD")
                ),
                Files.readString(world.remote.resolve("r.txt")),
                Files.readString(world.remoteWt.resolve("r.txt"))
            )

            val gitBefore = snapshot(gitWorld)
            val kgitBefore = snapshot(kgitWorld)

            data class Rejected(val args: List<String>, val summary: String)
            val rejectedOps = listOf(
                Rejected(
                    listOf("origin", "other:main"),
                    " ! [remote rejected] other -> main (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", "other:linked"),
                    " ! [remote rejected] other -> linked (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", "+other:linked"),
                    " ! [remote rejected] other -> linked (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", ":main"),
                    " ! [remote rejected] main (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", "--delete", "main"),
                    " ! [remote rejected] main (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", "--delete", "--force", "main"),
                    " ! [remote rejected] main (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", ":linked"),
                    " ! [remote rejected] linked (branch is currently checked out)"
                ),
                Rejected(
                    listOf("origin", "--delete", "--force", "linked"),
                    " ! [remote rejected] linked (branch is currently checked out)"
                )
            )
            for (op in rejectedOps) {
                val expected = gitRun(gitWorld.local, "push", *op.args.toTypedArray())
                val actual = kg(kgitWorld.local, "push", *op.args.toTypedArray())
                val label = op.args.joinToString(" ")
                assertEquals(1, expected.exitCode, label)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(expected.stderr.contains(op.summary), expected.stderr)
                assertTrue(actual.stderr.contains(op.summary), actual.stderr)
                val errorLine = "error: failed to push some refs to '${kgitWorld.remote}'"
                assertEquals(1, actual.stderr.lines().count { it == errorLine }, actual.stderr)
            }
            assertEquals(gitBefore, snapshot(gitWorld))
            assertEquals(kgitBefore, snapshot(kgitWorld))

            // Branches that are not checked out can still be updated and deleted.
            val allowed = listOf(
                listOf("origin", "other:free"),
                listOf("origin", ":free")
            )
            for (args in allowed) {
                val expected = gitRun(gitWorld.local, "push", *args.toTypedArray())
                val actual = kg(kgitWorld.local, "push", *args.toTypedArray())
                assertEquals(0, expected.exitCode, args.joinToString(" "))
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            }
            assertEquals(
                1,
                gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/heads/free").exitCode
            )
            assertEquals(
                1,
                gitRun(gitWorld.remote, "rev-parse", "--verify", "-q", "refs/heads/free").exitCode
            )
        }
    }
}
