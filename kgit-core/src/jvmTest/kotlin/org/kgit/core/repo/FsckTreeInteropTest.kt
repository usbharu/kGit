package org.kgit.core.repo

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.ByteArrayBuilder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@MutationTest
class FsckTreeInteropTest {
    @Test
    fun fsckReportsUnsortedAndZeroPaddedTreesLikeGit() {
        requireGit()
        withTempDirectory { root ->
            val unsorted = checkTree(
                root.resolve("unsorted"),
                zeroPadded = false,
                expectedMessage = "treeNotSorted: not properly sorted"
            )
            assertTrue(unsorted.contains("error in tree "))
            val zeroPadded = checkTree(
                root.resolve("zero"),
                zeroPadded = true,
                expectedMessage = "zeroPaddedFilemode: contains zero-padded file modes"
            )
            assertTrue(zeroPadded.contains("error in tree "))
        }
    }

    private fun checkTree(
        workTree: Path,
        zeroPadded: Boolean,
        expectedMessage: String
    ): String {
        Files.createDirectories(workTree)
        val repository = runUnderTest { JvmRepository.init(workTree) }
        val blobId = runUnderTest {
            repository.objectDatabase.insert(ObjectType.BLOB, "x\n".encodeToByteArray())
        }
        val payload = ByteArrayBuilder().apply {
            if (zeroPadded) {
                writeAscii("0100644 a.txt")
                writeByte(0)
                write(blobId.toByteArray())
                writeAscii("040000 dir")
                writeByte(0)
                write(EMPTY_TREE_ID.toByteArray())
            } else {
                // Deliberately reversed: z.txt before a.txt.
                writeAscii("100644 z.txt")
                writeByte(0)
                write(blobId.toByteArray())
                writeAscii("100644 a.txt")
                writeByte(0)
                write(blobId.toByteArray())
            }
        }.toByteArray()
        val treeId = runUnderTest {
            repository.objectDatabase.insert(ObjectType.TREE, payload)
        }

        val result = runUnderTest { FsckService(repository).check(FsckOptions()) }
        val expectedLine = "error in tree ${treeId.name()}: $expectedMessage"
        assertTrue(
            result.stderr.any { it == expectedLine },
            "kGit stderr:\n${result.stderr.joinToString("\n")}"
        )
        assertEquals(1, result.exitCode, "kGit fsck exit code")

        val gitRun = runGit(workTree, "fsck", "--strict", "--no-progress")
        val gitOutput = gitRun.stdout + gitRun.stderr
        assertTrue(
            gitOutput.lineSequence().any { it == expectedLine },
            "git output:\n$gitOutput"
        )
        assertEquals(result.exitCode, gitRun.exitCode, "exit codes must match Git")
        return gitOutput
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
        val directory = Files.createTempDirectory("kgit-fsck-tree-").toRealPath()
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
        val EMPTY_TREE_ID: ObjectId =
            ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904")

        val emptyGlobalConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
            Files.writeString(it, "")
            it.toFile().deleteOnExit()
        }
    }
}
