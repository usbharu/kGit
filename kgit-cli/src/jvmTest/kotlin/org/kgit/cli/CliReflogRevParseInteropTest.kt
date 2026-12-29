package org.kgit.cli

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * `core.logAllRefUpdates`, reflog revision syntax, repository path options of
 * `rev-parse`, verify-pack limits and the usage exit codes the scripts around
 * those commands depend on.
 */
@MutationTest
class CliReflogRevParseInteropTest {
    private fun gitOk(directory: Path, vararg args: String): String {
        val result = runGit(directory, *args)
        assertEquals(
            0,
            result.exitCode,
            "git ${args.joinToString(" ")} failed: ${result.stderr}"
        )
        return result.stdoutText()
    }

    private fun kgOk(directory: Path, vararg args: String): CliResult {
        val result = runKg(directory, *args)
        assertEquals(
            0,
            result.exitCode,
            "kgit ${args.joinToString(" ")} failed: ${result.stderr}"
        )
        return result
    }

    @Test
    fun logAllRefUpdatesFalseKeepsExistingLogsButSuppressesNewOnes() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            gitOk(repo, "branch", "side")
            gitOk(repo, "checkout", "-q", "side")
            Files.writeString(repo.resolve("side.txt"), "side\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
            gitOk(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("main.txt"), "main\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
            gitOk(repo, "config", "core.logAllRefUpdates", "false")

            val headLog = repo.resolve(".git/logs/HEAD")
            val mainLog = repo.resolve(".git/logs/refs/heads/main")
            fun lines(path: java.nio.file.Path): Int =
                Files.readString(path).lineSequence().count { it.isNotEmpty() }

            // Git continues appending to reflogs that already exist; the
            // setting only stops creation of new logs.
            var headLines = lines(headLog)
            var mainLines = lines(mainLog)
            Files.writeString(repo.resolve("kgit.txt"), "kgit\n")
            kgOk(repo, "add", "-A")
            kgOk(repo, "commit", "-m", "kgit commit")
            assertEquals(headLines + 1, lines(headLog))
            assertEquals(mainLines + 1, lines(mainLog))

            headLines = lines(headLog)
            kgOk(repo, "checkout", "-b", "feature")
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/heads/feature")))
            assertEquals(headLines + 1, lines(headLog))

            headLines = lines(headLog)
            kgOk(repo, "reset", "--hard", "HEAD")
            assertEquals(headLines + 1, lines(headLog))

            headLines = lines(headLog)
            kgOk(repo, "merge", "--no-ff", "-m", "merge side", "side")
            assertEquals(headLines + 1, lines(headLog))

            kgOk(repo, "tag", "t1")
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/tags/t1")))
            kgOk(repo, "branch", "b1")
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/heads/b1")))
        }
    }

    @Test
    fun logAllRefUpdatesAlwaysLogsTagsLikeGitAndTrueStopsThat() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            gitOk(repo, "config", "core.logAllRefUpdates", "always")

            kgOk(repo, "tag", "kgit-tag")
            gitOk(repo, "tag", "git-tag")
            val kgitLog = repo.resolve(".git/logs/refs/tags/kgit-tag")
            val gitLog = repo.resolve(".git/logs/refs/tags/git-tag")
            assertTrue(Files.isRegularFile(kgitLog))
            assertEquals(
                Files.readString(gitLog).substringAfter('\t'),
                Files.readString(kgitLog).substringAfter('\t')
            )
            kgOk(repo, "branch", "kgit-branch")
            assertTrue(Files.isRegularFile(repo.resolve(".git/logs/refs/heads/kgit-branch")))

