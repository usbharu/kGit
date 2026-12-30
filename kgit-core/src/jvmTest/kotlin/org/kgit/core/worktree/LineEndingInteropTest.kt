package org.kgit.core.worktree

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.diff.DiffService
import org.kgit.core.diff.UnifiedDiffFormatter
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.JvmHostEnvironment
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.ResetMode
import org.kgit.core.repo.ResetService
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compares CRLF handling with the real Git CLI.
 *
 * Every Git invocation disables system/global configuration and kGit is opened
 * with the same isolated environment, so a developer's `core.autocrlf` cannot
 * make these tests host-dependent.
 */
@MutationTest
class LineEndingInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    private data class CheckoutScenario(
        val name: String,
        val config: Map<String, String>,
        val attributes: Map<String, String>,
        val files: Map<String, String>,
        val expectedEol: Map<String, String>
    )

    @Test
    fun autocrlfModesMatchGitForAddAndStatus() {
        requireGit()
        for (mode in listOf("true", "input", "false")) {
            withTempDirectory { root ->
                initRepository(root)
                git(root, "config", "core.autocrlf", mode)
                write(root, "f.txt", "line1\r\nline2\r\n")
                git(root, "add", "f.txt")
                git(root, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")

                val repository = openRepository(root)
                assertEquals(
                    emptyList(),
                    runUnderTest { StatusService(repository).compute(UntrackedFilesMode.NO) }
                        .changed.map { it.path },
                    "autocrlf=$mode: a CRLF checkout of an LF blob is clean"
                )

                write(root, "f.txt", "changed1\r\nchanged2\r\n")
                runUnderTest { IndexOperations(repository).add(listOf("f.txt")) }
                val entry = repository.indexFile.read().getEntry("f.txt")!!
                val stored = repository.objectDatabase.readRaw(entry.objectId).data
                val expected = if (mode == "false") {
                    "changed1\r\nchanged2\r\n"
                } else {
                    "changed1\nchanged2\n"
                }
                assertContentEquals(expected.encodeToByteArray(), stored, "autocrlf=$mode blob")
                assertEquals(
                    entry.objectId.name(),
                    gitText(root, "rev-parse", ":f.txt").trim(),
                    "autocrlf=$mode: git reads the kGit index entry"
                )

                // A later `git add` of the same worktree must not need to
                // rewrite the blob kGit stored.
                git(root, "add", "f.txt")
                assertEquals(
                    entry.objectId.name(),
                    gitText(root, "rev-parse", ":f.txt").trim(),
                    "autocrlf=$mode: kGit and git agree on the blob"
                )
                // The staged content changed, but there is no unstaged change:
                // git sees the CRLF worktree as equal to the LF index entry.
                assertEquals(
                    "M  f.txt\n",
                    runGit(root, "status", "--porcelain", "--untracked-files=no")
                        .stdout.decodeToString(),
                    "autocrlf=$mode: git status after kGit add"
                )
                val statusEntry = runUnderTest {
                    StatusService(repository).compute(UntrackedFilesMode.NO)
                }
                    .changed.single { it.path == "f.txt" }
                assertEquals('M', statusEntry.indexStatus, "autocrlf=$mode: staged")
                assertEquals(' ', statusEntry.workTreeStatus, "autocrlf=$mode: worktree")
            }
        }
    }

    @Test
    fun attributesFileItselfIsCleanedLikeGit() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            git(root, "config", "core.autocrlf", "true")
            write(root, ".gitattributes", "*.txt text eol=lf\r\n")

            val repository = openRepository(root)
            runUnderTest { IndexOperations(repository).add(listOf(".gitattributes")) }
            val entry = repository.indexFile.read().getEntry(".gitattributes")!!
            val blob = repository.objectDatabase.readRaw(entry.objectId).data
            assertContentEquals(
                "*.txt text eol=lf\n".encodeToByteArray(),
                blob,
                "a CRLF .gitattributes is cleaned like any other text file"
            )
            assertEquals(
                entry.objectId.name(),
                gitText(root, "rev-parse", ":.gitattributes").trim()
            )
            assertEquals(
                "A  .gitattributes\n",
                gitStatus(root),
                "git sees only the staged add, not a CRLF worktree change"
            )
        }
    }

    @Test
    fun checkoutResetAndRestoreHonorEolAttributes() {
        requireGit()
        val scenarios = listOf(
            CheckoutScenario(
                name = "autocrlf=true",
                config = mapOf("core.autocrlf" to "true"),
                attributes = emptyMap(),
                files = mapOf("f.txt" to "one\r\ntwo\r\n"),
                expectedEol = mapOf("f.txt" to "\r\n")
            ),
            CheckoutScenario(
                name = "text eol=crlf with autocrlf=false",
                config = mapOf("core.autocrlf" to "false"),
                attributes = mapOf(".gitattributes" to "*.txt text eol=crlf\n"),
                files = mapOf("f.txt" to "one\r\ntwo\r\n"),
                expectedEol = mapOf("f.txt" to "\r\n")
            ),
            CheckoutScenario(
                name = "nested attributes override the root",
                config = mapOf("core.autocrlf" to "true"),
                attributes = mapOf(
                    ".gitattributes" to "*.txt text eol=lf\n",
                    "sub/.gitattributes" to "*.txt text eol=crlf\n"
                ),
                files = mapOf(
                    "a.txt" to "one\r\ntwo\r\n",
                    "sub/b.txt" to "one\r\ntwo\r\n"
                ),
                expectedEol = mapOf("a.txt" to "\n", "sub/b.txt" to "\r\n")
            )
        )

        for (scenario in scenarios) {
            withTempDirectory { root ->
                initRepository(root)
                scenario.config.forEach { (key, value) ->
                    git(root, "config", key, value)
                }
                for ((path, content) in scenario.attributes + scenario.files) {
                    write(root, path, content)
                }
                git(root, "add", "-A")
                git(root, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")

                // Capture exactly what Git writes for this scenario.
                for (path in scenario.files.keys) Files.delete(root.resolve(path))
                git(root, "checkout", "--", ".")
                val expected = scenario.files.keys.associateWith {
                    Files.readAllBytes(root.resolve(it))
                }
                for ((path, eol) in scenario.expectedEol) {
                    val bytes = expected.getValue(path)
                    if (eol == "\r\n") {
                        assertTrue(
                            bytes.decodeToString().contains("\r\n"),
                            "${scenario.name}: git checkout should use CRLF for $path"
                        )
                    } else {
                        assertTrue(
                            !bytes.decodeToString().contains("\r\n"),
                            "${scenario.name}: git checkout should use LF for $path"
                        )
                    }
                }

                // Remove the attributes files too: checkout must use the target
                // tree's rules, as Git does when cloning or switching to a
                // branch whose attributes are not materialised yet.
                for (path in scenario.attributes.keys + scenario.files.keys) {
                    Files.delete(root.resolve(path))
                }
                val repository = openRepository(root)
                runUnderTest {
                    ResetService(repository).reset(
                        ResetMode.HARD,
                        requireNotNull(repository.headCommitId()),
                        "HEAD",
                        PersonIdent("Alice", "alice@example.com", 0, 0)
                    )
                }
                assertWorktreeEquals(expected, root, "${scenario.name}: reset --hard")
                assertClean(repository, scenario.name)

                for (path in scenario.files.keys) Files.delete(root.resolve(path))
                runUnderTest { WorktreeUpdater(repository).restorePaths(scenario.files.keys.toList()) }
                assertWorktreeEquals(expected, root, "${scenario.name}: path restore")
                assertClean(repository, scenario.name)
            }
        }
    }

    @Test
    fun gitAttributesDriveAddStatusAndDiffLikeGit() {
        requireGit()
        withTempDirectory { base ->
            val gitRoot = base.resolve("git")
            val kgitRoot = base.resolve("kgit")
            initRepository(gitRoot)
            initRepository(kgitRoot)

            val attributes = mapOf(
                ".gitattributes" to
                    "*.lf text eol=lf\r\n" +
                    "*.crlf text eol=crlf\r\n" +
                    "*.bin binary\r\n" +
                    "*.raw -text\r\n" +
                    "*.auto text=auto\r\n" +
                    "*.nodiff binary\r\n" +
                    "*.txt text eol=lf\r\n",
                "sub/.gitattributes" to "*.txt text eol=crlf\r\n"
            )
            val files = mapOf(
                "a.lf" to "one\r\ntwo\r\n",
                "b.crlf" to "one\r\ntwo\r\n",
                "c.bin" to "a\u0000b\r\n",
                "d.raw" to "one\r\ntwo\r\n",
                "e.auto" to "one\r\ntwo\r\n",
                "g.auto" to "a\u0000b\r\n",
                "h.nodiff" to "plain\r\ntext\r\n",
                "sub/nested.txt" to "one\r\ntwo\r\n"
            )
            for (root in listOf(gitRoot, kgitRoot)) {
                for ((path, content) in attributes + files) write(root, path, content)
            }

            git(gitRoot, "add", "-A")
            val repository = openRepository(kgitRoot)
            runUnderTest { IndexOperations(repository).add(listOf(".")) }

            for (path in attributes.keys + files.keys) {
                val kGitEntry = repository.indexFile.read().getEntry(path)
                assertTrue(kGitEntry != null, "kGit index is missing $path")
                assertContentEquals(
                    gitIndexBlob(gitRoot, path),
                    repository.objectDatabase.readRaw(kGitEntry.objectId).data,
                    "blob for $path"
                )
            }
            assertEquals(
                gitStatus(gitRoot),
                gitStatus(kgitRoot),
                "git sees the same staged index in both repositories"
            )

            // Cached diff should be identical before either repository commits.
            val expectedCached = runGit(gitRoot, "diff", "--cached", "--no-color").stdout
            val actualCached = UnifiedDiffFormatter().format(
                runUnderTest { DiffService(repository).headToIndex() }
            )
            assertContentEquals(
                expectedCached,
                actualCached,
                actualCached.decodeToString()
            )

            git(gitRoot, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(kgitRoot, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            assertClean(repository, "after base commit")

            // A CRLF rewrite of an unchanged file is not a modification.
            write(kgitRoot, "a.lf", "one\r\ntwo\r\n")
            write(gitRoot, "a.lf", "one\r\ntwo\r\n")
            assertClean(repository, "unchanged CRLF rewrite")
            assertEquals("", gitStatus(gitRoot), "git status after unchanged CRLF rewrite")

            // A real content change is reported and diffed with LF data.
            write(kgitRoot, "b.crlf", "changed\r\n")
            write(gitRoot, "b.crlf", "changed\r\n")
            // The binary macro marks an otherwise textual file as -diff.
            write(kgitRoot, "h.nodiff", "changed plain\r\n")
            write(gitRoot, "h.nodiff", "changed plain\r\n")
            assertEquals(" M b.crlf\n M h.nodiff\n", gitStatus(gitRoot))
            assertEquals(gitStatus(gitRoot), kgitStatus(repository))

            val expectedDiff = runGit(gitRoot, "diff", "--no-color").stdout
            val actualDiff = UnifiedDiffFormatter().format(
                runUnderTest { DiffService(repository).indexToWorktree() }
            )
            assertContentEquals(expectedDiff, actualDiff, actualDiff.decodeToString())
            assertTrue("+changed" in actualDiff.decodeToString(), actualDiff.decodeToString())
            assertTrue(
                "Binary files a/h.nodiff and b/h.nodiff differ" in
                    actualDiff.decodeToString(),
                actualDiff.decodeToString()
            )
        }
    }

    @Test
    fun textAutoWithExplicitEolSkipsBinaryContentLikeGit() {
        requireGit()
        withTempDirectory { base ->
            val gitRoot = base.resolve("git")
            val kgitRoot = base.resolve("kgit")
            initRepository(gitRoot)
            initRepository(kgitRoot)
            val attributes = """
                *.auto-crlf text=auto eol=crlf
                *.auto-lf text=auto eol=lf
            """.trimIndent() + "\n"
            val binary = "a\u0000b\r\nc\nd\r\n"
            val text = "one\r\ntwo\r\n"
            val files = mapOf(
                "bin-crlf.auto-crlf" to binary,
                "text-crlf.auto-crlf" to text,
                "bin-lf.auto-lf" to binary,
                "text-lf.auto-lf" to text
            )
            for (root in listOf(gitRoot, kgitRoot)) {
                write(root, ".gitattributes", attributes)
                for ((path, content) in files) write(root, path, content)
            }

            git(gitRoot, "add", "-A")
            val repository = openRepository(kgitRoot)
            runUnderTest { IndexOperations(repository).add(listOf(".")) }

            for (path in files.keys) {
                val entry = repository.indexFile.read().getEntry(path)
                assertTrue(entry != null, "kGit index is missing $path")
                val kGitBlob = repository.objectDatabase.readRaw(entry.objectId).data
                assertContentEquals(
                    gitIndexBlob(gitRoot, path),
                    kGitBlob,
                    "blob bytes for $path"
                )
                assertEquals(
                    gitText(gitRoot, "rev-parse", ":$path").trim(),
                    entry.objectId.name(),
                    "blob id for $path"
                )
            }
            assertContentEquals(
                binary.encodeToByteArray(),
                gitIndexBlob(gitRoot, "bin-crlf.auto-crlf")
            )
            assertContentEquals(
                binary.encodeToByteArray(),
                gitIndexBlob(gitRoot, "bin-lf.auto-lf")
            )
            assertContentEquals(
                "one\ntwo\n".encodeToByteArray(),
                gitIndexBlob(gitRoot, "text-crlf.auto-crlf")
            )
            assertContentEquals(
                "one\ntwo\n".encodeToByteArray(),
                gitIndexBlob(gitRoot, "text-lf.auto-lf")
            )

            git(gitRoot, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(kgitRoot, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            for (path in files.keys) {
                Files.delete(gitRoot.resolve(path))
                Files.delete(kgitRoot.resolve(path))
            }
            git(gitRoot, "checkout", "--", ".")
            runUnderTest {
                ResetService(repository).reset(
                    ResetMode.HARD,
                    requireNotNull(repository.headCommitId()),
                    "HEAD",
                    PersonIdent("Alice", "alice@example.com", 0, 0)
                )
            }
            for (path in files.keys) {
                val expected = Files.readAllBytes(gitRoot.resolve(path))
                val actual = Files.readAllBytes(kgitRoot.resolve(path))
                assertContentEquals(expected, actual, "checkout bytes for $path")
            }
            assertContentEquals(
                binary.encodeToByteArray(),
                Files.readAllBytes(kgitRoot.resolve("bin-crlf.auto-crlf"))
            )
            assertContentEquals(
                binary.encodeToByteArray(),
                Files.readAllBytes(kgitRoot.resolve("bin-lf.auto-lf"))
            )
            assertContentEquals(
                "one\r\ntwo\r\n".encodeToByteArray(),
                Files.readAllBytes(kgitRoot.resolve("text-crlf.auto-crlf"))
            )
            assertContentEquals(
                "one\ntwo\n".encodeToByteArray(),
                Files.readAllBytes(kgitRoot.resolve("text-lf.auto-lf"))
            )
        }
    }

    private fun assertClean(repository: Repository, context: String) {
        assertEquals(
            emptyList(),
            runUnderTest { StatusService(repository).compute(UntrackedFilesMode.NO) }
                .changed.map { it.path },
            "$context: kGit status"
        )
        assertEquals(
            emptyList(),
            runUnderTest { DiffService(repository).indexToWorktree() }.map { it.path },
            "$context: kGit diff"
        )
    }

    private fun assertWorktreeEquals(
        expected: Map<String, ByteArray>,
        root: Path,
        context: String
    ) {
        for ((path, bytes) in expected) {
            assertContentEquals(bytes, Files.readAllBytes(root.resolve(path)), "$context: $path")
        }
    }

    private fun gitStatus(root: Path): String =
        runGit(root, "status", "--porcelain", "--untracked-files=no")
            .stdout.decodeToString()

    private fun kgitStatus(repository: Repository): String =
        runUnderTest { StatusService(repository).compute(UntrackedFilesMode.NO) }.changed.joinToString("") {
            "${it.indexStatus}${it.workTreeStatus} ${it.path}\n"
        }

    private fun initRepository(directory: Path) {
        Files.createDirectories(directory)
        git(directory, "init", "-q", "-b", "main")
        git(directory, "config", "user.name", "Alice")
        git(directory, "config", "user.email", "alice@example.com")
    }

    private fun openRepository(directory: Path): Repository =
        JvmRepository.open(
            directory,
            host = JvmHostEnvironment(
                environment = mapOf(
                    "GIT_CONFIG_NOSYSTEM" to "1",
                    "GIT_CONFIG_GLOBAL" to emptyGlobalConfig.toString()
                )
            )
        )

    private fun write(directory: Path, name: String, text: String) {
        val file = directory.resolve(name)
        file.parent?.let { Files.createDirectories(it) }
        Files.write(file, text.encodeToByteArray())
    }

    private fun gitIndexBlob(directory: Path, path: String): ByteArray {
        val result = runGit(directory, "cat-file", "-p", ":$path")
        check(result.exitCode == 0) {
            "git cat-file :$path failed: ${result.stderr}"
        }
        return result.stdout
    }

    private fun requireGit() {
        val available = try {
            val process = ProcessBuilder("git", "--version")
                .redirectErrorStream(true)
                .start()
            process.inputStream.readBytes()
            process.waitFor() == 0
        } catch (_: Exception) {
            false
        }
        assumeTrue(available, "git CLI is not available")
    }

    private fun git(directory: Path, vararg args: String) {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
    }

    private fun gitText(directory: Path, vararg args: String): String =
        runGit(directory, *args).stdout.decodeToString()

    private fun runGit(directory: Path, vararg args: String): GitResult {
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
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-eol-interop-")
        try {
            return block(directory)
        } finally {
            deleteRecursively(directory)
        }
    }

    private fun deleteRecursively(directory: Path) {
        if (!Files.exists(directory)) return
        Files.walk(directory).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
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
