package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interop coverage for Wave 1 CLI safety fixes: reflog expiration, worktree
 * path reporting, and update-ref transaction handling.
 */
@MutationTest
class Wave1CliSafetyInteropTest {
    private fun initBaseRepository(root: Path, directory: Path) {
        initGitRepository(directory)
        Files.writeString(directory.resolve("a.txt"), "a\n")
        git(directory, "add", "-A")
        git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
        git(directory, "branch", "side")
        git(directory, "checkout", "-q", "side")
        Files.writeString(directory.resolve("b.txt"), "b\n")
        git(directory, "add", "-A")
        git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
        git(directory, "checkout", "-q", "main")
        Files.writeString(directory.resolve("c.txt"), "c\n")
        git(directory, "add", "-A")
        git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "three")
    }

    private fun copyDirectory(source: Path, target: Path) {
        Files.walk(source).use { stream ->
            stream.forEach { path ->
                val relative = source.relativize(path)
                val destination = target.resolve(relative.toString())
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination)
                } else {
                    Files.createDirectories(destination.parent)
                    Files.copy(path, destination)
                }
            }
        }
    }

    private fun snapshotRepository(directory: Path): Map<String, String> {
        val snapshot = sortedMapOf<String, String>()
        val logs = directory.resolve(".git/logs")
        if (Files.exists(logs)) {
            Files.walk(logs).use { stream ->
                stream.filter { Files.isRegularFile(it) }.forEach { path ->
                    snapshot["logs/" + logs.relativize(path).toString()] =
                        Files.readAllBytes(path).decodeToString()
                }
            }
        }
        val refs = runGit(directory, "for-each-ref", "--format=%(refname) %(objectname)")
        assertEquals(0, refs.exitCode, refs.stderr)
        snapshot["refs"] = refs.stdoutText()
        snapshot["HEAD"] = Files.readString(directory.resolve(".git/HEAD"))
        return snapshot
    }

    @Test
    fun reflogExpireMatchesGitForTargetSelectionAndOptions() {
        requireGit()
        withTempDir { root ->
            val base = root.resolve("base")
            initBaseRepository(root, base)
            val cases = listOf(
                "no refs or all" to listOf("reflog", "expire", "--expire=now"),
                "all" to listOf("reflog", "expire", "--expire=now", "--all"),
                "short branch and space expire" to
                    listOf("reflog", "expire", "--expire", "now", "main"),
                "full ref" to
                    listOf("reflog", "expire", "--expire=now", "refs/heads/side"),
                "HEAD" to listOf("reflog", "expire", "--expire=now", "HEAD"),
                "dry run long" to
                    listOf("reflog", "expire", "--dry-run", "--expire=now", "--all"),
                "dry run short" to
                    listOf("reflog", "expire", "-n", "--expire=now", "--all"),
                "verbose dry run" to
                    listOf("reflog", "expire", "--verbose", "--dry-run", "--expire=now", "--all"),
                "all with ref" to
                    listOf("reflog", "expire", "--expire=now", "--all", "main"),
                "missing ref" to
                    listOf("reflog", "expire", "--expire=now", "nope"),
                "expire unreachable space" to
                    listOf(
                        "reflog", "expire", "--expire", "never",
                        "--expire-unreachable", "now", "main"
                    )
            )
            for ((name, arguments) in cases) {
                val gitRepo = root.resolve("git-${name.replace(' ', '-')}")
                val kgitRepo = root.resolve("kgit-${name.replace(' ', '-')}")
                copyDirectory(base, gitRepo)
                copyDirectory(base, kgitRepo)
                val expected = runGit(gitRepo, *arguments.toTypedArray())
                val actual = runKg(kgitRepo, *arguments.toTypedArray())
                assertEquals(expected.exitCode, actual.exitCode, "$name: ${actual.stderr}")
                assertEquals(expected.stdoutText(), actual.stdoutText(), name)
                assertEquals(expected.stderr, actual.stderr, name)
                assertEquals(
                    snapshotRepository(gitRepo),
                    snapshotRepository(kgitRepo),
                    "$name: resulting repository state"
                )
            }
        }
    }

    @Test
    fun updateRefStdinTransactionsMatchGit() {
        requireGit()
        withTempDir { root ->
            val base = root.resolve("base")
            initGitRepository(base)
            Files.writeString(base.resolve("a.txt"), "a\n")
            git(base, "add", "-A")
            git(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
            val first = git(base, "rev-parse", "HEAD").trim()
            git(base, "branch", "side")
            Files.writeString(base.resolve("b.txt"), "b\n")
            git(base, "add", "-A")
            git(base, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
            val second = git(base, "rev-parse", "HEAD").trim()
            val updateLine = "update refs/heads/side $second"
            val zUpdate = "update refs/heads/side\u0000$second\u0000\u0000"
            val normal = listOf("update-ref", "--stdin")
            val zero = listOf("update-ref", "--stdin", "-z")
            val scenarios = listOf(
                Triple(
                    "normal start without commit",
                    normal,
                    "start\n$updateLine\n"
                ),
                Triple(
                    "normal start commit",
                    normal,
                    "start\n$updateLine\ncommit\n"
                ),
                Triple(
                    "normal start abort",
                    normal,
                    "start\n$updateLine\nabort\n"
                ),
                Triple(
                    "normal start prepare commit",
                    normal,
                    "start\n$updateLine\nprepare\ncommit\n"
                ),
                Triple(
                    "normal start prepare without commit",
                    normal,
                    "start\n$updateLine\nprepare\n"
                ),
                Triple(
                    "z start without commit",
                    zero,
                    "start\u0000${zUpdate}"
                ),
                Triple(
                    "z start commit",
                    zero,
                    "start\u0000${zUpdate}commit\u0000"
                ),
                Triple(
                    "z start abort",
                    zero,
                    "start\u0000${zUpdate}abort\u0000"
                ),
                Triple(
                    "z start prepare commit",
                    zero,
                    "start\u0000${zUpdate}prepare\u0000commit\u0000"
                ),
                Triple(
                    "z start prepare without commit",
                    zero,
                    "start\u0000${zUpdate}prepare\u0000"
                )
            )
            for ((name, arguments, input) in scenarios) {
                val gitRepo = root.resolve("git-${name.replace(' ', '-')}")
                val kgitRepo = root.resolve("kgit-${name.replace(' ', '-')}")
                copyDirectory(base, gitRepo)
                copyDirectory(base, kgitRepo)
                val bytes = input.encodeToByteArray()
                val expected = runGit(gitRepo, *arguments.toTypedArray(), input = bytes)
                val actual = runKg(kgitRepo, *arguments.toTypedArray(), stdin = bytes)
                assertEquals(expected.exitCode, actual.exitCode, "$name: ${actual.stderr}")
                assertEquals(expected.stdoutText(), actual.stdoutText(), name)
                assertEquals(expected.stderr, actual.stderr, name)
                assertEquals(
                    snapshotRepository(gitRepo),
                    snapshotRepository(kgitRepo),
                    "$name: resulting repository state"
                )
                val side = git(kgitRepo, "rev-parse", "refs/heads/side").trim()
                if (!name.contains("without commit") && name.endsWith("commit")) {
                    assertEquals(second, side, name)
                } else {
                    assertEquals(first, side, name)
                }
            }
        }
    }

    @Test
    fun reflogExpireUpdaterefMatchesGit() {
        requireGit()
        withTempDir { root ->
            val base = root.resolve("base")
            initBaseRepository(root, base)
            val mainId = git(base, "rev-parse", "main").trim()
            val sideLog = Files.readAllLines(base.resolve(".git/logs/refs/heads/side"))
            val sideTop = sideLog.last().split(' ')[1]

            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            copyDirectory(base, gitRepo)
            copyDirectory(base, kgitRepo)
            for (repo in listOf(gitRepo, kgitRepo)) {
                // Point the branch at an unrelated commit without touching its
                // reflog, so --updateref must restore the top reflog value.
                val sideRef = repo.resolve(".git/refs/heads/side")
                Files.writeString(sideRef, "$mainId\n")
            }
            val expected = runGit(gitRepo, "reflog", "expire", "--expire=never", "--updateref", "side")
            val actual = runKg(kgitRepo, "reflog", "expire", "--expire=never", "--updateref", "side")
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(expected.stderr, actual.stderr)
            assertEquals(sideTop, git(kgitRepo, "rev-parse", "side").trim())
            assertEquals(snapshotRepository(gitRepo), snapshotRepository(kgitRepo))
        }
    }
}
