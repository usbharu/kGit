package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Interoperability checks for core repository, fetch, push and revwalk fixes. */
class ReviewCoreRepoInteropTest {
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "Review User",
        "GIT_AUTHOR_EMAIL" to "review@example.com",
        "GIT_COMMITTER_NAME" to "Review User",
        "GIT_COMMITTER_EMAIL" to "review@example.com",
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

    private fun refs(repo: Path): List<String> =
        gitOk(repo, "for-each-ref", "--format=%(refname)").lines()
            .filter { it.isNotBlank() }
            .sorted()

    private fun commitFile(repo: Path, name: String, contents: String, message: String) {
        Files.writeString(repo.resolve(name), contents)
        gitOk(repo, "add", name)
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

    @Test
    fun FetchPruneWildcardStaysWithinDestinationNamespace() {
        requireGit()
        withTempDir { root ->
            val remote = root.resolve("remote.git")
            gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
            val seed = root.resolve("seed")
            gitOk(root, "clone", "-q", remote.toString(), seed.toString())
            gitOk(seed, "config", "user.name", "Review User")
            gitOk(seed, "config", "user.email", "review@example.com")
            commitFile(seed, "a.txt", "a\n", "a")
            gitOk(seed, "branch", "feature")
            gitOk(seed, "tag", "v1")
            gitOk(seed, "push", "-q", "origin", "main", "feature", "v1")

            fun prepareLocal(name: String): Path {
                val local = root.resolve(name)
                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "checkout", "-q", "--detach")
                gitOk(local, "branch", "stale")
                gitOk(local, "tag", "localtag")
                gitOk(local, "update-ref", "refs/remotes/origin/keep", "HEAD")
                commitFile(local, "b.txt", "b\n", "b")
                gitOk(local, "branch", "localOnly")
                return local
            }

            val gitLocal = prepareLocal("git-local")
            val kgitLocal = prepareLocal("kgit-local")

            val gitFetch = gitRun(
                gitLocal,
                "fetch",
                "--prune",
                "origin",
                "refs/heads/*:refs/heads/*"
            )
            assertEquals(0, gitFetch.exitCode, gitFetch.stderr)
            val kgitFetch = kg(
                kgitLocal,
                "fetch",
                "--prune",
                "origin",
                "refs/heads/*:refs/heads/*"
            )
            assertEquals(0, kgitFetch.exitCode, kgitFetch.stderr)

            val expectedRefs = refs(gitLocal)
            assertEquals(expectedRefs, refs(kgitLocal))
            assertFalse("refs/heads/stale" in expectedRefs)
            assertTrue("refs/tags/localtag" in expectedRefs)
            assertTrue("refs/tags/v1" in expectedRefs)
            assertTrue("refs/remotes/origin/keep" in expectedRefs)
            assertTrue("refs/heads/feature" in expectedRefs)

            // A short wildcard destination is a "funny ref" in Git: no local
            // refs are created and pruning must not escape into unrelated
            // namespaces such as tags, remotes or HEAD.
            val beforeInvalid = refs(kgitLocal)
            val invalid = kg(
                kgitLocal,
                "fetch",
                "--prune",
                "origin",
                "refs/heads/*:*"
            )
            assertEquals(0, invalid.exitCode, invalid.stderr)
            assertEquals(beforeInvalid, refs(kgitLocal))
            assertEquals(
                1,
                gitRun(
                    kgitLocal,
                    "rev-parse",
                    "--verify",
                    "-q",
                    "refs/heads/stale"
                ).exitCode
            )
            assertTrue("refs/remotes/origin/keep" in beforeInvalid)
            assertTrue("refs/tags/localtag" in beforeInvalid)
            assertTrue("HEAD" !in beforeInvalid)

            // Non-wildcard short destinations keep Git's branch DWIM.
            val shortGit = gitRun(
                gitLocal,
                "fetch",
                "origin",
                "refs/heads/feature:short-fetched"
            )
            val shortKgit = kg(
                kgitLocal,
                "fetch",
                "origin",
                "refs/heads/feature:short-fetched"
            )
            assertEquals(0, shortGit.exitCode, shortGit.stderr)
            assertEquals(0, shortKgit.exitCode, shortKgit.stderr)
            assertEquals(
                gitOk(gitLocal, "rev-parse", "refs/heads/short-fetched"),
                gitOk(kgitLocal, "rev-parse", "refs/heads/short-fetched")
            )
        }
    }

