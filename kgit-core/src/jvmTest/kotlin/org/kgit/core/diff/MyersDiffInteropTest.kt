package org.kgit.core.diff

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.Repository
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Compares kGit's Myers script (including Git's `xdl_change_compact`) with the
 * real `git diff` CLI.
 */
class MyersDiffInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    @Test
    fun representativeHunksMatchGitWithAndWithoutIndentHeuristic() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            val repository = JvmRepository.open(root)
            val cases = listOf(
                // The regression from the bug report: a repeated line creates
                // two equivalent insertion slots.
                "a\nb\n" to "b\na\nb\nb\n",
                // Blank lines around a shiftable group exercise the indent
                // heuristic in opposite directions.
                "a\n\nb\nc\n" to "a\nb\n\nc\n",
                "a\nb\n\nc\n" to "a\n\nb\nc\n",
                "if (x) {\n    one();\n}\n" to "one();\nif (x) {\n}\n",
                "one();\nif (x) {\n}\n" to "if (x) {\n    one();\n}\n",
                "x\na\nb\na\nb\ny\n" to "x\na\nb\nb\na\ny\n",
                "a\na\na\nb\n" to "a\na\nb\na\n",
                // Git's own indent-heuristic fixture: the preferred split
                // differs from the fully compacted one around a blank line.
                "1\n2\na\n\nb\n3\n4\n" to "1\n2\na\n\nb\na\n\nb\n3\n4\n",
                "1\n2\n/* function */\nfoo() {\n    foo\n}\n\n3\n4\n" to
                    "1\n2\n/* function */\nbar() {\n    foo\n}\n\n" +
                    "/* function */\nfoo() {\n    foo\n}\n\n3\n4\n",
                // Empty sides and replacements are part of the same code path.
                "" to "a\nb\n",
                "a\nb\n" to "",
                "a\nb\n" to "b\na\n",
                "same\n" to "same\n"
            )
            for ((oldText, newText) in cases) {
                assertDiffMatchesGit(root, repository, oldText, newText)
            }
        }
    }

    @Test
    fun randomRepeatedLineMatricesMatchGitDiff() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            val repository = JvmRepository.open(root)
            val random = Random(0x6b476974)
            val alphabet = listOf(
                "", "a", "b", "c", "d", "  x", "\tx", "}", "{", "foo", "bar", "    y"
            )
            repeat(200) { caseIndex ->
                val oldLines = List(random.nextInt(0, 15)) {
                    alphabet[random.nextInt(alphabet.size)]
                }
                val newLines = List(random.nextInt(0, 15)) {
                    alphabet[random.nextInt(alphabet.size)]
                }
                val oldText = linesToText(oldLines)
                val newText = linesToText(newLines)
                assertDiffMatchesGit(
                    root,
                    repository,
                    oldText,
                    newText,
                    caseLabel = "case $caseIndex: ${oldLines} -> ${newLines}"
                )
            }
        }
    }

    private fun linesToText(lines: List<String>): String =
        if (lines.isEmpty()) "" else lines.joinToString("") { "$it\n" }

    private fun assertDiffMatchesGit(
        root: Path,
        repository: Repository,
        oldText: String,
        newText: String,
        caseLabel: String = "$oldText -> $newText"
    ) {
        write(root, FILE_NAME, oldText)
        git(root, "add", "--", FILE_NAME)
        write(root, FILE_NAME, newText)

        val entries = DiffService(repository).indexToWorktree()
        val expected = runGit(
            root,
            "diff", "--no-color", "--no-ext-diff", "--no-textconv", "--", FILE_NAME
        )
        assertEquals(0, expected.exitCode, expected.stderr)

        val actual = UnifiedDiffFormatter().format(entries)
        assertContentEquals(expected.stdout, actual, "$caseLabel\n${actual.decodeToString()}")

        val expectedNoIndent = runGit(
            root,
            "diff", "--no-color", "--no-ext-diff", "--no-textconv",
            "--no-indent-heuristic", "--", FILE_NAME
        )
        assertEquals(0, expectedNoIndent.exitCode, expectedNoIndent.stderr)
        val actualNoIndent = UnifiedDiffFormatter(
            UnifiedDiffOptions(indentHeuristic = false)
        ).format(entries)
        assertContentEquals(
            expectedNoIndent.stdout,
            actualNoIndent,
            "$caseLabel (no indent heuristic)\n${actualNoIndent.decodeToString()}"
        )
    }

    private fun initRepository(directory: Path) {
        Files.createDirectories(directory)
        git(directory, "init", "-q", "-b", "main")
        git(directory, "config", "user.name", "Alice")
        git(directory, "config", "user.email", "alice@example.com")
    }

    private fun write(directory: Path, name: String, text: String) {
        val file = directory.resolve(name)
        file.parent?.let { Files.createDirectories(it) }
        Files.writeString(file, text)
    }

    private fun git(directory: Path, vararg args: String) {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
    }

    private fun runGit(directory: Path, vararg args: String): GitResult {
        val builder = ProcessBuilder(
            listOf(
                "git", "-c", "core.autocrlf=false", "-c", "color.ui=false"
            ) + args
        )
        builder.directory(directory.toFile())
        builder.environment().apply {
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            put("GIT_CONFIG_SYSTEM", "/dev/null")
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_ATTR_NOSYSTEM", "1")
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
        val directory = Files.createTempDirectory("kgit-myers-interop-")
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
        const val FILE_NAME = "f.txt"
    }
}
