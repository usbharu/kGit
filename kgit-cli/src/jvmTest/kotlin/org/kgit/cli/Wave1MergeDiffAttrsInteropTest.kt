package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Interoperability coverage for the Wave 1 merge/diff/attributes fixes
 * (H-05, H-06, H-07, H-09), comparing kGit with the real git CLI.
 */
class Wave1MergeDiffAttrsInteropTest {
    private val mergeEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700001000 +0000",
        "GIT_COMMITTER_DATE" to "@1700001000 +0000"
    )

    private fun gitIn(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = mergeEnv)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = gitIn(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun kg(repo: Path, vararg args: String): CliResult =
        runKg(repo, *args, env = mergeEnv)

    private fun write(repo: Path, name: String, contents: String) {
        val target = repo.resolve(name)
        target.parent?.let { Files.createDirectories(it) }
        Files.writeString(target, contents)
    }

    private fun commit(repo: Path, message: String): String {
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }

    private fun initRepo(repo: Path) {
        Files.createDirectories(repo)
        gitOk(repo, "init", "-q", "-b", "main")
        gitOk(repo, "config", "user.name", "Alice")
        gitOk(repo, "config", "user.email", "alice@example.com")
        gitOk(repo, "config", "commit.gpgsign", "false")
    }

    private fun copyRepo(from: Path, to: Path) {
        Files.createDirectories(to)
        Files.walk(from).use { stream ->
            stream.forEach { source ->
                val relative = from.relativize(source)
                val target = to.resolve(relative)
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target)
                } else {
                    target.parent?.let { Files.createDirectories(it) }
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun withPair(build: (Path) -> Unit, block: (Path, Path) -> Unit) {
        withTempDir { root ->
            val repo = root.resolve("kgit")
            val reference = root.resolve("git")
            build(repo)
            copyRepo(repo, reference)
            block(repo, reference)
        }
    }

    private fun trackedState(repo: Path): String = buildString {
        appendLine(gitOk(repo, "rev-parse", "HEAD"))
        appendLine(gitOk(repo, "ls-files", "--stage"))
        appendLine(gitOk(repo, "status", "--porcelain"))
    }

    private fun assertNoMergeState(repo: Path) {
        for (name in listOf(
            "MERGE_HEAD",
            "MERGE_MSG",
            "MERGE_MODE",
            "AUTO_MERGE",
            "SQUASH_MSG"
        )) {
            assertFalse(
                Files.exists(repo.resolve(".git").resolve(name)),
                "$name must not be left behind"
            )
        }
    }

    private fun buildConflictingOctopus(repo: Path, branches: List<String>) {
        initRepo(repo)
        write(repo, "conflict.txt", "base\n")
        write(repo, "base.txt", "base\n")
        commit(repo, "base")
        for (branch in branches) {
            gitOk(repo, "branch", branch)
        }
        for (branch in branches) {
            gitOk(repo, "checkout", "-q", branch)
            write(repo, "conflict.txt", "from-$branch\n")
            write(repo, "$branch.txt", "$branch\n")
            commit(repo, branch)
        }
        gitOk(repo, "checkout", "-q", "main")
        write(repo, "conflict.txt", "from-main\n")
        write(repo, "main.txt", "main\n")
        commit(repo, "main")
    }

    @Test
    fun octopusConflictWithThreeOrFourHeadsLeavesNoMergeState() {
        requireGit()
        for (branches in listOf(listOf("b", "c"), listOf("b", "c", "d"))) {
            val label = "${branches.size + 1} heads"
            withPair({ buildConflictingOctopus(it, branches) }) { repo, reference ->
                val gitBefore = trackedState(reference)
                val kgitBefore = trackedState(repo)
                val conflictBefore = Files.readAllBytes(repo.resolve("conflict.txt"))
                val gitConflictBefore = Files.readAllBytes(reference.resolve("conflict.txt"))

                val gitMerge = gitIn(reference, "merge", *branches.toTypedArray())
                val kgitMerge = kg(repo, "merge", *branches.toTypedArray())

                assertEquals(2, gitMerge.exitCode, "$label git: ${gitMerge.stderr}")
                assertEquals(
                    gitMerge.exitCode,
                    kgitMerge.exitCode,
                    "$label kGit: ${kgitMerge.stderr}"
                )
                assertTrue("Merge with strategy octopus failed." in kgitMerge.stderr, kgitMerge.stderr)
                assertNoMergeState(repo)
                assertNoMergeState(reference)
                assertEquals(kgitBefore, trackedState(repo), "$label kGit index/HEAD/status")
                assertEquals(gitBefore, trackedState(reference), "$label git index/HEAD/status")
                assertContentEquals(
                    conflictBefore,
                    Files.readAllBytes(repo.resolve("conflict.txt")),
                    "$label conflict markers must not be written"
                )
                assertContentEquals(
                    gitConflictBefore,
                    Files.readAllBytes(reference.resolve("conflict.txt")),
                    "$label git conflict markers must not be written"
                )
            }
        }
    }
}