    @Test
    fun PushDefaultMatchingPushesSameNamedBranchesWithoutUpstream() {
        requireGit()
        withTempDir { root ->
            fun matchingWorld(name: String): Pair<Path, Path> {
                val base = root.resolve(name)
                val remote = base.resolve("remote.git")
                val seed = base.resolve("seed")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
                gitOk(root, "clone", "-q", remote.toString(), seed.toString())
                gitOk(seed, "config", "user.name", "Review User")
                gitOk(seed, "config", "user.email", "review@example.com")
                commitFile(seed, "base.txt", "base\n", "base")
                gitOk(seed, "branch", "topic")
                gitOk(seed, "push", "-q", "origin", "main", "topic")

                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Review User")
                gitOk(local, "config", "user.email", "review@example.com")
                commitFile(local, "local.txt", "local\n", "local")
                gitOk(local, "checkout", "-q", "-b", "topic", "origin/topic")
                commitFile(local, "topic.txt", "topic\n", "topic")
                gitOk(local, "checkout", "-q", "main")
                gitOk(local, "branch", "newlocal")
                // Matching must not require any upstream configuration.
                for (branch in listOf("main", "topic")) {
                    gitRun(local, "config", "--remove-section", "branch.$branch")
                }
                gitOk(local, "config", "push.default", "matching")
                return remote to local
            }

            val (gitRemote, gitLocal) = matchingWorld("git-matching")
            val (kgitRemote, kgitLocal) = matchingWorld("kgit-matching")
            val firstGit = gitRun(gitLocal, "push", "origin")
            val firstKgit = kg(kgitLocal, "push", "origin")
            assertEquals(0, firstGit.exitCode, firstGit.stderr)
            assertEquals(0, firstKgit.exitCode, firstKgit.stderr)
            for ((remote, local) in listOf(gitRemote to gitLocal, kgitRemote to kgitLocal)) {
                val refs = gitOk(remote, "for-each-ref", "--format=%(refname)").lines()
                    .filter { it.isNotBlank() }
                    .sorted()
                assertEquals(listOf("refs/heads/main", "refs/heads/topic"), refs)
                assertEquals(
                    gitOk(local, "rev-parse", "refs/heads/main"),
                    gitOk(remote, "rev-parse", "refs/heads/main")
                )
                assertEquals(
                    gitOk(local, "rev-parse", "refs/heads/topic"),
                    gitOk(remote, "rev-parse", "refs/heads/topic")
                )
            }

            // Matching still runs from a detached HEAD and only updates the
            // local branches whose names exist on the remote.
            for ((remote, local) in listOf(gitRemote to gitLocal, kgitRemote to kgitLocal)) {
                gitOk(local, "checkout", "-q", "topic")
                commitFile(local, "topic-extra.txt", "extra\n", "topic extra")
                gitOk(local, "checkout", "-q", "--detach")
            }
            val secondGit = gitRun(gitLocal, "push", "origin")
            val secondKgit = kg(kgitLocal, "push", "origin")
            assertEquals(0, secondGit.exitCode, secondGit.stderr)
            assertEquals(0, secondKgit.exitCode, secondKgit.stderr)
            for ((remote, local) in listOf(gitRemote to gitLocal, kgitRemote to kgitLocal)) {
                assertEquals(
                    gitOk(local, "rev-parse", "refs/heads/topic"),
                    gitOk(remote, "rev-parse", "refs/heads/topic")
                )
                assertEquals(
                    1,
                    gitRun(remote, "rev-parse", "--verify", "-q", "refs/heads/newlocal").exitCode
                )
            }
            assertEquals(
                gitOk(gitRemote, "for-each-ref", "--format=%(refname) %(objectname)"),
                gitOk(kgitRemote, "for-each-ref", "--format=%(refname) %(objectname)")
            )

            // With no branch in common on an empty remote, Git reports the
            // same failure and does not create a branch.
            fun emptyRemoteWorld(name: String): Pair<Path, Path> {
                val base = root.resolve(name)
                val remote = base.resolve("empty.git")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
                gitOk(root, "init", "-q", "-b", "main", local.toString())
                gitOk(local, "config", "user.name", "Review User")
                gitOk(local, "config", "user.email", "review@example.com")
                gitOk(local, "remote", "add", "origin", remote.toString())
                commitFile(local, "x.txt", "x\n", "x")
                gitOk(local, "config", "push.default", "matching")
                return remote to local
            }
            val (gitEmpty, gitEmptyLocal) = emptyRemoteWorld("git-empty")
            val (kgEmpty, kgEmptyLocal) = emptyRemoteWorld("kgit-empty")
            val gitEmptyPush = gitRun(gitEmptyLocal, "push", "origin")
            val kgEmptyPush = kg(kgEmptyLocal, "push", "origin")
            assertEquals(gitEmptyPush.exitCode, kgEmptyPush.exitCode, kgEmptyPush.stderr)
            assertEquals(1, kgEmptyPush.exitCode)
            assertEquals("", gitOk(gitEmpty, "for-each-ref"))
            assertEquals("", gitOk(kgEmpty, "for-each-ref"))
        }
    }

