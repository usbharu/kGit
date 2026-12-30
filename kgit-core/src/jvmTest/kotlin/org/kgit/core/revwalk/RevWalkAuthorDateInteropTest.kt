package org.kgit.core.revwalk

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.repo.JvmRepository
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals

/** Compares [RevSort.AUTHOR_DATE_DESC] with `git rev-list --author-date-order`. */
class RevWalkAuthorDateInteropTest {
    @Test
    fun authorDateOrderMatchesGitRevListAndReverse() {
        requireGit()
        withTempDirectory { root ->
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")

            Files.writeString(root.resolve("f.txt"), "base\n")
            git(root, "add", "f.txt")
            commit(root, authorEpoch = 100, committerEpoch = 100, message = "base")

            git(root, "checkout", "-q", "-b", "left")
            Files.writeString(root.resolve("left.txt"), "left\n")
            git(root, "add", "left.txt")
            commit(root, authorEpoch = 300, committerEpoch = 100, message = "left")

            git(root, "checkout", "-q", "main")
            Files.writeString(root.resolve("right.txt"), "right\n")
            git(root, "add", "right.txt")
            commit(root, authorEpoch = 200, committerEpoch = 300, message = "right")

            val merge = runGit(root, "merge", "--no-ff", "-q", "-m", "merge", "left") {
                mapOf(
                    "GIT_AUTHOR_DATE" to "@400 +0000",
                    "GIT_COMMITTER_DATE" to "@400 +0000"
                )
            }
            check(merge.exitCode == 0) { merge.stderr }
            check(
                git(root, "rev-parse", "--verify", "HEAD:left.txt").trim().isNotEmpty()
            )

            val expected = ids(git(root, "rev-list", "--author-date-order", "HEAD"))
            assertEquals(4, expected.size)
            val expectedReverse = ids(
                git(root, "rev-list", "--author-date-order", "--reverse", "HEAD")
            )

            val repository = JvmRepository.open(root)
            val head = repository.refDatabase.resolve("HEAD")
            checkNotNull(head)
            val walk = RevWalk(repository)
            walk.markStart(head)
            walk.sort(RevSort.AUTHOR_DATE_DESC)
            val actual = ArrayList<String>()
            while (true) {
                val commit = walk.next() ?: break
                actual.add(commit.id.name())
            }
            assertEquals(expected, actual)

            val reversed = RevWalk(repository)
            reversed.markStart(head)
            reversed.sort(RevSort.AUTHOR_DATE_DESC, RevSort.REVERSE)
            val actualReverse = ArrayList<String>()
            while (true) {
                val commit = reversed.next() ?: break
                actualReverse.add(commit.id.name())
            }
            assertEquals(expectedReverse, actualReverse)
        }
    }

    @Test
    fun authorDateOrderDefersAncestorStartsUntilAfterTheirDescendants() {
        requireGit()
        withTempDirectory { root ->
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")

            Files.writeString(root.resolve("f.txt"), "parent\n")
            git(root, "add", "f.txt")
            commit(root, authorEpoch = 300, committerEpoch = 100, message = "parent")
            val parent = git(root, "rev-parse", "HEAD").trim()

            Files.writeString(root.resolve("f.txt"), "parent\nchild\n")
            git(root, "add", "f.txt")
            commit(root, authorEpoch = 200, committerEpoch = 200, message = "child")
            val child = git(root, "rev-parse", "HEAD").trim()

            val expectedParentFirst = ids(
                git(root, "rev-list", "--author-date-order", parent, child)
            )
            val expectedChildFirst = ids(
                git(root, "rev-list", "--author-date-order", child, parent)
            )
            assertEquals(listOf(child, parent), expectedParentFirst)
            assertEquals(expectedParentFirst, expectedChildFirst)

            val repository = JvmRepository.open(root)
            for ((startOrder, expected) in listOf(
                listOf(parent, child) to expectedParentFirst,
                listOf(child, parent) to expectedChildFirst
            )) {
                val walk = RevWalk(repository)
                for (id in startOrder) walk.markStart(org.kgit.core.ObjectId.fromHexOrNull(id)!!)
                walk.sort(RevSort.AUTHOR_DATE_DESC)
                val actual = ArrayList<String>()
                while (true) {
                    val commit = walk.next() ?: break
                    actual.add(commit.id.name())
                }
                assertEquals(expected, actual, "start order $startOrder")
            }
        }
    }

    private fun ids(output: String): List<String> =
        output.lines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun commit(
        root: Path,
        authorEpoch: Long,
        committerEpoch: Long,
        message: String
    ) {
        val result = runGit(
            root,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", message
        ) {
            mapOf(
                "GIT_AUTHOR_DATE" to "@$authorEpoch +0000",
                "GIT_COMMITTER_DATE" to "@$committerEpoch +0000"
            )
        }
        check(result.exitCode == 0) { result.stderr }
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
        environment: (() -> Map<String, String>)? = null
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
            environment?.invoke()?.let { putAll(it) }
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
        val directory = Files.createTempDirectory("kgit-author-date-")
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
