package org.kgit.core.revwalk

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.repo.JvmRepository
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Compares best common ancestors with `git merge-base --all`. */
class MergeBaseInteropTest {
    @Test
    fun crissCrossMergeBasesMatchGitMergeBaseAll() {
        requireGit()
        withTempDirectory { root ->
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            write(root, "f.txt", "root\n")
            git(root, "add", "f.txt")
            gitCommit(root, 1700000000, "root")

            git(root, "checkout", "-q", "-b", "left")
            write(root, "left.txt", "left\n")
            git(root, "add", "left.txt")
            gitCommit(root, 1700000100, "left")
            val left = git(root, "rev-parse", "HEAD").trim()

            git(root, "checkout", "-q", "main")
            git(root, "checkout", "-q", "-b", "right")
            write(root, "right.txt", "right\n")
            git(root, "add", "right.txt")
            gitCommit(root, 1700000200, "right")
            val right = git(root, "rev-parse", "HEAD").trim()

            git(root, "checkout", "-q", "left")
            gitMerge(root, 1700000300, "right", "left merge")
            val firstMerge = git(root, "rev-parse", "HEAD").trim()

            git(root, "checkout", "-q", "right")
            gitMerge(root, 1700000400, left, "right merge")
            val secondMerge = git(root, "rev-parse", "HEAD").trim()

            val expected = git(root, "merge-base", "--all", firstMerge, secondMerge)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
            assertEquals(setOf(left, right), expected)

            val repository = JvmRepository.open(root)
            val actual = MergeBase.findBest(
                repository,
                ObjectId.fromString(firstMerge),
                ObjectId.fromString(secondMerge)
            ).map { it.name() }

            assertEquals(expected, actual.toSet())
            assertEquals(listOf(right, left), actual)

            assertEquals(
                listOf(
                    git(root, "merge-base", "--all", left, firstMerge).trim()
                ),
                MergeBase.findBest(
                    repository,
                    ObjectId.fromString(left),
                    ObjectId.fromString(firstMerge)
                ).map { it.name() }
            )
            assertTrue(
                MergeBase.isAncestor(
                    repository,
                    ObjectId.fromString(left),
                    ObjectId.fromString(firstMerge)
                )
            )
            assertEquals(
                1,
                MergeBase.distance(
                    repository,
                    ObjectId.fromString(left),
                    ObjectId.fromString(firstMerge)
                )
            )
        }
    }

    private fun gitMerge(root: Path, epoch: Long, revision: String, message: String) {
        val environment = mapOf(
            "GIT_AUTHOR_DATE" to "@$epoch +0000",
            "GIT_COMMITTER_DATE" to "@$epoch +0000"
        )
        val result = runGit(
            root,
            "merge", "--no-ff", "-q", "-m", message, revision,
            environment = environment
        )
        check(result.exitCode == 0) { result.stderr }
    }

    private fun gitCommit(root: Path, epoch: Long, message: String) {
        val environment = mapOf(
            "GIT_AUTHOR_DATE" to "@$epoch +0000",
            "GIT_COMMITTER_DATE" to "@$epoch +0000"
        )
        val result = runGit(
            root,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", message,
            environment = environment
        )
        check(result.exitCode == 0) { result.stderr }
    }

    private fun write(root: Path, name: String, contents: String) {
        Files.writeString(root.resolve(name), contents)
    }

    private fun git(root: Path, vararg args: String): String {
        val result = runGit(root, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String) {
        fun stdoutText(): String = stdout.decodeToString()
    }

    private fun runGit(
        root: Path,
        vararg args: String,
        environment: Map<String, String> = emptyMap()
    ): GitResult {
        val builder = ProcessBuilder(listOf("git") + args)
        builder.directory(root.toFile())
        builder.environment().apply {
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", emptyGlobalConfig.toString())
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
            remove("GIT_DIR")
            remove("GIT_WORK_TREE")
            remove("GIT_INDEX_FILE")
            putAll(environment)
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun requireGit() {
        val available = try {
            val process = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor() == 0
        } catch (_: Exception) {
            false
        }
        assumeTrue(available, "git CLI is not available")
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-merge-base-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private companion object {
        val emptyGlobalConfig: Path =
            Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
                Files.writeString(it, "")
                it.toFile().deleteOnExit()
            }
    }
}