    @Test
    fun PushReceiveDenyCurrentBranchDeleteAndDeleteCurrentMatchGit() {
        requireGit()
        withTempDir { root ->
            fun updateWorld(name: String, denyCurrentBranch: String): Pair<Path, Path> {
                val base = root.resolve(name)
                val remote = base.resolve("remote")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "-b", "main", remote.toString())
                gitOk(remote, "config", "user.name", "Review User")
                gitOk(remote, "config", "user.email", "review@example.com")
                gitOk(remote, "config", "receive.denyCurrentBranch", denyCurrentBranch)
                commitFile(remote, "base.txt", "base\n", "base")
                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Review User")
                gitOk(local, "config", "user.email", "review@example.com")
                gitOk(local, "checkout", "-q", "-b", "other")
                commitFile(local, "other.txt", "other\n", "other")
                return remote to local
            }

            // Every boolean false spelling disables denyCurrentBranch.
            for (value in listOf("no", "off", "0", "false")) {
                val (gitRemote, gitLocal) = updateWorld("git-update-$value", value)
                val (kgRemote, kgLocal) = updateWorld("kgit-update-$value", value)
                val expected = gitRun(gitLocal, "push", "origin", "other:main")
                val actual = kg(kgLocal, "push", "origin", "other:main")
                assertEquals(0, expected.exitCode, value)
                assertEquals(expected.exitCode, actual.exitCode, "$value: ${actual.stderr}")
                assertEquals(
                    gitOk(gitRemote, "rev-parse", "refs/heads/main"),
                    gitOk(kgRemote, "rev-parse", "refs/heads/main")
                )
                assertFalse(actual.stderr.contains("currently checked out"), actual.stderr)
            }

            fun deleteWorld(
                name: String,
                denyCurrentBranch: String,
                denyDeleteCurrent: String?,
                denyDeletes: Boolean
            ): Pair<Path, Path> {
                val base = root.resolve(name)
                val remote = base.resolve("remote")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "-b", "main", remote.toString())
                gitOk(remote, "config", "user.name", "Review User")
                gitOk(remote, "config", "user.email", "review@example.com")
                gitOk(remote, "config", "receive.denyCurrentBranch", denyCurrentBranch)
                if (denyDeleteCurrent != null) {
                    gitOk(remote, "config", "receive.denyDeleteCurrent", denyDeleteCurrent)
                }
                if (denyDeletes) {
                    gitOk(remote, "config", "receive.denyDeletes", "true")
                }
                commitFile(remote, "base.txt", "base\n", "base")
                gitOk(remote, "branch", "topic")
                gitOk(remote, "checkout", "-q", "topic")
                gitOk(root, "clone", "-q", "-b", "topic", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Review User")
                gitOk(local, "config", "user.email", "review@example.com")
                return remote to local
            }

            data class DeleteCase(
                val label: String,
                val denyCurrentBranch: String,
                val denyDeleteCurrent: String?,
                val denyDeletes: Boolean,
                val expectedExit: Int,
                val expectedTopic: Boolean,
                val expectedMessage: String
            )
            val cases = listOf(
                DeleteCase(
                    "denyDeletes",
                    "ignore",
                    null,
                    true,
                    1,
                    true,
                    "deletion prohibited"
                ),
                DeleteCase(
                    "deleteCurrent-warn",
                    "ignore",
                    "warn",
                    false,
                    0,
                    false,
                    "warning: deleting the current branch"
                ),
                DeleteCase(
                    "deleteCurrent-ignore",
                    "ignore",
                    "ignore",
                    false,
                    0,
                    false,
                    ""
                ),
                DeleteCase(
                    "deleteCurrent-refuse",
                    "ignore",
                    "refuse",
                    false,
                    1,
                    true,
                    "deletion of the current branch prohibited"
                ),
                DeleteCase(
                    "deleteCurrent-default",
                    "ignore",
                    null,
                    false,
                    1,
                    true,
                    "deletion of the current branch prohibited"
                )
            )
            for (case in cases) {
                val (gitRemote, gitLocal) = deleteWorld(
                    "git-${case.label}",
                    case.denyCurrentBranch,
                    case.denyDeleteCurrent,
                    case.denyDeletes
                )
                val (kgitRemote, kgitLocal) = deleteWorld(
                    "kgit-${case.label}",
                    case.denyCurrentBranch,
                    case.denyDeleteCurrent,
                    case.denyDeletes
                )
                val expected = gitRun(gitLocal, "push", "origin", ":topic")
                val actual = kg(kgitLocal, "push", "origin", ":topic")
                assertEquals(case.expectedExit, expected.exitCode, "git ${case.label}")
                assertEquals(
                    case.expectedExit,
                    actual.exitCode,
                    "${case.label}: ${actual.stderr}"
                )
                if (case.expectedMessage.isNotEmpty()) {
                    assertTrue(
                        expected.stderr.contains(case.expectedMessage),
                        "git ${case.label}: ${expected.stderr}"
                    )
                    assertTrue(
                        actual.stderr.contains(case.expectedMessage),
                        "kgit ${case.label}: ${actual.stderr}"
                    )
                }
                val gitExists = gitRun(
                    gitRemote,
                    "rev-parse",
                    "--verify",
                    "-q",
                    "refs/heads/topic"
                ).exitCode == 0
                val kgitExists = gitRun(
                    kgitRemote,
                    "rev-parse",
                    "--verify",
                    "-q",
                    "refs/heads/topic"
                ).exitCode == 0
                assertEquals(case.expectedTopic, gitExists, "git ${case.label}")
                assertEquals(case.expectedTopic, kgitExists, "kgit ${case.label}")
            }
        }
    }
}
