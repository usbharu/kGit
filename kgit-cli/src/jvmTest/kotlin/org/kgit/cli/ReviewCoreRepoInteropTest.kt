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
}
