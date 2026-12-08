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
 * Stage 4A interoperability: after `git gc` removes every loose object, kGit's
 * commands must read the repository through pack files and agree with Git.
 */
@MutationTest
class CliStage4AInteropTest {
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

    private fun kgOk(repo: Path, vararg args: String): CliResult {
        val result = kg(repo, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }

    private fun gitRun(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = fixedEnv)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = gitRun(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun createPackedRepository(repo: Path): String {
        initGitRepository(repo)
        Files.writeString(repo.resolve("large.txt"), largeText(0))
        Files.createDirectories(repo.resolve("dir"))
        Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
        Files.writeString(repo.resolve("run.sh"), "#!/bin/sh\nexit 0\n")
        repo.resolve("run.sh").toFile().setExecutable(true)
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        for (round in 1..12) {
            Files.writeString(repo.resolve("large.txt"), largeText(round))
            Files.writeString(repo.resolve("round-$round.txt"), "round $round\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "round $round")
        }
        gitOk(repo, "tag", "-a", "v1", "-m", "release")
        val head = gitOk(repo, "rev-parse", "HEAD").trim()
        gitOk(repo, "gc", "--aggressive", "--prune=now")
        assertNoLooseObjects(repo)
        return head
    }

    @Test
    fun catFileLogStatusLsFilesDiffAndRevParseAgreeAfterGc() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            val head = createPackedRepository(repo)
            assertTrue(packIndexes(repo) > 0, "expected a pack after git gc")

            val objects = listOf(
                head,
                gitOk(repo, "rev-parse", "HEAD^{tree}").trim(),
                gitOk(repo, "rev-parse", "HEAD:large.txt").trim(),
                gitOk(repo, "rev-parse", "HEAD:dir/nested.txt").trim(),
                gitOk(repo, "rev-parse", "v1").trim()
            )
            for (id in objects) {
                for (mode in listOf("-t", "-s", "-p")) {
                    val git = gitRun(repo, "cat-file", mode, id)
                    val kgit = kg(repo, "cat-file", mode, id)
                    assertEquals(0, git.exitCode, git.stderr)
                    assertEquals(0, kgit.exitCode, kgit.stderr)
                    assertContentEquals(git.stdout, kgit.stdout, "cat-file $mode $id")
                }
            }

            assertEquals(
                gitOk(repo, "log", "--oneline"),
                kgOk(repo, "log", "--oneline").stdoutText()
            )
            assertEquals("", gitOk(repo, "status", "--porcelain"))
            assertEquals("", kgOk(repo, "status", "--porcelain").stdoutText())
            assertEquals(
                gitOk(repo, "ls-files", "-s"),
                kgOk(repo, "ls-files", "-s").stdoutText()
            )

            Files.writeString(repo.resolve("large.txt"), largeText(99))
            val gitDiff = gitRun(repo, "diff", "--no-color")
            val kgitDiff = kgOk(repo, "diff")
            assertEquals(0, gitDiff.exitCode, gitDiff.stderr)
            assertContentEquals(gitDiff.stdout, kgitDiff.stdout, kgitDiff.stderr)
            assertTrue(kgitDiff.stdout.isNotEmpty(), "expected a non-empty diff from packed blobs")

            for (id in listOf(head, objects[1], objects[2])) {
                val abbreviation = id.substring(0, 7)
                assertEquals(
                    gitOk(repo, "rev-parse", "--verify", abbreviation).trim(),
                    kgOk(repo, "rev-parse", "--verify", abbreviation).stdoutText().trim()
                )
            }
        }
    }

    @Test
    fun checkoutResetHardAndMergeOperateOnPackedHistory() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("base.txt"), "base\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
            val initial = gitOk(repo, "rev-parse", "HEAD").trim()

            gitOk(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("side.txt"), "side\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side one")
            val sideTip = gitOk(repo, "rev-parse", "HEAD").trim()

            gitOk(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("main.txt"), "main\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main one")
            val mainTip = gitOk(repo, "rev-parse", "HEAD").trim()

            gitOk(repo, "gc", "--aggressive", "--prune=now")
            assertNoLooseObjects(repo)

            val checkout = kgOk(repo, "checkout", "side")
            assertTrue(checkout.stderr.contains("Switched to branch 'side'"), checkout.stderr)
            assertEquals(sideTip, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals("side\n", Files.readString(repo.resolve("side.txt")))
            assertEquals("", gitOk(repo, "status", "--porcelain"))

            kgOk(repo, "checkout", "main")
            assertFalse(Files.exists(repo.resolve("side.txt")))
            assertEquals(mainTip, gitOk(repo, "rev-parse", "HEAD").trim())

            kgOk(repo, "reset", "--hard", initial)
            assertEquals(initial, gitOk(repo, "rev-parse", "HEAD").trim())
            assertFalse(Files.exists(repo.resolve("main.txt")))
            assertEquals("", gitOk(repo, "status", "--porcelain"))

            kgOk(repo, "reset", "--hard", mainTip)
            assertEquals(mainTip, gitOk(repo, "rev-parse", "HEAD").trim())
            assertEquals("main\n", Files.readString(repo.resolve("main.txt")))

            val merge = kgOk(repo, "merge", "side")
            assertTrue(merge.stdoutText().isNotEmpty() || merge.stderr.isNotEmpty())
            val mergeHead = gitOk(repo, "rev-parse", "HEAD").trim()
            val parents = gitOk(repo, "log", "-1", "--format=%P").trim().split(" ")
            assertEquals(listOf(mainTip, sideTip), parents)
            assertEquals("side\n", Files.readString(repo.resolve("side.txt")))
            assertEquals("main\n", Files.readString(repo.resolve("main.txt")))
            assertEquals("", gitOk(repo, "status", "--porcelain"))
            assertEquals("", kgOk(repo, "status", "--porcelain").stdoutText())
            assertEquals(0, gitRun(repo, "fsck", "--strict", "--no-dangling").exitCode)
            assertEquals(
                gitOk(repo, "log", "--oneline"),
                kgOk(repo, "log", "--oneline").stdoutText()
            )
            assertEquals(
                mergeHead,
                kgOk(repo, "rev-parse", "HEAD").stdoutText().trim()
            )
        }
    }

    private fun largeText(round: Int): String = buildString {
        repeat(300) { line ->
            if (line == round * 11 % 300) {
                append("line ").append(line).append(": changed in round ").append(round).append('\n')
            } else {
                append("line ").append(line).append(": packed content\n")
            }
        }
    }

    private fun packIndexes(repo: Path): Long =
        Files.list(repo.resolve(".git/objects/pack")).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".idx") }.count()
        }

    private fun assertNoLooseObjects(repo: Path) {
        val objects = repo.resolve(".git/objects")
        val loose = Files.walk(objects).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .filter { path ->
                    val relative = objects.relativize(path).toString().replace('\\', '/')
                    relative.length == 41 && relative[2] == '/' &&
                        relative.substring(0, 2).all { it in '0'..'9' || it in 'a'..'f' }
                }
                .count()
        }
        assertEquals(0L, loose, "expected only packs to remain after git gc")
    }
}
