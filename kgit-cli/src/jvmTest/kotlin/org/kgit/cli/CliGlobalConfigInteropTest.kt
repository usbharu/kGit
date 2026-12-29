package org.kgit.cli

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest
import org.kgit.core.repo.JvmHostEnvironment
import org.kgit.core.repo.JvmRepository

@MutationTest
class CliGlobalConfigInteropTest {
    @Test
    fun homeAndXdgResolutionMatchBetweenCliHostAndJvmRepository() {
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val environments = listOf(
                mapOf("HOME" to home.toString()),
                mapOf("USERPROFILE" to home.toString()),
                emptyMap()
            )
            for ((index, environment) in environments.withIndex()) {
                val jvmHost = JvmHostEnvironment(environment = environment)
                val cliHost = JvmCliHost(cwd = root.toString(), env = environment)
                assertEquals(jvmHost.homeDirectory, cliHost.homeDirectory())
                assertEquals(jvmHost.xdgConfigHome, cliHost.xdgConfigHome())
                assertTrue(cliHost.homeDirectory() != null, "expected a JVM home fallback")

                val repository = JvmRepository.init(
                    Files.createDirectories(root.resolve("repo-$index")),
                    host = jvmHost
                )
                assertEquals(cliHost.homeDirectory(), repository.homeDirectory)
                assertEquals(cliHost.xdgConfigHome(), repository.xdgConfigHome)
            }
        }
    }

    @Test
    fun windowsSystemConfigPathMatchesBetweenCliHostAndJvmRepository() {
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val programFiles = Files.createDirectories(root.resolve("ProgramFiles"))
            val systemConfig = programFiles.resolve("Git/etc/gitconfig")
            Files.createDirectories(systemConfig.parent)
            Files.writeString(systemConfig, "[layer]\n\tkey = windows-system\n")
            val repo = Files.createDirectories(root.resolve("repo"))
            val environment = mapOf(
                "HOME" to home.toString(),
                "PROGRAMFILES" to programFiles.toString(),
                "GIT_CONFIG_NOSYSTEM" to ""
            )
            val windowsHost = JvmHostEnvironment(environment = environment, osName = "Windows 10")
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            val cliHost = JvmCliHost(
                cwd = repo.toString(),
                env = environment,
                stdin = ByteArrayInputStream(ByteArray(0)),
                stdout = stdout,
                stderr = stderr,
                hostEnvironment = windowsHost
            )
            assertEquals(
                systemConfig.normalize().toString(),
                cliHost.systemConfigPath(repo.toString())
            )

            val repository = JvmRepository.init(repo, host = windowsHost)
            assertEquals(
                "windows-system",
                repository.config.getString("layer", null, "key")
            )
            val exitCode = runCli(listOf("config", "--system", "--get", "layer.key"), cliHost)
            assertEquals(0, exitCode, stderr.toString())
            assertEquals("windows-system\n", stdout.toString())

            // Both layers suppress the platform default when NOSYSTEM is set,
            // while an explicit --system read still addresses that file.
            val noSystemHost = JvmHostEnvironment(
                environment = environment + ("GIT_CONFIG_NOSYSTEM" to "1"),
                osName = "Windows 10"
            )
            assertNull(JvmRepository.open(repo, host = noSystemHost).config.getString("layer", null, "key"))
            val noSystemCli = JvmCliHost(
                cwd = repo.toString(),
                env = environment + ("GIT_CONFIG_NOSYSTEM" to "1"),
                stdin = ByteArrayInputStream(ByteArray(0)),
                stdout = stdout,
                stderr = stderr,
                hostEnvironment = noSystemHost
            )
            assertEquals(1, runCli(listOf("config", "--get", "layer.key"), noSystemCli))
            stdout.reset()
            assertEquals(0, runCli(listOf("config", "--system", "--get", "layer.key"), noSystemCli))
            assertEquals("windows-system\n", stdout.toString())
        }
    }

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
