package org.kgit.core.worktree

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.repo.JvmRepository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Compares kGit with the Git CLI on a real case-insensitive filesystem.
 *
 * These tests are skipped on case-sensitive volumes: the interesting failure
 * mode (one directory entry serving several spellings) cannot be reproduced
 * there.
 */
@MutationTest
class CaseInsensitiveInteropTest {
    @Test
    fun directoryPathspecMatchesDifferentCaseOnDisk() {
        requireGit()
        withTempDirectory { root ->
            assumeTrue(isCaseInsensitive(root), "requires a case-insensitive filesystem")
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            Files.createDirectories(root.resolve("Dir"))
            Files.writeString(root.resolve("Dir/file"), "one\n")

            // Git records the pathspec prefix spelling (`dir/file`) rather
            // than the on-disk spelling (`Dir/file`).
            val repository = JvmRepository.open(root)
            runUnderTest { IndexOperations(repository).add(listOf("dir/")) }
            assertEquals(
                listOf("dir/file"),
                repository.indexFile.read().entries.map { it.path }
            )
            val blob = git(root, "hash-object", "-w", "Dir/file").trim()
            assertEquals("100644 $blob 0\tdir/file\n", git(root, "ls-files", "-s"))
            assertEquals("A  dir/file\n", git(root, "status", "--porcelain"))
        }
    }

