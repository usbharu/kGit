package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliGlobalConfigInteropTest {
    @Test
    fun commitUsesGlobalConfigIncludesWithoutRepositoryIdentity() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val repo = root.resolve("repo")
            Files.createDirectories(repo)
            val environment = mapOf("HOME" to home.toString())

            assertEquals(0, runKg(repo, "init", "-q", env = environment).exitCode)
            Files.writeString(
                home.resolve("identity.inc"),
                "[user]\n\tname = Included Name\n\temail = included@example.com\n"
            )
            Files.writeString(
                home.resolve(".gitconfig"),
                """
                [user]
                    name = Global Name
                    email = global@example.com
                [include]
                    path = identity.inc
                """.trimIndent() + "\n"
            )

            Files.writeString(repo.resolve("a.txt"), "a\n")
            val add = runKg(repo, "add", "a.txt", env = environment)
            assertEquals(0, add.exitCode, add.stderr)

            val commit = runKg(repo, "commit", "-m", "one", env = environment)
            assertEquals(0, commit.exitCode, commit.stderr)
            assertTrue(commit.stderr.isEmpty(), commit.stderr)

            val gitEnvironment = environment + mapOf(
                "GIT_CONFIG_GLOBAL" to home.resolve(".gitconfig").toString()
            )
            val expectedAuthor = runGit(
                repo,
                "var",
                "GIT_AUTHOR_IDENT",
                environment = gitEnvironment
            )
            assertTrue(
                expectedAuthor.stdoutText().startsWith(
                    "Included Name <included@example.com>"
                ),
                expectedAuthor.stdoutText()
            )

            val log = runGit(
                repo,
                "log",
                "-1",
                "--format=%an%x00%ae%x00%cn%x00%ce",
                environment = gitEnvironment
            )
            assertEquals(0, log.exitCode, log.stderr)
            assertEquals(
                "Included Name\u0000included@example.com\u0000" +
                    "Included Name\u0000included@example.com\n",
                log.stdoutText()
            )
        }
    }
}
