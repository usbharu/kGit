package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/** Repository-format limits and `core.bare` behavior seen through the CLI. */
@MutationTest
class CliRepositoryLimitsInteropTest {
    @Test
    fun coreBareTrueRejectsWorkTreeCommandsLikeGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo)
            git(repo, "config", "core.bare", "true")

            for (args in listOf(
                arrayOf("status", "--porcelain"),
                arrayOf("diff", "--exit-code"),
                arrayOf("add", "new.txt")
            )) {
                Files.writeString(repo.resolve("new.txt"), "new\n")
                val expected = runGit(repo, *args)
                val actual = runKg(repo, *args)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertTrue(
                    "this operation must be run in a work tree" in actual.stderr,
                    actual.stderr
                )
            }

            // The failed `add` must not have published an index entry.
            assertEquals("", git(repo, "ls-files", "new.txt"))
        }
    }

    @Test
    fun initReportsReinitializationWhenOnlyHeadExists() {
        requireGit()
        withTempDir { root ->
            val kgitRepo = root.resolve("kgit")
            Files.createDirectories(kgitRepo.resolve(".git"))
            Files.writeString(kgitRepo.resolve(".git/HEAD"), "ref: refs/heads/topic\n")
            val gitRepo = root.resolve("git")
            Files.createDirectories(gitRepo.resolve(".git"))
            Files.writeString(gitRepo.resolve(".git/HEAD"), "ref: refs/heads/topic\n")

            val expected = runGit(gitRepo, "init")
            val actual = runKg(kgitRepo, "init")

            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertTrue("Reinitialized existing" in expected.stdoutText(), expected.stdoutText())
            assertTrue("Reinitialized existing" in actual.stdoutText(), actual.stdoutText())
            assertEquals(
                "ref: refs/heads/topic\n",
                Files.readString(kgitRepo.resolve(".git/HEAD"))
            )
        }
    }

    @Test
    fun statusAndCloneHandleDeepTreesThatGitAccepts() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("deep")
            initGitRepository(source)
            val deepPath = "d/".repeat(149) + "f"
            createDeepHead(source, deepPath)
            assertEquals("", git(source, "status", "--porcelain"))

            val status = runKg(source, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())

            val target = root.resolve("clone")
            val clone = runKg(root, "clone", source.toString(), target.toString())
            assertEquals(0, clone.exitCode, clone.stderr)
            assertTrue(Files.isRegularFile(target.resolve(deepPath)))
            assertEquals("", git(target, "status", "--porcelain"))

            val clonedStatus = runKg(target, "status", "--porcelain")
            assertEquals(0, clonedStatus.exitCode, clonedStatus.stderr)
            assertEquals("", clonedStatus.stdoutText())
        }
    }

    private fun createDeepHead(repo: Path, expectedPath: String) {
        val blob = runGit(
            repo,
            "hash-object", "-w", "--stdin",
            input = "leaf\n".encodeToByteArray()
        ).stdoutText().trim()
        var tree = runGit(
            repo,
            "mktree",
            input = "100644 blob $blob\tf\n".encodeToByteArray()
        ).stdoutText().trim()
        repeat(149) {
            tree = runGit(
                repo,
                "mktree",
                input = "040000 tree $tree\td\n".encodeToByteArray()
            ).stdoutText().trim()
        }
        val commit = runGit(repo, "commit-tree", tree, "-m", "deep").stdoutText().trim()
        git(repo, "update-ref", "HEAD", commit)
        git(repo, "reset", "-q", "--hard", "HEAD")
        assertTrue(Files.isRegularFile(repo.resolve(expectedPath)))
    }
}