            gitOk(repo, "config", "core.logAllRefUpdates", "true")
            kgOk(repo, "tag", "kgit-normal")
            gitOk(repo, "tag", "git-normal")
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/tags/kgit-normal")))
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/tags/git-normal")))
        }
    }

    @Test
    fun tagReflogShortDateUsesUtcIndependentOfCommitOffsetAndProcessTimezone() {
        requireGit()
        // Boundary instants where the committer's local date and UTC date differ:
        // 2020-01-01 00:30 +0900 is 2019-12-31 UTC, and
        // 2020-01-01 23:30 -0500 is 2020-01-02 UTC.
        val cases = listOf(
            Triple(1577806200L, "+0900", "2019-12-31"),
            Triple(1577939400L, "-0500", "2020-01-02")
        )
        for ((epoch, offset, expectedDate) in cases) {
            for (processTimezone in listOf("Asia/Tokyo", "UTC")) {
                withTempDir { root ->
                    val repo = root.resolve("repo")
                    initGitRepository(repo)
                    gitOk(repo, "config", "core.logAllRefUpdates", "always")
                    Files.writeString(repo.resolve("boundary.txt"), "content\n")
                    gitOk(repo, "add", "boundary.txt")
                    val date = "@$epoch $offset"
                    val committed = runGit(
                        repo,
                        "-c", "commit.gpgsign=false",
                        "commit", "-q", "-m", "boundary",
                        environment = mapOf(
                            "GIT_AUTHOR_DATE" to date,
                            "GIT_COMMITTER_DATE" to date
                        )
                    )
                    assertEquals(0, committed.exitCode, committed.stderr)

                    val env = mapOf("TZ" to processTimezone)
                    val gitTag = runGit(repo, "tag", "git-tag", environment = env)
                    assertEquals(0, gitTag.exitCode, gitTag.stderr)
                    val kgitTag = runKg(repo, "tag", "kgit-tag", env = env)
                    assertEquals(0, kgitTag.exitCode, kgitTag.stderr)

                    val gitMessage = Files.readString(
                        repo.resolve(".git/logs/refs/tags/git-tag")
                    ).substringAfter('\t')
                    val kgitMessage = Files.readString(
                        repo.resolve(".git/logs/refs/tags/kgit-tag")
                    ).substringAfter('\t')
                    val label = "offset=$offset TZ=$processTimezone"
                    assertTrue(
                        gitMessage.contains("(boundary, $expectedDate)"),
                        "$label: $gitMessage"
                    )
                    assertEquals(gitMessage, kgitMessage, label)
                }
            }
        }
    }

    @Test
    fun reflogRevisionSyntaxMatchesGitForKgitWrittenReflogs() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            kgOk(repo, "checkout", "-b", "feature")
            Files.writeString(repo.resolve("feature.txt"), "feature\n")
            kgOk(repo, "add", "-A")
            kgOk(repo, "commit", "-m", "feature commit")

            val specs = listOf(
                "HEAD@{0}",
                "HEAD@{1}",
                "HEAD@{2}",
                "feature@{0}",
                "feature@{1}",
                "main@{0}",
                "@{0}",
                "HEAD@{0}~1"
            )
            for (spec in specs) {
                val expected = runGit(repo, "rev-parse", spec)
                val actual = runKg(repo, "rev-parse", spec)
                assertEquals(expected.exitCode, actual.exitCode, spec)
                assertEquals(expected.stdoutText(), actual.stdoutText(), spec)
            }

            val tooOldGit = runGit(repo, "rev-parse", "HEAD@{99}")
            val tooOldKg = runKg(repo, "rev-parse", "HEAD@{99}")
            assertEquals(tooOldGit.exitCode, tooOldKg.exitCode)
            assertEquals(tooOldGit.stderr, tooOldKg.stderr)

            gitOk(repo, "branch", "no-log")
            Files.delete(repo.resolve(".git/logs/refs/heads/no-log"))
            assertEquals(
                runGit(repo, "rev-parse", "no-log@{0}").exitCode,
                runKg(repo, "rev-parse", "no-log@{0}").exitCode
            )

            gitOk(repo, "config", "branch.feature.remote", ".")
            gitOk(repo, "config", "branch.feature.merge", "refs/heads/main")
            for (spec in listOf("feature@{upstream}", "feature@{u}")) {
                val expected = runGit(repo, "rev-parse", spec)
                val actual = runKg(repo, "rev-parse", spec)
                assertEquals(expected.exitCode, actual.exitCode, spec)
                assertEquals(expected.stdoutText(), actual.stdoutText(), spec)
            }
        }
    }

    @Test
    fun revParseRepositoryPathOptionsMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            val nested = repo.resolve("sub/nested")
            Files.createDirectories(nested)
            val linked = root.resolve("linked")
            gitOk(repo, "worktree", "add", "-q", linked.toString(), "-b", "linked-branch")
            val linkedNested = linked.resolve("sub/nested")
            Files.createDirectories(linkedNested)
            val options = listOf(
                "--show-prefix",
                "--show-cdup",
                "--is-inside-git-dir",
                "--is-bare-repository",
                "--git-dir",
                "--git-common-dir"
            )
            for (directory in listOf(
                repo,
                nested,
                repo.resolve(".git"),
                linked,
                linkedNested
            )) {
                for (option in options) {
                    val expected = runGit(directory, "rev-parse", option)
                    val actual = runKg(directory, "rev-parse", option)
                    assertEquals(
                        expected.exitCode,
                        actual.exitCode,
                        "$option from $directory"
                    )
                    val expectedText = expected.stdoutText().trim()
                    val actualText = actual.stdoutText().trim()
                    if (expectedText.startsWith("/") && actualText.startsWith("/")) {
                        assertEquals(
                            Path.of(expectedText).toRealPath(),
                            Path.of(actualText).toRealPath(),
                            "$option from $directory"
                        )
                    } else {
                        assertEquals(
                            expectedText,
                            actualText,
                            "$option from $directory"
                        )
                    }
                }
                val absoluteExpected = runGit(directory, "rev-parse", "--absolute-git-dir")
                val absoluteActual = runKg(directory, "rev-parse", "--absolute-git-dir")
                assertEquals(absoluteExpected.exitCode, absoluteActual.exitCode)
                assertEquals(
                    Path.of(absoluteExpected.stdoutText().trim()).toRealPath(),
                    Path.of(absoluteActual.stdoutText().trim()).toRealPath()
                )
            }

            // The linked worktree's common directory is outside its own work
            // tree, so Git reports it as an absolute path; the main worktree
            // reports relative paths when its common directory is inside it.
            val linkedCommon = runGit(linked, "rev-parse", "--git-common-dir").stdoutText().trim()
            val linkedCommonKg = runKg(linked, "rev-parse", "--git-common-dir")
                .stdoutText()
                .trim()
            val linkedCommonNestedKg = runKg(linkedNested, "rev-parse", "--git-common-dir")
                .stdoutText()
                .trim()
            assertEquals(
                Path.of(linkedCommon).toRealPath(),
                Path.of(linkedCommonKg).toRealPath()
            )
            assertEquals(
                Path.of(linkedCommon).toRealPath(),
                Path.of(linkedCommonNestedKg).toRealPath()
            )
            assertTrue(Path.of(linkedCommonKg).isAbsolute, linkedCommonKg)
            assertTrue(Path.of(linkedCommonNestedKg).isAbsolute, linkedCommonNestedKg)

            val bare = root.resolve("bare.git")
            gitOk(root, "init", "-q", "--bare", bare.toString())
            for (option in options + listOf("--absolute-git-dir")) {
                val expected = runGit(bare, "rev-parse", option)
                val actual = runKg(bare, "rev-parse", option)
                assertEquals(expected.exitCode, actual.exitCode, "$option in bare")
                if (option == "--absolute-git-dir") {
                    assertEquals(
                        Path.of(expected.stdoutText().trim()).toRealPath(),
                        Path.of(actual.stdoutText().trim()).toRealPath()
                    )
                } else {
                    assertEquals(expected.stdoutText(), actual.stdoutText(), "$option in bare")
                }
            }
        }
    }

    @Test
    fun verifyPackUsesRepositoryLimitsFromConfig() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            for (round in 1..3) {
                Files.writeString(
                    repo.resolve("large.txt"),
                    buildString { repeat(200) { append("line ").append(round).append(' ').append(it).append('\n') } }
                )
                gitOk(repo, "add", "-A")
                gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "round $round")
            }
            gitOk(repo, "gc", "--aggressive", "--prune=now")
            val index = Files.list(repo.resolve(".git/objects/pack")).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".idx") }.findFirst().get()
            }

            kgOk(repo, "verify-pack", "-s", index.toString())
            assertEquals(0, runGit(repo, "verify-pack", "-s", index.toString()).exitCode)

            gitOk(repo, "config", "kgit.maxIndexSizeBytes", "16")
            val limited = runKg(repo, "verify-pack", "-s", index.toString())
            assertEquals(1, limited.exitCode, limited.stderr)
            assertTrue("error:" in limited.stderr, limited.stderr)

            gitOk(repo, "config", "--unset", "kgit.maxIndexSizeBytes")
            gitOk(repo, "config", "kgit.maxObjectSizeBytes", "1")
            val objectLimited = runKg(repo, "verify-pack", "-s", index.toString())
            assertEquals(1, objectLimited.exitCode, objectLimited.stderr)
            assertTrue("error:" in objectLimited.stderr, objectLimited.stderr)
        }
    }

    @Test
    fun tagAndBranchUsageExitCodesMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            val cases = listOf(
                listOf("tag", "-d"),
                listOf("tag", "-d", "-l"),
                listOf("tag", "-m"),
                listOf("branch", "-d"),
                listOf("branch", "-m")
            )
            for (arguments in cases) {
                val expected = runGit(repo, *arguments.toTypedArray())
                val actual = runKg(repo, *arguments.toTypedArray())
                assertEquals(
                    expected.exitCode,
                    actual.exitCode,
                    "kgit ${arguments.joinToString(" ")}: ${actual.stderr}"
                )
            }
        }
    }
}
