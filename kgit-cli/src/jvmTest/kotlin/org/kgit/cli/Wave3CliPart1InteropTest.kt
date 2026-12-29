package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Behavioural interoperability coverage for Wave 3 CLI compatibility fixes.
 */
@MutationTest
class Wave3CliPart1InteropTest {
    private fun initRepo(root: Path, name: String = "repo"): Path {
        val repo = Files.createDirectories(root.resolve(name))
        initGitRepository(repo)
        Files.writeString(repo.resolve("base.txt"), "base\n")
        git(repo, "add", "base.txt")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        return repo
    }

    private fun isolatedEnv(home: Path, xdg: Path): Map<String, String> = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to xdg.toString(),
        "GIT_CONFIG_NOSYSTEM" to "1"
    )

    @Test
    fun globalConfigOverridesAndEnvironmentMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)

            // -c accepts multiple values, repeated keys and values containing spaces.
            val cases = listOf(
                arrayOf("-c", "demo.one=1", "config", "--get", "demo.one"),
                arrayOf(
                    "-c", "demo.multi=first",
                    "-c", "demo.multi=second",
                    "config", "--get", "demo.multi"
                ),
                arrayOf(
                    "-c", "demo.multi=first",
                    "-c", "demo.multi=second",
                    "config", "--get-all", "demo.multi"
                ),
                arrayOf("-c", "demo.space=value with spaces", "config", "--get", "demo.space"),
                arrayOf("-c", "user.name=CLI Override", "config", "--get", "user.name"),
                arrayOf("--no-pager", "config", "--get", "user.name"),
                arrayOf(
                    "-C", repo.toString(),
                    "--no-pager",
                    "config", "--get", "user.name"
                )
            )
            for (args in cases) {
                val gitResult = runGit(root, *args, environment = env)
                val kgitResult = runKg(root, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertContentEquals(
                    gitResult.stdout,
                    kgitResult.stdout,
                    args.joinToString(" ")
                )
            }

            // Command-line values appear as command-scope layers last in --list.
            val listArgs = arrayOf(
                "-c", "demo.one=1",
                "-c", "user.name=CLI Override",
                "config", "--list", "--show-origin", "--show-scope"
            )
            val gitList = runGit(repo, *listArgs, environment = env)
            val kgitList = runKg(repo, *listArgs, env = env)
            assertEquals(gitList.exitCode, kgitList.exitCode, kgitList.stderr)
            assertContentEquals(gitList.stdout, kgitList.stdout)
            assertTrue(kgitList.stdoutText().contains("command\tcommand line:\tdemo.one=1"))

            val gitOrigin = runGit(
                repo,
                "-c", "user.name=CLI Override",
                "config", "--get", "--show-origin", "user.name",
                environment = env
            )
            val kgitOrigin = runKg(
                repo,
                "-c", "user.name=CLI Override",
                "config", "--get", "--show-origin", "user.name",
                env = env
            )
            assertEquals(gitOrigin.exitCode, kgitOrigin.exitCode)
            assertContentEquals(gitOrigin.stdout, kgitOrigin.stdout)

            // GIT_CONFIG_COUNT / KEY_* / VALUE_* behave like -c with lower precedence.
            val envOverrides = env + mapOf(
                "GIT_CONFIG_COUNT" to "2",
                "GIT_CONFIG_KEY_0" to "env.one",
                "GIT_CONFIG_VALUE_0" to "from-env",
                "GIT_CONFIG_KEY_1" to "env.two",
                "GIT_CONFIG_VALUE_1" to "second"
            )
            for (args in listOf(
                arrayOf("config", "--get", "env.one"),
                arrayOf("config", "--get", "env.two"),
                arrayOf("config", "--get-all", "env.one"),
                arrayOf(
                    "config", "--list", "--show-origin", "--show-scope"
                ),
                arrayOf("-c", "env.one=from-cli", "config", "--get-all", "env.one")
            )) {
                val gitResult = runGit(repo, *args, environment = envOverrides)
                val kgitResult = runKg(repo, *args, env = envOverrides)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertContentEquals(
                    gitResult.stdout,
                    kgitResult.stdout,
                    args.joinToString(" ")
                )
            }

            // Invalid environment counts fail with the same exit code.
            for (bad in listOf(
                mapOf("GIT_CONFIG_COUNT" to "not-a-number"),
                mapOf("GIT_CONFIG_COUNT" to "1"),
                mapOf(
                    "GIT_CONFIG_COUNT" to "1",
                    "GIT_CONFIG_KEY_0" to "env.one"
                ),
                mapOf(
                    "GIT_CONFIG_COUNT" to "1",
                    "GIT_CONFIG_VALUE_0" to "value"
                ),
                mapOf("GIT_CONFIG_COUNT" to "-1")
            )) {
                val gitResult = runGit(repo, "config", "--get", "env.one", environment = env + bad)
                val kgitResult = runKg(repo, "config", "--get", "env.one", env = env + bad)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    "bad environment $bad: ${kgitResult.stderr}"
                )
            }

            // The override reaches commands, not only config reads.
            Files.writeString(repo.resolve("override.txt"), "override\n")
            assertEquals(0, runKg(repo, "add", "override.txt", env = env).exitCode)
            val commit = runKg(
                repo,
                "-c", "user.name=CLI Author",
                "-c", "user.email=cli-author@example.com",
                "commit", "-q", "-m", "with override",
                env = env
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            assertEquals(
                "CLI Author\u0000cli-author@example.com",
                git(repo, "log", "-1", "--format=%an%x00%ae").trim()
            )
        }
    }

    @Test
    fun versionAndBareGlobalOptionsMatchGit() {
        requireGit()
        withTempDir { root ->
            val shortVersion = runKg(root, "-v")
            val longVersion = runKg(root, "--version")
            assertEquals(0, shortVersion.exitCode)
            assertEquals(0, longVersion.exitCode)
            assertTrue(shortVersion.stdoutText().startsWith("kgit version "))
            assertEquals(longVersion.stdoutText(), shortVersion.stdoutText())

            val bare = root.resolve("bare.git")
            git(root, "init", "-q", "--bare", bare.toString())
            // From inside the bare repository.
            val gitInside = runGit(bare, "--bare", "rev-parse", "--is-bare-repository")
            val kgitInside = runKg(bare, "--bare", "rev-parse", "--is-bare-repository")
            assertEquals(gitInside.exitCode, kgitInside.exitCode, kgitInside.stderr)
            assertEquals(gitInside.stdoutText(), kgitInside.stdoutText())

            // --bare uses the -C-selected directory as the Git directory.
            val gitSelected = runGit(root, "-C", "bare.git", "--bare", "rev-parse", "--is-bare-repository")
            val kgitSelected = runKg(root, "-C", "bare.git", "--bare", "rev-parse", "--is-bare-repository")
            assertEquals(gitSelected.exitCode, kgitSelected.exitCode, kgitSelected.stderr)
            assertEquals(gitSelected.stdoutText(), kgitSelected.stdoutText())

            // A working tree root is not itself a Git directory.
            val repo = initRepo(root)
            val gitWrong = runGit(repo, "--bare", "rev-parse", "--is-bare-repository")
            val kgitWrong = runKg(repo, "--bare", "rev-parse", "--is-bare-repository")
            assertEquals(gitWrong.exitCode, kgitWrong.exitCode)
            assertEquals(gitWrong.exitCode, 128)

            // --no-pager is accepted even when no pager is involved.
            val gitNoPager = runGit(repo, "--no-pager", "rev-parse", "--git-dir")
            val kgitNoPager = runKg(repo, "--no-pager", "rev-parse", "--git-dir")
            assertEquals(gitNoPager.exitCode, kgitNoPager.exitCode, kgitNoPager.stderr)
            assertEquals(gitNoPager.stdoutText(), kgitNoPager.stdoutText())
        }
    }
}
