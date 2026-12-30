package org.kgit.core.worktree

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectType
import org.kgit.core.diff.DiffService
import org.kgit.core.diff.UnifiedDiffFormatter
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.repo.GitConfig
import org.kgit.core.repo.JvmHostEnvironment
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Interoperability checks for review fixes in worktree, attributes and diff
 * handling. Every Git invocation runs in a temporary repository with isolated
 * global/system configuration, and the directory is removed afterwards.
 */
@MutationTest
class ReviewCoreWorktreeDiffInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    @Test
    fun gitAttributesUnsetAndMergeDriversMatchGit() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            write(
                root,
                ".gitattributes",
                """
                *.unset-binary binary !binary
                *.explicit-text text
                *.explicit-text !binary
                *.binary-minus-merge binary -merge !binary
                *.binary-unset-merge binary !merge
                *.binary-then-text binary text
                *.text-then-binary text binary
                *.minus-merge -merge
                *.unset-merge !merge
                *.override-merge -merge merge
                *.union merge=union
                *.custom merge=my-driver
                *.cleared merge=union !merge
                """.trimIndent() + "\n"
            )

            val repository = openRepository(root)
            val store = requireNotNull(repository.workTree)
            val attributes = GitAttributes(
                store,
                repository.config,
                repository.isWindows,
                gitDir = repository.gitDir
            )
            val explicitConfig = GitConfig().apply {
                setString("core", null, "autocrlf", "false")
                setString("core", null, "eol", "crlf")
            }
            val inputConfig = GitConfig().apply {
                setString("core", null, "autocrlf", "input")
            }
            val explicitAttributes = GitAttributes(store, explicitConfig, gitDir = repository.gitDir)
            val inputAttributes = GitAttributes(store, inputConfig, gitDir = repository.gitDir)
            val paths = listOf(
                "x.unset-binary",
                "x.explicit-text",
                "x.binary-minus-merge",
                "x.binary-unset-merge",
                "x.binary-then-text",
                "x.text-then-binary",
                "x.minus-merge",
                "x.unset-merge",
                "x.override-merge",
                "x.union",
                "x.custom",
                "x.cleared"
            )

            for (path in paths) {
                val expected = gitCheckAttr(root, path)
                val content = "line\n".encodeToByteArray()
                val explicit = runUnderTest {
                    explicitAttributes.attributesFor(path, content)
                }
                val automatic = runUnderTest {
                    inputAttributes.attributesFor(path, content)
                }
                val actualText = when {
                    explicit.isText -> "set"
                    !automatic.isText -> "unset"
                    else -> "unspecified"
                }
                assertEquals(expected.getValue("text"), actualText, "text for $path")

                assertEquals(
                    expected.getValue("diff") == "unset",
                    runUnderTest { attributes.isDiffDisabled(path) },
                    "diff for $path"
                )

                val merge = expected.getValue("merge")
                if (merge == "union" || merge == "my-driver") {
                    val failure = assertFailsWith<UnsupportedGitAttributeException> {
                        runUnderTest { attributes.isMergeDisabled(path) }
                    }
                    assertEquals("merge", failure.attribute, "attribute for $path")
                    assertEquals(merge, failure.value, "driver for $path")
                } else {
                    assertEquals(
                        merge == "unset",
                        runUnderTest { attributes.isMergeDisabled(path) },
                        "merge for $path"
                    )
                }
            }
        }
    }

    @Test
    fun submoduleUntrackedFilesAffectStatusButNotDiff() {
        requireGit()
        withTempDirectory { root ->
            val source = root.resolve("source")
            initRepository(source)
            write(source, "a.txt", "one\n")
            git(source, "add", "a.txt")
            git(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")

            val repo = root.resolve("repo")
            initRepository(repo)
            write(repo, "top.txt", "top\n")
            git(repo, "add", "top.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(
                repo,
                "-c", "protocol.file.allow=always",
                "submodule", "add", "-q", source.toString(), "sub"
            )
            git(repo, "add", "-A")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "add submodule")

            val repository = openRepository(repo)
            val statusService = StatusService(repository)
            val diffService = DiffService(repository)
            val formatter = UnifiedDiffFormatter()
            val head = requireNotNull(repository.headCommitId())

            write(repo.resolve("sub"), "untracked.txt", "u\n")
            assertEquals(
                " M sub\n",
                gitText(repo, "status", "--porcelain")
            )
            assertEquals(
                listOf("sub"),
                runUnderTest { statusService.compute(UntrackedFilesMode.NO) }
                    .changed.map { it.path }
            )
            assertEquals(
                emptyList(),
                runUnderTest { diffService.indexToWorktree() }.map { it.path }
            )
            assertEquals(
                emptyList(),
                runUnderTest { diffService.commitToWorktree(head) }.map { it.path }
            )
            assertContentEquals(
                ByteArray(0),
                UnifiedDiffFormatter().format(runUnderTest { diffService.commitToWorktree(head) })
            )

            write(repo.resolve("sub"), "a.txt", "two\n")
            assertEquals(" M sub\n", gitText(repo, "status", "--porcelain"))
            val expected = runGit(repo, "diff", "--no-color").stdout
            assertTrue("-dirty" in expected.decodeToString(), expected.decodeToString())
            val indexEntries = runUnderTest { diffService.indexToWorktree() }
            assertContentEquals(expected, formatter.format(indexEntries))
            assertContentEquals(
                expected,
                formatter.format(runUnderTest { diffService.commitToWorktree(head) })
            )
        }
    }

    private fun gitText(directory: Path, vararg args: String): String =
        runGit(directory, *args).stdout.decodeToString()

    @Test
    fun linkedWorktreeFallbackReadsCommonConfigAndInfoAttributes() {
        requireGit()
        withTempDirectory { root ->
            val main = root.resolve("main")
            initRepository(main)
            write(main, "a.txt", "a\n")
            git(main, "add", "a.txt")
            git(main, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            git(main, "config", "core.filemode", "false")
            git(main, "config", "core.autocrlf", "input")
            write(main.resolve(".git"), "info/attributes", "*.crlf -text\n")

            val linked = root.resolve("linked")
            git(main, "worktree", "add", "-q", linked.toString())
            val repository = openRepository(linked)
            val workTreeStore = requireNotNull(repository.workTree)
            Files.write(linked.resolve("script.txt"), "run\n".encodeToByteArray())
            val workingTree = WorkingTree(
                workTreeStore,
                IgnoreRules(repository.gitDir, workTreeStore, repository.config)
            )

            // core.filemode=false lives in the common config.
            assertTrue(
                runUnderTest {
                    workingTree.isUpToDate(
                        DirCacheEntry(
                            path = "script.txt",
                            objectId = GitObjectCodec.hashObject(
                                ObjectType.BLOB,
                                "run\n".encodeToByteArray()
                            ),
                            mode = FileMode.EXECUTABLE_FILE
                        )
                    )
                }
            )

            // core.autocrlf=input converts ordinary CRLF text to LF.
            Files.write(linked.resolve("line.txt"), "line\r\n".encodeToByteArray())
            assertTrue(
                runUnderTest {
                    workingTree.isUpToDate(
                        DirCacheEntry(
                            path = "line.txt",
                            objectId = GitObjectCodec.hashObject(
                                ObjectType.BLOB,
                                "line\n".encodeToByteArray()
                            ),
                            mode = FileMode.REGULAR_FILE
                        )
                    )
                }
            )

            // info/attributes in the common directory overrides autocrlf.
            Files.write(linked.resolve("line.crlf"), "line\r\n".encodeToByteArray())
            assertTrue(
                runUnderTest {
                    workingTree.isUpToDate(
                        DirCacheEntry(
                            path = "line.crlf",
                            objectId = GitObjectCodec.hashObject(
                                ObjectType.BLOB,
                                "line\r\n".encodeToByteArray()
                            ),
                            mode = FileMode.REGULAR_FILE
                        )
                    )
                }
            )
        }
    }

    private fun gitCheckAttr(root: Path, path: String): Map<String, String> {
        val result = runGit(root, "check-attr", "text", "diff", "merge", "--", path)
        check(result.exitCode == 0) {
            "git check-attr failed: ${result.stderr}"
        }
        val prefix = "$path: "
        return result.stdout.decodeToString().lineSequence()
            .filter { it.isNotBlank() }
            .associate { line ->
                val body = line.removePrefix(prefix)
                val separator = body.indexOf(": ")
                check(separator > 0) { "unexpected check-attr line: $line" }
                body.substring(0, separator) to body.substring(separator + 2)
            }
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

    private fun git(directory: Path, vararg args: String): GitResult =
        runGit(directory, *args).also { result ->
            check(result.exitCode == 0) {
                "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
            }
        }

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

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-review-core-interop-")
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
            Files.createTempFile("kgit-review-core-empty-gitconfig", ".conf").also {
                Files.writeString(it, "")
                it.toFile().deleteOnExit()
            }
    }
}
