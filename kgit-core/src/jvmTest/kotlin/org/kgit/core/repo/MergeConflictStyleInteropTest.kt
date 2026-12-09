package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.objects.PersonIdent
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

/**
 * Runs the same divergent history through `git merge` and [MergeService] and
 * compares the conflicted working tree byte-for-byte, including diff3/zdiff3
 * markers and the `AUTO_MERGE` tree Git records for them.
 */
@MutationTest
class MergeConflictStyleInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    @Test
    fun diff3MergeMatchesGitMergeCli() {
        requireGit()
        assertMergeMatchesGit(
            base = "a\nb\nc\nd\ne\n",
            ours = "a\nM1\nS2\nS3\nM4\ne\n",
            theirs = "a\nS1\nS2\nS3\nS4\ne\n",
            conflictStyle = "diff3"
        )
    }

    @Test
    fun zdiff3MergeMatchesGitMergeCli() {
        requireGit()
        assertMergeMatchesGit(
            base = "a\nb\nc\nd\n",
            ours = "a\nPREFIX\nMAIN\nSUFFIX\nc\nd\n",
            theirs = "a\nPREFIX\nSIDE\nSUFFIX\nc\nd\n",
            conflictStyle = "zdiff3"
        )
    }

    @Test
    fun diff3BaseLabelUsesCoreAbbrev() {
        requireGit()
        assertMergeMatchesGit(
            base = "a\nb\nc\nd\n",
            ours = "a\nMAIN\nc\nd\n",
            theirs = "a\nSIDE\nc\nd\n",
            conflictStyle = "diff3",
            abbrev = 12
        )
    }

    @Test
    fun addAddDiff3MergeMatchesGitMergeCli() {
        requireGit()
        assertMergeMatchesGit(
            base = null,
            ours = "MAIN\n",
            theirs = "SIDE\n",
            conflictStyle = "diff3"
        )
    }

    @Test
    fun twoWayConflictStyleRemainsByteCompatibleWithGitMergeCli() {
        requireGit()
        assertMergeMatchesGit(
            base = "a\nb\nc\n",
            ours = "a\nMAIN\nc\n",
            theirs = "a\nSIDE\nc\n",
            conflictStyle = "merge"
        )
    }

    private fun assertMergeMatchesGit(
        base: String?,
        ours: String,
        theirs: String,
        conflictStyle: String?,
        abbrev: Int? = null
    ) {
        withTempDirectory { root ->
            val source = root.resolve("source")
            createDiverged(source, base, ours, theirs, conflictStyle, abbrev)
            val gitRepository = root.resolve("git")
            source.toFile().copyRecursively(gitRepository.toFile())

            val gitMerge = runGit(gitRepository, "merge", "side")
            assertEquals(1, gitMerge.exitCode, gitMerge.stderr)
            val expectedFile = Files.readAllBytes(gitRepository.resolve(FILE_NAME))
            val expectedAutoMerge = runGit(gitRepository, "rev-parse", "AUTO_MERGE")
            assertEquals(0, expectedAutoMerge.exitCode, expectedAutoMerge.stderr)

            val repository = JvmRepository.open(source)
            val target = ObjectId.fromString(
                runGit(source, "rev-parse", "side").stdoutText().trim()
            )
            val result = runUnderTest {
                MergeService(repository).merge(
                    target = target,
                    author = IDENT,
                    committer = IDENT,
                    message = "Merge branch 'side'\n",
                    targetArg = "side",
                    targetLabel = "side"
                )
            }

            assertEquals(MergeStatus.CONFLICT, result.status)
            assertContentEquals(
                expectedFile,
                Files.readAllBytes(source.resolve(FILE_NAME)),
                Files.readString(source.resolve(FILE_NAME))
            )
            assertEquals(
                expectedAutoMerge.stdoutText().trim(),
                runGit(source, "rev-parse", "AUTO_MERGE").also {
                    assertEquals(0, it.exitCode, it.stderr)
                }.stdoutText().trim(),
                "AUTO_MERGE tree must match git merge's conflict-marker tree"
            )
        }
    }

    private fun createDiverged(
        root: Path,
        base: String?,
        ours: String,
        theirs: String,
        conflictStyle: String?,
        abbrev: Int?
    ) {
        Files.createDirectories(root)
        git(root, "init", "-q", "-b", "main")
        git(root, "config", "user.name", "Alice")
        git(root, "config", "user.email", "alice@example.com")
        git(root, "config", "core.autocrlf", "false")
        if (base == null) {
            commitAll(root, "base", allowEmpty = true)
        } else {
            Files.writeString(root.resolve(FILE_NAME), base)
            commitAll(root, "base")
        }

        git(root, "checkout", "-q", "-b", "side")
        Files.writeString(root.resolve(FILE_NAME), theirs)
        commitAll(root, "theirs")

        git(root, "checkout", "-q", "main")
        Files.writeString(root.resolve(FILE_NAME), ours)
        commitAll(root, "ours")

        if (conflictStyle != null) {
            git(root, "config", "merge.conflictStyle", conflictStyle)
        }
        if (abbrev != null) {
            git(root, "config", "core.abbrev", abbrev.toString())
        }
    }

    private fun commitAll(root: Path, message: String, allowEmpty: Boolean = false) {
        git(root, "add", "-A")
        val arguments = mutableListOf("-c", "commit.gpgsign=false", "commit", "-q")
        if (allowEmpty) arguments.add("--allow-empty")
        arguments.addAll(listOf("-m", message))
        git(root, *arguments.toTypedArray())
    }

    private fun git(directory: Path, vararg args: String) {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
    }

    private fun runGit(directory: Path, vararg args: String): GitResult {
        val builder = ProcessBuilder(listOf("git", "-c", "core.autocrlf=false") + args)
        builder.directory(directory.toFile())
        builder.environment().apply {
            remove("GIT_DIR")
            remove("GIT_WORK_TREE")
            remove("GIT_INDEX_FILE")
            remove("GIT_OBJECT_DIRECTORY")
            remove("GIT_ALTERNATE_OBJECT_DIRECTORIES")
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            put("GIT_CONFIG_SYSTEM", "/dev/null")
            put("GIT_ATTR_NOSYSTEM", "1")
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun GitResult.stdoutText(): String = stdout.decodeToString()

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
        val directory = Files.createTempDirectory("kgit-merge-style-")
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
        val IDENT = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 0)
    }
}
