package org.kgit.core.repo

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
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
