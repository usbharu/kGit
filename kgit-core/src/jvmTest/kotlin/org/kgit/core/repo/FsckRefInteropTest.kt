package org.kgit.core.repo

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@MutationTest
class FsckRefInteropTest {
    @Test
    fun fsckReportsDanglingSymbolicRefsLikeGit() {
        requireGit()
        withTempDirectory { workTree ->
            val repository = runUnderTest { JvmRepository.init(workTree) }
            runUnderTest {
                repository.refDatabase.link("refs/heads/dangling", "refs/heads/missing")
                repository.refDatabase.link("refs/heads/chain", "refs/heads/dangling")
            }

            val result = runUnderTest { FsckService(repository).check(FsckOptions()) }
            val gitRun = runGit(workTree, "fsck", "--strict", "--no-progress")
            val gitOutput = gitRun.stdout + gitRun.stderr
            val zero = ObjectId.ZERO.name()
            val expectedLines = listOf(
                "error: refs/heads/chain: invalid sha1 pointer $zero",
                "error: refs/heads/dangling: invalid sha1 pointer $zero"
            )
            for (expected in expectedLines) {
                assertTrue(
                    expected in result.stderr,
                    "kGit stderr:\n${result.stderr.joinToString("\n")}"
                )
                assertTrue(
                    gitOutput.lineSequence().any { it == expected },
                    "git output:\n$gitOutput"
                )
            }
            assertEquals(2, gitRun.exitCode, gitOutput)
            assertEquals(gitRun.exitCode, result.exitCode)
            assertTrue(
                result.stderr.none { it.startsWith("error: HEAD:") },
                "unborn HEAD must stay allowed: ${result.stderr.joinToString("\n")}"
            )
        }
    }

    @Test
    fun fsckTreatsSymbolicChainsPastGitsDepthAsDanglingLikeGit() {
        requireGit()
        withTempDirectory { workTree ->
            val repository = runUnderTest { JvmRepository.init(workTree) }
            val objects = repository.objectDatabase
            val commitId = runUnderTest {
                val blob = objects.insert(ObjectType.BLOB, "x\n".encodeToByteArray())
                val tree = objects.insert(
                    ObjectType.TREE,
                    "100644 a.txt".encodeToByteArray() +
                        byteArrayOf(0) +
                        blob.toByteArray()
                )
                val identity = "Alice <alice@example.com> 1700000000 +0000"
                objects.insert(
                    ObjectType.COMMIT,
                    (
                        "tree ${tree.name()}\n" +
                            "author $identity\n" +
                            "committer $identity\n\nmessage\n"
                        ).encodeToByteArray()
                )
            }
            // Five symbolic refs r0 -> r1 -> r2 -> r3 -> r4 -> r5 (direct).
            for (index in 0 until 4) {
                runUnderTest {
                    repository.refDatabase.link(
                        "refs/heads/r$index",
                        "refs/heads/r${index + 1}"
                    )
                }
            }
            runUnderTest {
                repository.refDatabase.link("refs/heads/r4", "refs/heads/r5")
                repository.refDatabase.update("refs/heads/r5", commitId)
            }

            val result = runUnderTest { FsckService(repository).check(FsckOptions()) }
            val zero = ObjectId.ZERO.name()
            val expected = "error: refs/heads/r0: invalid sha1 pointer $zero"
            assertTrue(
                expected in result.stderr,
                "kGit stderr:\n${result.stderr.joinToString("\n")}"
            )
            val gitRun = runGit(workTree, "fsck", "--strict", "--no-progress")
            val gitOutput = gitRun.stdout + gitRun.stderr
            assertTrue(
                gitOutput.lineSequence().any { it == expected },
                "git output:\n$gitOutput"
            )
            assertTrue(
                result.stderr.none { it.startsWith("error: refs/heads/r1:") },
                "r1 is four hops from a direct ref and must resolve: " +
                    result.stderr.joinToString("\n")
            )
            assertEquals(2, gitRun.exitCode, gitOutput)
            assertEquals(gitRun.exitCode, result.exitCode)
        }
    }

    private data class GitRun(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    private fun runGit(directory: Path, vararg args: String): GitRun {
        val builder = ProcessBuilder(listOf("git") + args)
        builder.directory(directory.toFile())
        builder.environment().apply {
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", emptyGlobalConfig.toString())
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
            remove("GIT_DIR")
            remove("GIT_WORK_TREE")
            remove("GIT_INDEX_FILE")
            remove("GIT_OBJECT_DIRECTORY")
            remove("GIT_ALTERNATE_OBJECT_DIRECTORIES")
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes().decodeToString()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitRun(process.waitFor(), stdout, stderr)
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
        val directory = Files.createTempDirectory("kgit-fsck-ref-").toRealPath()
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
        val emptyGlobalConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
            Files.writeString(it, "")
            it.toFile().deleteOnExit()
        }
    }
}
