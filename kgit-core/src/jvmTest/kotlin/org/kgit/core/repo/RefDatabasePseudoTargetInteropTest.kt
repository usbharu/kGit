package org.kgit.core.repo

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.errors.RefUpdateException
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
class RefDatabasePseudoTargetInteropTest {
    @Test
    fun symbolicRefsTargetingHeadAndPseudoRefsInteroperateWithGit() {
        requireGit()
        withTempDirectory { repositoryPath ->
            git(repositoryPath, "init", "-q", "-b", "main")
            git(repositoryPath, "config", "user.name", "Alice")
            git(repositoryPath, "config", "user.email", "alice@example.com")
            Files.writeString(repositoryPath.resolve("file.txt"), "hello\n")
            git(repositoryPath, "add", "file.txt")
            git(repositoryPath, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
            val headId = git(repositoryPath, "rev-parse", "HEAD").trim()

            // Git-written symbolic ref under refs/ targeting HEAD.
            git(repositoryPath, "symbolic-ref", "refs/heads/git-alias", "HEAD")
            git(repositoryPath, "update-ref", "ORIG_HEAD", "HEAD")

            val repository = runUnderTest { JvmRepository.open(repositoryPath) }
            val refs = repository.refDatabase
            assertEquals(
                SymbolicRef("refs/heads/git-alias", "HEAD"),
                runUnderTest { refs.get("refs/heads/git-alias") }
            )
            assertEquals(headId, runUnderTest { refs.resolve("refs/heads/git-alias") }?.name())

            runUnderTest { refs.link("refs/heads/kgit-alias", "HEAD") }
            runUnderTest { refs.link("refs/heads/kgit-orig", "ORIG_HEAD") }
            assertEquals(
                "ref: HEAD\n",
                Files.readString(repositoryPath.resolve(".git/refs/heads/kgit-alias"))
            )
            assertEquals(
                headId,
                git(repositoryPath, "rev-parse", "refs/heads/kgit-alias").trim()
            )
            assertEquals(
                headId,
                git(repositoryPath, "rev-parse", "refs/heads/kgit-orig").trim()
            )
            assertEquals(0, runGit(repositoryPath, "fsck", "--strict", "--no-progress").exitCode)

            assertFailsWith<RefUpdateException> {
                runUnderTest { refs.link("refs/heads/self", "refs/heads/self") }
            }
            assertTrue(
                !Files.exists(repositoryPath.resolve(".git/refs/heads/self")),
                "a rejected self-referential link must not create a ref"
            )
        }
    }

    private data class GitRun(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    private fun git(directory: Path, vararg args: String): String {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdout
    }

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
        val directory = Files.createTempDirectory("kgit-ref-pseudo-target-").toRealPath()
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
