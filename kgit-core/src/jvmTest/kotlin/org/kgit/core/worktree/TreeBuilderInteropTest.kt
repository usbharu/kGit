package org.kgit.core.worktree

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.fs.NioFileStore
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.repo.JvmRepository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@MutationTest
class TreeBuilderInteropTest {
    @Test
    fun treeIdsAndFlattenedEntriesMatchGitWriteTree() {
        requireGit()
        withTempDirectory { root ->
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")

            Files.writeString(root.resolve("a.txt"), "a\n")
            Files.createDirectories(root.resolve("dir/sub"))
            Files.writeString(root.resolve("dir/b.txt"), "b\n")
            Files.writeString(root.resolve("dir/sub/c.txt"), "c\n")
            Files.writeString(root.resolve("日本語.txt"), "unicode\n")
            val executable = root.resolve("run.sh")
            Files.writeString(executable, "#!/bin/sh\n")
            assertTrue(executable.toFile().setExecutable(true))

            git(root, "add", "-A")
            val expectedTree = git(root, "write-tree").trim()

            val repository = JvmRepository.open(root)
            val actualTree = runUnderTest {
                TreeBuilder(repository.objectDatabase)
                    .writeTree(repository.indexFile.read())
            }
            assertEquals(expectedTree, actualTree.name())

            val expectedEntries = git(
                root, "-c", "core.quotepath=false", "ls-tree", "-r", expectedTree
            )
                .lineSequence()
                .filter { it.isNotEmpty() }
                .associate { line ->
                    val (meta, path) = line.split('\t', limit = 2)
                    val parts = meta.split(' ')
                    path to (parts[0] to parts[2])
                }
            val actualEntries = runUnderTest {
                TreeFlattener(repository.objectDatabase).flatten(actualTree)
            }
                .associate { item ->
                    item.path to (
                        item.mode.toString().padStart(6, '0') to item.id.name()
                        )
                }
            assertEquals(expectedEntries, actualEntries)
        }
    }

    @Test
    fun unmergedIndexStagesAreRejectedBeforeWritingAnything() {
        requireGit()
        withTempDirectory { root ->
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            val blob1 = hashBlob(root, "one\n")
            val blob2 = hashBlob(root, "two\n")
            val blob3 = hashBlob(root, "three\n")
            val indexInfo = buildString {
                append("100644 $blob1 1\tconflict.txt\n")
                append("100644 $blob2 2\tconflict.txt\n")
                append("100644 $blob3 3\tconflict.txt\n")
            }
            runGit(root, "update-index", "--index-info", input = indexInfo.encodeToByteArray())

            val repository = JvmRepository.open(root)
            val failure = assertFailsWith<UnmergedIndexException> {
                runUnderTest {
                    TreeBuilder(repository.objectDatabase).writeTree(repository.indexFile.read())
                }
            }
            assertEquals(listOf("conflict.txt"), failure.paths)
        }
    }

    private fun hashBlob(root: Path, content: String): String =
        runGit(root, "hash-object", "-w", "--stdin", input = content.encodeToByteArray())
            .stdoutText().trim()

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

    private data class Result(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String
    ) {
        fun stdoutText(): String = stdout.decodeToString()
    }

    private fun git(root: Path, vararg args: String): String {
        val result = runGit(root, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed: ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun runGit(
        root: Path,
        vararg args: String,
        input: ByteArray? = null
    ): Result {
        val builder = ProcessBuilder(listOf("git") + args)
        builder.directory(root.toFile())
        builder.environment().apply {
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", emptyConfig.toString())
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
        }
        val process = builder.start()
        if (input != null) {
            process.outputStream.use { it.write(input) }
        } else {
            process.outputStream.close()
        }
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        val exitCode = process.waitFor()
        return Result(exitCode, stdout, stderr)
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-tree-interop-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private companion object {
        val emptyConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
            Files.writeString(it, "")
            it.toFile().deleteOnExit()
        }
    }
}
