package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Git interoperability checks for clone branch/tag selection, custom fetch
 * refspec tracking resolution, push refspec handling and revwalk ordering.
 */
class Wave3TransferBranchInteropTest {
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

    private fun addCommit(directory: Path, file: String, contents: String, message: String) {
        Files.writeString(directory.resolve(file), contents)
        gitOk(directory, "add", "-A")
        gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

    private fun normalize(text: String, remote: Path): String =
        text.replace(remote.toString(), "<remote>")
            .replace(remote.toString().removeSuffix(".git"), "<remote>")

    @Test
    fun cloneBranchOptionFallsBackToTagsAndDetachesHeadLikeGit() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            addCommit(source, "a.txt", "one\n", "one")
            gitOk(source, "tag", "light")
            addCommit(source, "a.txt", "two\n", "two")
            gitOk(source, "tag", "v1")
            gitOk(source, "-c", "tag.gpgSign=false", "tag", "-a", "annotated", "-m", "annotated")
            gitOk(source, "branch", "side", "HEAD~1")
            // A branch takes precedence when the name is both a branch and a tag.
            gitOk(source, "tag", "side", "HEAD")
            val blob = gitOk(source, "rev-parse", "HEAD:a.txt").trim()
            gitOk(source, "tag", "blobtag", blob)

            for (tag in listOf("light", "v1", "annotated")) {
                val gitClone = root.resolve("git-$tag")
                val kgitClone = root.resolve("kgit-$tag")
                assertEquals(
                    0,
                    gitRun(root, "clone", "-q", "-b", tag, source.toString(), gitClone.toString()).exitCode
                )
                val actual = kg(root, "clone", "-q", "-b", tag, source.toString(), kgitClone.toString())
                assertEquals(0, actual.exitCode, actual.stderr)

                assertEquals(
                    Files.readString(gitClone.resolve(".git/HEAD")),
                    Files.readString(kgitClone.resolve(".git/HEAD"))
                )
                assertEquals(
                    gitOk(gitClone, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitClone, "for-each-ref", "--format=%(refname) %(objectname)")
                )
                assertEquals(
                    gitOk(gitClone, "symbolic-ref", "refs/remotes/origin/HEAD"),
                    gitOk(kgitClone, "symbolic-ref", "refs/remotes/origin/HEAD")
                )
                assertEquals(
                    gitOk(gitClone, "rev-parse", "HEAD"),
                    gitOk(kgitClone, "rev-parse", "HEAD")
                )
                assertEquals(
                    gitOk(gitClone, "status", "--porcelain"),
                    gitOk(kgitClone, "status", "--porcelain")
                )
                assertEquals(
                    gitRun(gitClone, "config", "--get", "branch.$tag.remote").exitCode,
                    gitRun(kgitClone, "config", "--get", "branch.$tag.remote").exitCode
                )
            }

            val gitSide = root.resolve("git-side")
            val kgitSide = root.resolve("kgit-side")
            assertEquals(0, gitRun(root, "clone", "-q", "-b", "side", source.toString(), gitSide.toString()).exitCode)
            assertEquals(0, kg(root, "clone", "-q", "-b", "side", source.toString(), kgitSide.toString()).exitCode)
            assertEquals(
                Files.readString(gitSide.resolve(".git/HEAD")),
                Files.readString(kgitSide.resolve(".git/HEAD"))
            )
            assertEquals(
                gitOk(gitSide, "symbolic-ref", "refs/remotes/origin/HEAD"),
                gitOk(kgitSide, "symbolic-ref", "refs/remotes/origin/HEAD")
            )

            val gitMissing = gitRun(root, "clone", "-q", "-b", "missing", source.toString(), root.resolve("git-missing").toString())
            val kgitMissing = kg(root, "clone", "-q", "-b", "missing", source.toString(), root.resolve("kgit-missing").toString())
            assertEquals(128, gitMissing.exitCode)
            assertEquals(gitMissing.exitCode, kgitMissing.exitCode, kgitMissing.stderr)

            val gitBlob = gitRun(root, "clone", "-q", "-b", "blobtag", source.toString(), root.resolve("git-blob").toString())
            val kgitBlob = kg(root, "clone", "-q", "-b", "blobtag", source.toString(), root.resolve("kgit-blob").toString())
            assertEquals(128, gitBlob.exitCode)
            assertEquals(gitBlob.exitCode, kgitBlob.exitCode, kgitBlob.stderr)
            assertFalse(Files.exists(root.resolve("kgit-blob")))
            assertFalse(Files.exists(root.resolve("kgit-missing")))
            assertTrue(kgitBlob.stderr.isNotBlank())
        }
    }

    @Test
    fun customFetchRefspecDrivesBranchUpstreamAndPushTrackingLikeGit() {
        requireGit()
        withTempDir { root ->
            data class World(val remote: Path, val local: Path)

            fun setup(name: String): World {
                val base = root.resolve(name)
                val remote = base.resolve("remote.git")
                gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
                val seed = base.resolve("seed")
                gitOk(root, "clone", "-q", remote.toString(), seed.toString())
                gitOk(seed, "config", "user.name", "Wave User")
                gitOk(seed, "config", "user.email", "wave@example.com")
                addCommit(seed, "f.txt", "one\n", "one")
                gitOk(seed, "push", "-q", "origin", "main")
                gitOk(seed, "checkout", "-q", "-b", "feature")
                addCommit(seed, "f.txt", "two\n", "two")
                gitOk(seed, "push", "-q", "origin", "feature")
                gitOk(seed, "checkout", "-q", "main")

                val local = base.resolve("local")
                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Wave User")
                gitOk(local, "config", "user.email", "wave@example.com")
                gitOk(local, "config", "--unset-all", "remote.origin.fetch")
                gitOk(
                    local,
                    "config",
                    "--add",
                    "remote.origin.fetch",
                    "+refs/heads/*:refs/remotes/origin/mirror/*"
                )
                gitOk(local, "fetch", "-q", "origin")
                // Stale conventional tracking refs that must not be consulted.
                val first = gitOk(seed, "rev-parse", "refs/heads/feature~1").trim()
                gitOk(local, "update-ref", "refs/remotes/origin/feature", first)
                gitOk(local, "update-ref", "refs/remotes/origin/main", first)
                return World(remote, local)
            }

            val gitWorld = setup("git-world")
            val kgitWorld = setup("kgit-world")
            val firstCommit = gitOk(gitWorld.local, "rev-parse", "refs/heads/main").trim()

            // The branch's configured upstream maps to mirror/feature, not the
            // stale default origin/feature ref.
            for (world in listOf(gitWorld, kgitWorld)) {
                gitOk(
                    world.local,
                    "checkout",
                    "-q",
                    "-b",
                    "topic",
                    "refs/remotes/origin/mirror/feature"
                )
                gitOk(world.local, "config", "branch.topic.remote", "origin")
                gitOk(world.local, "config", "branch.topic.merge", "refs/heads/feature")
                gitOk(world.local, "checkout", "-q", "main")
            }
            val gitDelete = gitRun(gitWorld.local, "branch", "-d", "topic")
            val kgitDelete = kg(kgitWorld.local, "branch", "-d", "topic")
            assertEquals(0, gitDelete.exitCode, gitDelete.stderr)
            assertEquals(gitDelete.exitCode, kgitDelete.exitCode, kgitDelete.stderr)
            assertTrue(kgitDelete.stderr.contains("refs/remotes/origin/mirror/feature"), kgitDelete.stderr)
            assertEquals(
                1,
                gitRun(kgitWorld.local, "rev-parse", "--verify", "-q", "refs/heads/topic").exitCode
            )

            addCommit(gitWorld.local, "f.txt", "three\n", "three")
            addCommit(kgitWorld.local, "f.txt", "three\n", "three")

            fun assertPushMatches(
                label: String,
                gitArgs: List<String>,
                kgitArgs: List<String>
            ) {
                val gitResult = gitRun(gitWorld.local, "push", *gitArgs.toTypedArray())
                val kgitResult = kg(kgitWorld.local, "push", *kgitArgs.toTypedArray())
                assertEquals(gitResult.exitCode, kgitResult.exitCode, label)
                assertEquals(
                    normalize(gitResult.stderr, gitWorld.remote),
                    normalize(kgitResult.stderr, kgitWorld.remote),
                    label
                )
                assertEquals(
                    normalize(gitResult.stdoutText(), gitWorld.remote),
                    normalize(kgitResult.stdoutText(), kgitWorld.remote),
                    label
                )
                assertEquals(
                    gitOk(gitWorld.local, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.local, "for-each-ref", "--format=%(refname) %(objectname)"),
                    label
                )
                assertEquals(
                    gitOk(gitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    label
                )
            }

            assertPushMatches("update-main", listOf("origin", "main"), listOf("origin", "main"))
            val newHead = gitOk(gitWorld.local, "rev-parse", "HEAD").trim()
            assertEquals(
                newHead,
                gitOk(kgitWorld.local, "rev-parse", "refs/remotes/origin/mirror/main").trim()
            )
            assertEquals(
                firstCommit,
                gitOk(kgitWorld.local, "rev-parse", "refs/remotes/origin/main").trim()
            )

            for (world in listOf(gitWorld, kgitWorld)) {
                gitOk(world.local, "branch", "other")
            }
            assertPushMatches("push-other", listOf("origin", "other"), listOf("origin", "other"))
            assertEquals(
                newHead,
                gitOk(kgitWorld.local, "rev-parse", "refs/remotes/origin/mirror/other").trim()
            )
            assertEquals(
                1,
                gitRun(kgitWorld.local, "rev-parse", "--verify", "-q", "refs/remotes/origin/other").exitCode
            )

            assertPushMatches(
                "delete-other",
                listOf("origin", "--delete", "other"),
                listOf("origin", "--delete", "other")
            )
            assertEquals(
                1,
                gitRun(kgitWorld.local, "rev-parse", "--verify", "-q", "refs/remotes/origin/mirror/other").exitCode
            )
        }
    }

    @Test
    fun pushDeleteShortTagNamesAndWildcardRefspecsMatchGit() {
        requireGit()
        withTempDir { root ->
            data class PushWorld(val remote: Path, val local: Path)

            fun setup(name: String): PushWorld {
                val base = root.resolve(name)
                val remote = base.resolve("remote.git")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
                gitOk(root, "init", "-q", "-b", "main", local.toString())
                gitOk(local, "config", "user.name", "Wave User")
                gitOk(local, "config", "user.email", "wave@example.com")
                gitOk(local, "remote", "add", "origin", remote.toString())
                addCommit(local, "f.txt", "one\n", "one")
                gitOk(local, "push", "-q", "-u", "origin", "main")
                gitOk(local, "tag", "v1")
                gitOk(local, "-c", "tag.gpgSign=false", "tag", "-a", "annotated", "-m", "annotated")
                gitOk(local, "tag", "colontag")
                gitOk(local, "branch", "br")
                gitOk(local, "tag", "same")
                gitOk(local, "branch", "same")
                gitOk(
                    local,
                    "push",
                    "-q",
                    "origin",
                    "v1",
                    "annotated",
                    "colontag",
                    "refs/heads/br:refs/heads/br",
                    "refs/heads/same:refs/heads/same",
                    "refs/tags/same:refs/tags/same"
                )
                return PushWorld(remote, local)
            }

            val gitWorld = setup("git-push")
            val kgitWorld = setup("kgit-push")

            fun runBoth(label: String, vararg args: String) {
                val expected = gitRun(gitWorld.local, "push", *args)
                val actual = kg(kgitWorld.local, "push", *args)
                assertEquals(expected.exitCode, actual.exitCode, label)
                assertEquals(
                    normalize(expected.stderr, gitWorld.remote),
                    normalize(actual.stderr, kgitWorld.remote),
                    label
                )
                assertEquals(
                    normalize(expected.stdoutText(), gitWorld.remote),
                    normalize(actual.stdoutText(), kgitWorld.remote),
                    label
                )
                assertEquals(
                    gitOk(gitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    label
                )
            }

            runBoth("delete-tag", "origin", "--delete", "v1")
            assertEquals(
                1,
                gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/tags/v1").exitCode
            )
            assertEquals(
                1,
                gitRun(kgitWorld.local, "rev-parse", "--verify", "-q", "refs/remotes/origin/v1").exitCode
            )
            runBoth("delete-annotated-tag", "origin", "--delete", "annotated")
            runBoth("delete-branch", "origin", "--delete", "br")
            runBoth("delete-colon-tag-short", "origin", ":colontag")
            assertEquals(
                1,
                gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/tags/colontag").exitCode
            )
            assertEquals(
                0,
                gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/heads/same").exitCode
            )
            runBoth("delete-short-missing", "origin", "--delete", "missing")
            runBoth("delete-ambiguous", "origin", "--delete", "same")

            for (world in listOf(gitWorld, kgitWorld)) {
                gitOk(world.local, "branch", "alpha")
                gitOk(world.local, "branch", "zeta")
                gitOk(world.local, "branch", "feature/x")
                gitOk(world.local, "branch", "feature/y")
                gitOk(world.local, "branch", "release/one")
            }
            runBoth("wildcard-heads", "origin", "refs/heads/*:refs/heads/*")
            for (ref in listOf("refs/heads/alpha", "refs/heads/zeta", "refs/heads/feature/x")) {
                assertEquals(0, gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", ref).exitCode, ref)
            }
            runBoth(
                "wildcard-prefix",
                "origin",
                "refs/heads/feature/*:refs/heads/mirror/*"
            )
            assertEquals(
                0,
                gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/heads/mirror/y").exitCode
            )
            for (world in listOf(gitWorld, kgitWorld)) {
                gitOk(world.local, "branch", "solo/one")
            }
            runBoth("wildcard-source-only", "origin", "refs/heads/solo/*")
            assertEquals(
                0,
                gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/heads/solo/one").exitCode
            )
            runBoth(
                "wildcard-no-match",
                "origin",
                "refs/heads/nope/*:refs/heads/nope/*"
            )
            runBoth("wildcard-delete-invalid", "origin", "--delete", "refs/heads/*")
        }
    }

    @Test
    fun previousCheckoutRevisionResolvesLikeGit() {
        requireGit()
        withTempDir { root ->
            fun setup(name: String): Path {
                val repo = root.resolve(name)
                initGitRepository(repo)
                addCommit(repo, "f.txt", "one\n", "one")
                gitOk(repo, "checkout", "-q", "-b", "side")
                addCommit(repo, "f.txt", "two\n", "two")
                gitOk(repo, "checkout", "-q", "main")
                return repo
            }
            val gitRepo = setup("git-prev")
            val kgitRepo = setup("kgit-prev")
            for (spec in listOf("@{-1}", "@{-2}", "@{-1}~1", "@{-3}")) {
                val expected = gitRun(gitRepo, "rev-parse", "--verify", spec)
                val actual = kg(kgitRepo, "rev-parse", "--verify", spec)
                assertEquals(expected.exitCode, actual.exitCode, spec)
                assertEquals(expected.stdoutText(), actual.stdoutText(), spec)
            }
        }
    }

    @Test
    fun pushDefaultModesMatchGitWhenRefspecIsOmitted() {
        requireGit()
        withTempDir { root ->
            data class PushWorld(val remote: Path, val local: Path)

            fun baseWorld(name: String): PushWorld {
                val base = root.resolve(name)
                val remote = base.resolve("remote.git")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
                gitOk(root, "init", "-q", "-b", "main", local.toString())
                gitOk(local, "config", "user.name", "Wave User")
                gitOk(local, "config", "user.email", "wave@example.com")
                gitOk(local, "remote", "add", "origin", remote.toString())
                addCommit(local, "f.txt", "one\n", "one")
                gitOk(local, "push", "-q", "-u", "origin", "main")
                return PushWorld(remote, local)
            }

            fun pair(name: String, prepare: (PushWorld) -> Unit): Pair<PushWorld, PushWorld> {
                val gitWorld = baseWorld("git-$name")
                val kgitWorld = baseWorld("kgit-$name")
                prepare(gitWorld)
                prepare(kgitWorld)
                return gitWorld to kgitWorld
            }

            fun comparePush(
                label: String,
                gitWorld: PushWorld,
                kgitWorld: PushWorld
            ): Pair<GitResult, CliResult> {
                val expected = gitRun(gitWorld.local, "push", "origin")
                val actual = kg(kgitWorld.local, "push", "origin")
                assertEquals(expected.exitCode, actual.exitCode, label)
                assertEquals(
                    normalize(expected.stderr, gitWorld.remote),
                    normalize(actual.stderr, kgitWorld.remote),
                    label
                )
                assertEquals(
                    normalize(expected.stdoutText(), gitWorld.remote),
                    normalize(actual.stdoutText(), kgitWorld.remote),
                    label
                )
                assertEquals(
                    gitOk(gitWorld.local, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.local, "for-each-ref", "--format=%(refname) %(objectname)"),
                    label
                )
                assertEquals(
                    gitOk(gitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    label
                )
                return expected to actual
            }

            for (mode in listOf("simple", "upstream", "nothing")) {
                val (gitWorld, kgitWorld) = pair(mode) { world ->
                    gitOk(world.local, "checkout", "-q", "-b", "topic")
                    addCommit(world.local, "f.txt", "topic\n", "topic")
                    gitOk(world.local, "config", "push.default", mode)
                }
                comparePush("$mode-no-upstream", gitWorld, kgitWorld)
            }

            run {
                val (gitWorld, kgitWorld) = pair("current") { world ->
                    gitOk(world.local, "checkout", "-q", "-b", "topic")
                    addCommit(world.local, "f.txt", "topic\n", "topic")
                    gitOk(world.local, "config", "push.default", "current")
                }
                comparePush("current", gitWorld, kgitWorld)
                assertEquals(
                    0,
                    gitRun(kgitWorld.remote, "rev-parse", "--verify", "-q", "refs/heads/topic").exitCode
                )
            }

            run {
                val (gitWorld, kgitWorld) = pair("simple-matching") { world ->
                    gitOk(world.local, "checkout", "-q", "-b", "topic")
                    addCommit(world.local, "f.txt", "topic\n", "topic")
                    gitOk(world.local, "push", "-q", "-u", "origin", "topic")
                    addCommit(world.local, "f.txt", "topic2\n", "topic2")
                    gitOk(world.local, "config", "push.default", "simple")
                }
                comparePush("simple-matching", gitWorld, kgitWorld)
            }

            run {
                val (gitWorld, kgitWorld) = pair("simple-mismatch-and-upstream") { world ->
                    gitOk(world.local, "checkout", "-q", "-b", "topic")
                    addCommit(world.local, "f.txt", "topic\n", "topic")
                    gitOk(world.local, "push", "-q", "-u", "origin", "topic:up")
                    gitOk(world.local, "config", "push.default", "simple")
                }
                val (expected, actual) = comparePush(
                    "simple-mismatch",
                    gitWorld,
                    kgitWorld
                )
                assertEquals(128, expected.exitCode)
                assertTrue(
                    expected.stderr.contains("upstream branch of your current branch does not match")
                )
                assertTrue(
                    actual.stderr.contains("upstream branch of your current branch does not match"),
                    actual.stderr
                )

                for (world in listOf(gitWorld, kgitWorld)) {
                    gitOk(world.local, "config", "push.default", "upstream")
                    addCommit(world.local, "f.txt", "topic2\n", "topic2")
                }
                comparePush("upstream-configured", gitWorld, kgitWorld)
                assertEquals(
                    gitOk(gitWorld.local, "rev-parse", "HEAD").trim(),
                    gitOk(gitWorld.remote, "rev-parse", "refs/heads/up").trim()
                )
                assertEquals(
                    gitOk(kgitWorld.local, "rev-parse", "HEAD").trim(),
                    gitOk(kgitWorld.remote, "rev-parse", "refs/heads/up").trim()
                )
            }
        }
    }

    @Test
    fun receiveDenyCurrentBranchAndDenyNonFastForwardsMatchGit() {
        requireGit()
        withTempDir { root ->
            data class PolicyWorld(val remote: Path, val local: Path)

            fun policyWorld(name: String, denyCurrentBranch: String?): PolicyWorld {
                val base = root.resolve(name)
                val remote = base.resolve("remote")
                val local = base.resolve("local")
                gitOk(root, "init", "-q", "-b", "main", remote.toString())
                gitOk(remote, "config", "user.name", "Wave User")
                gitOk(remote, "config", "user.email", "wave@example.com")
                if (denyCurrentBranch != null) {
                    gitOk(remote, "config", "receive.denyCurrentBranch", denyCurrentBranch)
                }
                addCommit(remote, "base.txt", "base\n", "base")
                gitOk(root, "clone", "-q", remote.toString(), local.toString())
                gitOk(local, "config", "user.name", "Wave User")
                gitOk(local, "config", "user.email", "wave@example.com")
                gitOk(local, "checkout", "-q", "-b", "other")
                addCommit(local, "other.txt", "other\n", "other")
                return PolicyWorld(remote, local)
            }

            fun assertSameRemoteState(label: String, gitWorld: PolicyWorld, kgitWorld: PolicyWorld) {
                assertEquals(
                    gitOk(gitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    label
                )
                assertEquals(
                    gitOk(gitWorld.remote, "status", "--porcelain"),
                    gitOk(kgitWorld.remote, "status", "--porcelain"),
                    label
                )
                assertEquals(
                    Files.exists(gitWorld.remote.resolve("other.txt")),
                    Files.exists(kgitWorld.remote.resolve("other.txt")),
                    label
                )
                assertEquals(
                    Files.readString(gitWorld.remote.resolve("base.txt")),
                    Files.readString(kgitWorld.remote.resolve("base.txt")),
                    label
                )
            }

            for ((mode, expectedExit, summary) in listOf(
                Triple("refuse", 1, "(branch is currently checked out)"),
                Triple("ignore", 0, ""),
                Triple("false", 0, ""),
                Triple("warn", 0, "warning: updating the current branch"),
                Triple("updateInstead", 0, "")
            )) {
                val gitWorld = policyWorld("git-$mode", mode)
                val kgitWorld = policyWorld("kgit-$mode", mode)
                val expected = gitRun(gitWorld.local, "push", "origin", "other:main")
                val actual = kg(kgitWorld.local, "push", "origin", "other:main")
                assertEquals(expectedExit, expected.exitCode, mode)
                assertEquals(expected.exitCode, actual.exitCode, "$mode: ${actual.stderr}")
                if (summary.isNotEmpty()) {
                    assertTrue(expected.stderr.contains(summary), "$mode git: ${expected.stderr}")
                    assertTrue(actual.stderr.contains(summary), "$mode kGit: ${actual.stderr}")
                }
                assertSameRemoteState(mode, gitWorld, kgitWorld)
            }

            run {
                val gitWorld = policyWorld("git-updateInstead-unstaged", "updateInstead")
                val kgitWorld = policyWorld("kgit-updateInstead-unstaged", "updateInstead")
                for (world in listOf(gitWorld, kgitWorld)) {
                    Files.writeString(world.remote.resolve("base.txt"), "dirty\n")
                }
                val expected = gitRun(gitWorld.local, "push", "origin", "other:main")
                val actual = kg(kgitWorld.local, "push", "origin", "other:main")
                assertEquals(1, expected.exitCode)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(
                    expected.stderr.contains("(Working directory has unstaged changes)"),
                    expected.stderr
                )
                assertTrue(
                    actual.stderr.contains("(Working directory has unstaged changes)"),
                    actual.stderr
                )
                assertSameRemoteState("updateInstead-unstaged", gitWorld, kgitWorld)
            }

            run {
                val gitWorld = policyWorld("git-updateInstead-staged", "updateInstead")
                val kgitWorld = policyWorld("kgit-updateInstead-staged", "updateInstead")
                for (world in listOf(gitWorld, kgitWorld)) {
                    Files.writeString(world.remote.resolve("base.txt"), "staged\n")
                    gitOk(world.remote, "add", "base.txt")
                }
                val expected = gitRun(gitWorld.local, "push", "origin", "other:main")
                val actual = kg(kgitWorld.local, "push", "origin", "other:main")
                assertEquals(1, expected.exitCode)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(
                    expected.stderr.contains("(Working directory has staged changes)"),
                    expected.stderr
                )
                assertTrue(
                    actual.stderr.contains("(Working directory has staged changes)"),
                    actual.stderr
                )
                assertSameRemoteState("updateInstead-staged", gitWorld, kgitWorld)
            }

            run {
                val gitWorld = policyWorld("git-updateInstead-untracked", "updateInstead")
                val kgitWorld = policyWorld("kgit-updateInstead-untracked", "updateInstead")
                for (world in listOf(gitWorld, kgitWorld)) {
                    Files.writeString(world.remote.resolve("other.txt"), "untracked\n")
                }
                val expected = gitRun(gitWorld.local, "push", "origin", "other:main")
                val actual = kg(kgitWorld.local, "push", "origin", "other:main")
                assertEquals(1, expected.exitCode)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(
                    expected.stderr.contains("(Could not update working tree to new HEAD)"),
                    expected.stderr
                )
                assertTrue(
                    actual.stderr.contains("(Could not update working tree to new HEAD)"),
                    actual.stderr
                )
                assertSameRemoteState("updateInstead-untracked", gitWorld, kgitWorld)
            }

            run {
                fun nffWorld(name: String): PolicyWorld {
                    val base = root.resolve(name)
                    val remote = base.resolve("remote.git")
                    val local = base.resolve("local")
                    gitOk(root, "init", "-q", "--bare", "-b", "main", remote.toString())
                    gitOk(remote, "config", "receive.denyNonFastForwards", "true")
                    gitOk(root, "init", "-q", "-b", "main", local.toString())
                    gitOk(local, "config", "user.name", "Wave User")
                    gitOk(local, "config", "user.email", "wave@example.com")
                    gitOk(local, "remote", "add", "origin", remote.toString())
                    addCommit(local, "f.txt", "one\n", "one")
                    gitOk(local, "push", "-q", "-u", "origin", "main")
                    gitOk(local, "checkout", "-q", "-b", "other")
                    addCommit(local, "f.txt", "other\n", "other")
                    gitOk(local, "checkout", "-q", "main")
                    addCommit(local, "f.txt", "remote2\n", "remote2")
                    gitOk(local, "push", "-q", "origin", "main")
                    return PolicyWorld(remote, local)
                }

                val gitWorld = nffWorld("git-denyNonFastForwards")
                val kgitWorld = nffWorld("kgit-denyNonFastForwards")
                val expected = gitRun(gitWorld.local, "push", "--force", "origin", "other:main")
                val actual = kg(kgitWorld.local, "push", "--force", "origin", "other:main")
                assertEquals(1, expected.exitCode)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(
                    expected.stderr.contains("(non-fast-forward)"),
                    expected.stderr
                )
                assertTrue(
                    actual.stderr.contains("(non-fast-forward)"),
                    actual.stderr
                )
                assertEquals(
                    gitOk(gitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitWorld.remote, "for-each-ref", "--format=%(refname) %(objectname)")
                )
            }
        }
    }
}