    @Test
    fun newEntryReusesExistingIndexDirectorySpelling() {
        requireGit()
        withTempDirectory { root ->
            assumeTrue(isCaseInsensitive(root), "requires a case-insensitive filesystem")
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            Files.createDirectories(root.resolve("Dir"))
            Files.writeString(root.resolve("Dir/old"), "old\n")
            git(root, "add", "Dir/old")
            git(root, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            Files.writeString(root.resolve("Dir/new"), "new\n")

            val repository = JvmRepository.open(root)
            runUnderTest { IndexOperations(repository).add(listOf("dir/new")) }
            assertEquals(
                listOf("Dir/new", "Dir/old"),
                repository.indexFile.read().entries.map { it.path }.sorted()
            )
            assertEquals("Dir/new\nDir/old\n", git(root, "ls-files"))
            assertEquals("A  Dir/new\n", git(root, "status", "--porcelain"))
        }
    }

    @Test
    fun addAllRefusesCaseCollidingIndexEntriesLikeGit() {
        requireGit()
        withTempDirectory { root ->
            assumeTrue(isCaseInsensitive(root), "requires a case-insensitive filesystem")
            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            Files.writeString(root.resolve("File"), "one\n")
            val repository = JvmRepository.open(root)
            val first = repository.objectDatabase.insert(
                ObjectType.BLOB,
                "one\n".encodeToByteArray()
            )
            val second = repository.objectDatabase.insert(
                ObjectType.BLOB,
                "two\n".encodeToByteArray()
            )
            repository.indexFile.update {
                DirCache(
                    listOf(
                        DirCacheEntry("File", first, org.kgit.core.objects.FileMode.REGULAR_FILE),
                        DirCacheEntry("file", second, org.kgit.core.objects.FileMode.REGULAR_FILE)
                    )
                )
            }

            assertFailsWith<IllegalStateException> {
                runUnderTest { IndexOperations(repository).add(emptyList(), all = true) }
            }
            assertEquals(
                listOf("File", "file"),
                repository.indexFile.read().entries.map { it.path }.sorted()
            )
        }
    }

    @Test
    fun caseOnlyRenameStatusAddAndCheckoutMatchGit() {
        requireGit()
        withTempDirectory { root ->
            assumeTrue(isCaseInsensitive(root), "requires a case-insensitive filesystem")

            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            Files.writeString(root.resolve("File.txt"), "one\n")
            git(root, "add", ".")
            git(root, "commit", "-q", "-m", "base")

            // A case-only rename keeps the same directory entry on a
            // case-insensitive filesystem; Git reports no change at all.
            moveCaseOnly(root, "File.txt", "file.txt")
            assertEquals("", git(root, "status", "--porcelain"))
            val repository = JvmRepository.open(root)
            assertTrue(repository.ignoreCase, "git init should record core.ignorecase=true")
            assertEquals(
                emptyList(),
                runUnderTest { StatusService(repository).compute() }.entries
            )

            Files.writeString(root.resolve("file.txt"), "two\n")
            val expectedStatus = git(root, "status", "--porcelain")
            assertEquals(" M File.txt\n", expectedStatus)
            assertEquals(
                expectedStatus.lineSequence().filter { it.isNotEmpty() }.toList(),
                runUnderTest { StatusService(repository).compute() }
                    .entries
                    .map { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
            )

            // kGit's add must update the existing index entry, not append
            // `file.txt` next to `File.txt`.
            runUnderTest { IndexOperations(repository).add(emptyList(), all = true) }
            val blob = git(root, "hash-object", "-w", "file.txt").trim()
            assertEquals(
                "100644 $blob 0\tFile.txt\n",
                git(root, "ls-files", "-s")
            )
            assertEquals("M  File.txt\n", git(root, "status", "--porcelain"))
            git(root, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")

            // Build a branch whose tree spells the same path in lower case,
            // then let kGit check it out from the upper-case tree.
            git(root, "checkout", "-q", "-b", "lower")
            git(root, "mv", "File.txt", "lowercase-tmp.txt")
            git(root, "mv", "lowercase-tmp.txt", "file.txt")
            git(root, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "lowercase")
            val lowerCommit = git(root, "rev-parse", "lower").trim()
            val targetTree = ObjectId.fromHexOrNull(
                git(root, "rev-parse", "lower^{tree}").trim()
            )!!
            git(root, "checkout", "-q", "main")
            assertEquals("File.txt\n", git(root, "ls-files"))

            runUnderTest { WorktreeUpdater(repository).updateToTree(targetTree) }
            // A checkout also advances HEAD; update it so Git compares the
            // index against the same tree kGit just applied.
            git(root, "update-ref", "refs/heads/main", lowerCommit)

            assertEquals(
                listOf("file.txt"),
                repository.indexFile.read().entries.map { it.path }
            )
            assertEquals(listOf("file.txt"), matchingNames(root, "file.txt"))
            assertEquals("two\n", Files.readString(root.resolve("file.txt")))
            assertEquals("", git(root, "status", "--porcelain"))
            assertEquals("file.txt\n", git(root, "ls-files"))
            repository.close()
        }
    }

    @Test
    fun ignoreRulesMatchCaseInsensitivelyAndStayCaseSensitiveWhenConfiguredOff() {
        requireGit()
        withTempDirectory { root ->
            assumeTrue(isCaseInsensitive(root), "requires a case-insensitive filesystem")

            git(root, "init", "-q", "-b", "main")
            git(root, "config", "user.name", "Alice")
            git(root, "config", "user.email", "alice@example.com")
            Files.writeString(root.resolve(".gitignore"), "foo\n")
            Files.writeString(root.resolve("FOO"), "ignored\n")
            Files.writeString(root.resolve("kept.txt"), "kept\n")

            val expected = git(root, "status", "--porcelain")
            assertEquals("?? .gitignore\n?? kept.txt\n", expected)
            val repository = JvmRepository.open(root)
            val status = runUnderTest { StatusService(repository).compute() }
            assertEquals(emptyList(), status.changed)
            assertEquals(
                listOf(".gitignore", "kept.txt"),
                status.untracked.map { it.path }
            )

            runUnderTest { IndexOperations(repository).add(listOf(".")) }
            assertEquals(".gitignore\nkept.txt\n", git(root, "ls-files"))
            repository.close()

            // core.ignorecase=false keeps Git's case-sensitive path handling
            // even when the underlying volume folds case.
            git(root, "config", "core.ignorecase", "false")
            Files.writeString(root.resolve("Tracked.txt"), "one\n")
            git(root, "add", "Tracked.txt")
            git(root, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "tracked")
            moveCaseOnly(root, "Tracked.txt", "tracked.txt")
            // With core.ignorecase=false Git treats the two spellings as
            // different paths, so the lower-case file is untracked even though
            // the filesystem resolves both names to the same inode.
            val gitStatus = git(root, "status", "--porcelain")
            assertEquals("?? FOO\n?? tracked.txt\n", gitStatus)

            val caseSensitiveRepository = JvmRepository.open(root)
            assertFalse(caseSensitiveRepository.ignoreCase)
            val sensitiveStatus = runUnderTest { StatusService(caseSensitiveRepository).compute() }
            assertEquals(emptyList(), sensitiveStatus.changed)
            // The ignore pattern also becomes case-sensitive, so FOO is no
            // longer hidden by the `foo` entry in .gitignore.
            assertEquals(
                listOf("FOO", "tracked.txt"),
                sensitiveStatus.untracked.map { it.path }
            )

            // Git adds `tracked.txt` as a second index entry in this mode;
            // kGit must follow the configured case sensitivity, not the
            // filesystem's.
            runUnderTest {
                IndexOperations(caseSensitiveRepository).add(listOf("tracked.txt"))
            }
            assertEquals(
                ".gitignore\nTracked.txt\nkept.txt\ntracked.txt\n",
                git(root, "ls-files")
            )
            caseSensitiveRepository.close()
        }
    }

    /**
     * Renames a file so the on-disk spelling really changes. On a
     * case-insensitive filesystem a direct move to a case-only name is a no-op
     * in some JDK implementations, so the entry is moved aside first.
     */
    private fun moveCaseOnly(root: Path, from: String, to: String) {
        val temporary = root.resolve("case-rename-${System.nanoTime()}.tmp")
        Files.move(root.resolve(from), temporary)
        Files.move(temporary, root.resolve(to))
    }

    private fun matchingNames(root: Path, name: String): List<String> {
        val expected = name.lowercase()
        return Files.list(root).use { stream ->
            stream.map { it.fileName.toString() }
                .filter { it.lowercase() == expected }
                .sorted()
                .toList()
        }
    }

    private fun isCaseInsensitive(root: Path): Boolean {
        val probe = root.resolve("CaseProbe-${System.nanoTime()}.txt")
        Files.writeString(probe, "")
        return try {
            Files.exists(root.resolve(probe.fileName.toString().lowercase()))
        } finally {
            Files.deleteIfExists(probe)
        }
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
        val directory = Files.createTempDirectory("kgit-case-interop-")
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
