package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Behavioural comparison between `kgit config` and `git config`.
 *
 * Each test gives both programs the same isolated HOME/XDG directory, so
 * differences in output, exit codes or files written point at a real
 * compatibility bug rather than at the developer's own configuration.
 */
@MutationTest
class CliConfigInteropTest {
    @Test
    fun localSetGetAddAndUnsetMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)

            val set = runKg(repo, "config", "demo.name", "kGit Value", env = env)
            assertEquals(0, set.exitCode, set.stderr)
            assertEquals("", set.stderr)
            assertConfigMatchesGit(repo, env, "--get", "demo.name")
            assertConfigMatchesGit(repo, env, "demo.name")

            // A value written by git is readable through the same lookup.
            git(repo, "config", "demo.value", "from git")
            assertConfigMatchesGit(repo, env, "--get", "demo.value")

            assertEquals(
                0,
                runKg(repo, "config", "--add", "demo.multi", "one", env = env).exitCode
            )
            assertEquals(
                0,
                runKg(repo, "config", "--add", "demo.multi", "two", env = env).exitCode
            )
            assertConfigMatchesGit(repo, env, "--get-all", "demo.multi")
            assertConfigMatchesGit(repo, env, "--list")
            assertConfigMatchesGit(repo, env, "--list", "--name-only")

            assertEquals(
                0,
                runKg(repo, "config", "--unset", "demo.value", env = env).exitCode
            )
            val missing = runKg(repo, "config", "--get", "demo.value", env = env)
            assertEquals(1, missing.exitCode)
            assertEquals("", missing.stdoutText())

            assertEquals(
                0,
                runKg(repo, "config", "--unset-all", "demo.multi", env = env).exitCode
            )
            val allMissing = runKg(repo, "config", "--get-all", "demo.multi", env = env)
            assertEquals(1, allMissing.exitCode)
            assertEquals("", allMissing.stdoutText())

            assertConfigMatchesGit(repo, env, "--list")
        }
    }

    @Test
    fun booleanIntegerAndPathTypesMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val env = isolatedEnv(home, Files.createDirectories(root.resolve("xdg")))
            val repo = initRepo(root)

            git(repo, "config", "types.yes", "yes")
            git(repo, "config", "types.no", "NO")
            git(repo, "config", "types.empty", "")
            git(repo, "config", "types.two", "2")
            git(repo, "config", "types.kilo", "2k")
            git(repo, "config", "types.hex", "0x10")
            git(repo, "config", "types.octal", "010")
            git(repo, "config", "types.negative", "-3")
            git(repo, "config", "types.path", "~/data")

            assertConfigMatchesGit(repo, env, "--bool", "types.yes")
            assertConfigMatchesGit(repo, env, "--bool", "types.no")
            assertConfigMatchesGit(repo, env, "--bool", "types.empty")
            assertConfigMatchesGit(repo, env, "--bool", "types.two")
            assertConfigMatchesGit(repo, env, "--int", "types.kilo")
            assertConfigMatchesGit(repo, env, "--int", "types.hex")
            assertConfigMatchesGit(repo, env, "--int", "types.octal")
            assertConfigMatchesGit(repo, env, "--int", "types.negative")
            assertConfigMatchesGit(repo, env, "--path", "types.path")
            assertConfigMatchesGit(repo, env, "--type=bool", "types.yes")
            assertConfigMatchesGit(repo, env, "--type=int", "types.kilo")
            assertConfigMatchesGit(repo, env, "--type=path", "types.path")

            git(repo, "config", "types.badBool", "maybe")
            git(repo, "config", "types.badInt", "12x")
            assertConfigMatchesGit(repo, env, "--bool", "types.badBool")
            assertConfigMatchesGit(repo, env, "--int", "types.badInt")

            // Unlike --get, --list skips values that do not convert.
            val typeFile = root.resolve("types.cfg")
            Files.writeString(
                typeFile,
                "[flags]\n\tyes = yes\n\tbare\n\tzero = 0\n\tbad = maybe\n\tkilo = 2k\n"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", typeFile.toString(),
                "--list", "--bool"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", typeFile.toString(),
                "--list", "--int"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", typeFile.toString(),
                "--list", "--int", "--name-only"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", typeFile.toString(),
                "--list", "--path"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", typeFile.toString(),
                "--get-regexp", "--name-only", "--bool", "flags\\."
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", typeFile.toString(),
                "--get-regexp", "--name-only", "--int", "flags\\."
            )

            val pathFile = root.resolve("pathbare.cfg")
            Files.writeString(pathFile, "[c]\n\tbare\n\tempty =\n")
            assertConfigMatchesGit(
                repo,
                env,
                "--file", pathFile.toString(),
                "--path", "c.bare"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", pathFile.toString(),
                "--path", "c.empty"
            )
        }
    }

    @Test
    fun globalConfigReadsAndWritesMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val homeConfig = home.resolve(".gitconfig")
            val env = isolatedEnv(home, xdg)
            val gitEnv = env + ("GIT_CONFIG_GLOBAL" to homeConfig.toString())
            val repo = initRepo(root)

            assertEquals(
                0,
                runKg(repo, "config", "--global", "global.name", "kGit Global", env = env)
                    .exitCode
            )
            assertTrue(Files.isRegularFile(homeConfig), "kgit did not create ~/.gitconfig")
            assertEquals(
                "kGit Global\n",
                runGit(repo, "config", "--global", "--get", "global.name", environment = gitEnv)
                    .stdoutText()
            )

            val gitGlobal = runGit(
                repo,
                "config", "--global", "global.email", "git@example.com",
                environment = gitEnv
            )
            assertEquals(0, gitGlobal.exitCode, gitGlobal.stderr)
            assertEquals(
                "git@example.com\n",
                runKg(repo, "config", "--global", "--get", "global.email", env = env).stdoutText()
            )

            // GIT_CONFIG_GLOBAL replaces both XDG and HOME files.
            val custom = root.resolve("custom-global")
            val customEnv = env + ("GIT_CONFIG_GLOBAL" to custom.toString())
            assertEquals(
                0,
                runKg(repo, "config", "--global", "custom.key", "value", env = customEnv).exitCode
            )
            assertTrue(Files.isRegularFile(custom), "kgit did not create GIT_CONFIG_GLOBAL")
            assertEquals(
                "value\n",
                runGit(repo, "config", "--global", "--get", "custom.key", environment = customEnv)
                    .stdoutText()
            )

            assertConfigMatchesGit(
                repo,
                gitEnv,
                "--global",
                "--list"
            )
            assertConfigMatchesGit(
                repo,
                gitEnv,
                "--global",
                "--list", "--show-origin", "--show-scope"
            )

            // GIT_CONFIG_GLOBAL=/dev/null is Git's idiomatic "no global
            // config" spelling; it must behave as an empty readable file.
            if (Files.exists(Path.of("/dev/null"))) {
                val nullEnv = env + ("GIT_CONFIG_GLOBAL" to "/dev/null")
                assertConfigMatchesGit(repo, nullEnv, "--global", "--get", "global.name")
                assertConfigMatchesGit(repo, nullEnv, "--global", "--list")
            }
        }
    }

    @Test
    fun xdgAndHomeGlobalFilesAreBothReadInGitOrder() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            Files.createDirectories(xdg.resolve("git"))
            Files.writeString(xdg.resolve("git/config"), "[layer]\n\tkey = xdg\n\txdgOnly = yes\n")
            Files.writeString(home.resolve(".gitconfig"), "[layer]\n\tkey = home\n")
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)

            val clean = runGitWithoutGlobalOverride(repo, env, "config", "--list")
            val kgit = runKg(repo, "config", "--list", env = env)
            assertEquals(clean.exitCode, kgit.exitCode, kgit.stderr)
            assertContentEquals(clean.stdout, kgit.stdout)
            assertConfigMatchesGitWithoutGlobalOverride(repo, env, "--get", "layer.key")
            assertConfigMatchesGitWithoutGlobalOverride(repo, env, "--get", "layer.xdgOnly")

            // Writes still target ~/.gitconfig even when XDG provided values.
            assertEquals(
                0,
                runKg(repo, "config", "--global", "layer.written", "home", env = env).exitCode
            )
            assertTrue(Files.readString(home.resolve(".gitconfig")).contains("written"))
            assertFalse(Files.readString(xdg.resolve("git/config")).contains("written"))

            // With XDG_CONFIG_HOME unset, Git falls back to ~/.config/git/config.
            val fallbackHome = Files.createDirectories(root.resolve("fallback-home"))
            val configDir = Files.createDirectories(fallbackHome.resolve(".config/git"))
            Files.writeString(configDir.resolve("config"), "[fallback]\n\tkey = default\n")
            val fallbackEnv = mapOf(
                "HOME" to fallbackHome.toString(),
                "XDG_CONFIG_HOME" to "",
                "GIT_CONFIG_NOSYSTEM" to "1"
            )
            val fallbackGit = runGitWithoutGlobalOverride(
                repo,
                fallbackEnv,
                "config", "--list"
            )
            val fallbackKgit = runKg(repo, "config", "--list", env = fallbackEnv)
            assertEquals(fallbackGit.exitCode, fallbackKgit.exitCode, fallbackKgit.stderr)
            assertContentEquals(fallbackGit.stdout, fallbackKgit.stdout)
            assertConfigMatchesGitWithoutGlobalOverride(
                repo,
                fallbackEnv,
                "--get", "fallback.key"
            )
        }
    }

    @Test
    fun systemConfigAndLayerPrecedenceMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val system = root.resolve("system.gitconfig")
            Files.writeString(
                system,
                "[layer]\n\tkey = system\n\tsystemOnly = yes\n"
            )
            val env = isolatedEnv(home, xdg) + mapOf(
                "GIT_CONFIG_NOSYSTEM" to "",
                "GIT_CONFIG_SYSTEM" to system.toString()
            )
            val repo = initRepo(root)
            git(repo, "config", "layer.key", "local")

            assertConfigMatchesGit(repo, env, "--system", "--get", "layer.systemOnly")
            assertConfigMatchesGit(repo, env, "--system", "--list")
            assertConfigMatchesGit(
                repo,
                env,
                "--system", "--list", "--show-origin", "--show-scope"
            )
            assertConfigMatchesGit(repo, env, "--get", "layer.key")
            assertConfigMatchesGit(repo, env, "--get-all", "layer.key")
            assertConfigMatchesGit(repo, env, "--list")
        }
    }

    @Test
    fun fileScopeReadsWritesAndPreservesNonUtf8Bytes() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val env = isolatedEnv(home, Files.createDirectories(root.resolve("xdg")))
            val repo = initRepo(root)
            val configFile = root.resolve("custom.cfg")

            assertEquals(
                0,
                runKg(
                    repo,
                    "config",
                    "--file", configFile.toString(),
                    "file.key", "kgit",
                    env = env
                ).exitCode
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", configFile.toString(),
                "--get", "file.key"
            )
            git(repo, "config", "--file", configFile.toString(), "file.git", "git")
            assertConfigMatchesGit(
                repo,
                env,
                "--file", configFile.toString(),
                "--list"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", configFile.toString(),
                "--list", "--show-origin", "--show-scope"
            )

            // A BOM and a non-UTF-8 value must survive editing another key.
            val rawConfig = root.resolve("raw.cfg")
            val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                "[keep]\n\traw = ".encodeToByteArray() +
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                "\n[edited]\n\tvalue = old\n".encodeToByteArray()
            Files.write(rawConfig, original)

            val edit = runKg(
                repo,
                "config",
                "--file", rawConfig.toString(),
                "edited.value", "new",
                env = env
            )
            assertEquals(0, edit.exitCode, edit.stderr)
            val saved = Files.readAllBytes(rawConfig)
            assertTrue(
                saved.size >= 3 &&
                    saved[0] == 0xEF.toByte() &&
                    saved[1] == 0xBB.toByte() &&
                    saved[2] == 0xBF.toByte(),
                "BOM was dropped"
            )
            assertTrue(saved.containsByte(0xFF.toByte()), "non-UTF-8 value was rewritten")
            assertTrue(saved.containsByte(0xFE.toByte()), "non-UTF-8 value was rewritten")
            assertEquals(
                0,
                runGit(repo, "config", "--file", rawConfig.toString(), "--list")
                    .exitCode,
                "git no longer accepts the edited file"
            )

            val missing = root.resolve("missing.cfg")
            assertConfigMatchesGit(
                repo,
                env,
                "--file", missing.toString(),
                "--get", "file.key"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--file", missing.toString(),
                "--list"
            )
        }
    }

    @Test
    fun multipleValuesUnsetExitCodesMatchGitRepositories() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val env = isolatedEnv(home, Files.createDirectories(root.resolve("xdg")))
            val kgitRepo = initRepo(root, "kgit-repo")
            val gitRepo = initRepo(root, "git-repo")
            for (repo in listOf(kgitRepo, gitRepo)) {
                git(repo, "config", "--add", "multi.key", "one")
                git(repo, "config", "--add", "multi.key", "two")
            }
            val before = Files.readAllBytes(kgitRepo.resolve(".git/config"))

            val kgitUnset = runKg(kgitRepo, "config", "--unset", "multi.key", env = env)
            val gitUnset = runGit(gitRepo, "config", "--unset", "multi.key")
            assertEquals(5, gitUnset.exitCode)
            assertEquals(gitUnset.exitCode, kgitUnset.exitCode)
            assertContentEquals(
                before,
                Files.readAllBytes(kgitRepo.resolve(".git/config")),
                "kgit --unset modified a key with multiple values"
            )

            val kgitAll = runKg(kgitRepo, "config", "--unset-all", "multi.key", env = env)
            val gitAll = runGit(gitRepo, "config", "--unset-all", "multi.key")
            assertEquals(0, gitAll.exitCode)
            assertEquals(gitAll.exitCode, kgitAll.exitCode)
            assertEquals(
                runGit(gitRepo, "config", "--list").stdoutText(),
                runKg(kgitRepo, "config", "--list", env = env).stdoutText()
            )

            val kgitMissing = runKg(kgitRepo, "config", "--unset", "multi.key", env = env)
            val gitMissing = runGit(gitRepo, "config", "--unset", "multi.key")
            assertEquals(5, gitMissing.exitCode)
            assertEquals(gitMissing.exitCode, kgitMissing.exitCode)
        }
    }

    @Test
    fun renameAndRemoveSectionMatchGitRepositories() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val env = isolatedEnv(home, Files.createDirectories(root.resolve("xdg")))
            val kgitRepo = initRepo(root, "kgit-repo")
            val gitRepo = initRepo(root, "git-repo")
            val sections = "[a]\n\tfirst = 1\n[a \"Sub\"]\n\tsecond = 2\n[target]\n\tthird = 3\n"
            for (repo in listOf(kgitRepo, gitRepo)) {
                appendConfig(repo, sections)
            }

            assertEquals(
                0,
                runKg(kgitRepo, "config", "--rename-section", "a", "renamed", env = env).exitCode
            )
            assertEquals(
                0,
                runGit(gitRepo, "config", "--rename-section", "a", "renamed").exitCode
            )
            assertEquals(
                readConfig(gitRepo),
                readConfig(kgitRepo),
                "--rename-section produced a different file"
            )

            assertEquals(
                0,
                runKg(
                    kgitRepo,
                    "config", "--rename-section", "a.Sub", "other.Child",
                    env = env
                ).exitCode
            )
            assertEquals(
                0,
                runGit(gitRepo, "config", "--rename-section", "a.Sub", "other.Child").exitCode
            )
            assertEquals(
                readConfig(gitRepo),
                readConfig(kgitRepo),
                "subsection rename produced a different file"
            )

            assertEquals(
                0,
                runKg(kgitRepo, "config", "--remove-section", "target", env = env).exitCode
            )
            assertEquals(
                0,
                runGit(gitRepo, "config", "--remove-section", "target").exitCode
            )
            assertEquals(readConfig(gitRepo), readConfig(kgitRepo))

            val kgitMissing = runKg(
                kgitRepo,
                "config", "--remove-section", "missing",
                env = env
            )
            val gitMissing = runGit(gitRepo, "config", "--remove-section", "missing")
            assertEquals(128, gitMissing.exitCode)
            assertEquals(gitMissing.exitCode, kgitMissing.exitCode)
        }
    }

    @Test
    fun originsScopesAndNullTerminatedOutputMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val env = isolatedEnv(home, Files.createDirectories(root.resolve("xdg")))
            val repo = initRepo(root)
            appendConfig(repo, "[extra]\n\tbare\n\tempty =\n\tvalue = one\n\tvalue = two\n")

            assertConfigMatchesGit(repo, env, "--list", "--show-origin")
            assertConfigMatchesGit(repo, env, "--list", "--show-scope")
            assertConfigMatchesGit(
                repo,
                env,
                "--list", "--show-origin", "--show-scope"
            )
            assertConfigMatchesGit(repo, env, "--get", "--show-origin", "extra.value")
            assertConfigMatchesGit(repo, env, "--get-all", "--show-origin", "extra.value")
            assertConfigMatchesGit(
                repo,
                env,
                "--get", "--show-origin", "--default", "fallback", "missing.key"
            )

            assertConfigMatchesGit(repo, env, "--list", "-z")
            assertConfigMatchesGit(repo, env, "--list", "-z", "--name-only")
            assertConfigMatchesGit(repo, env, "--get", "-z", "extra.value")
            assertConfigMatchesGit(repo, env, "--get-all", "-z", "extra.value")
            assertConfigMatchesGit(repo, env, "--get-regexp", "-z", "^extra\\.")
            assertConfigMatchesGit(repo, env, "--list", "-z", "--show-origin")
            assertConfigMatchesGit(
                repo,
                env,
                "--list", "-z", "--show-origin", "--show-scope"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--get", "-z", "--show-origin", "--show-scope", "extra.value"
            )
            assertConfigMatchesGit(
                repo,
                env,
                "--get-all", "-z", "--show-origin", "--show-scope", "extra.value"
            )

            assertConfigMatchesGit(repo, env, "--get-regexp", "^EXTRA\\.")
            assertConfigMatchesGit(repo, env, "--get-regexp", "--name-only", "^extra\\.")
        }
    }

    @Test
    fun outsideRepositoryReadsGlobalAndRejectsLocalWrites() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val global = root.resolve("global.gitconfig")
            Files.writeString(global, "[outside]\n\tkey = global\n")
            val env = isolatedEnv(home, xdg) + ("GIT_CONFIG_GLOBAL" to global.toString())
            val directory = Files.createDirectories(root.resolve("plain"))

            assertConfigMatchesGit(directory, env, "--get", "outside.key")
            assertConfigMatchesGit(directory, env, "outside.key")
            assertConfigMatchesGit(directory, env, "--global", "--get", "outside.key")
            assertConfigMatchesGit(directory, env, "--list")

            val before = Files.readAllBytes(global)
            val kgitWrite = runKg(directory, "config", "outside.new", "value", env = env)
            val gitWrite = runGit(directory, "config", "outside.new", "value", environment = env)
            assertEquals(128, gitWrite.exitCode)
            assertEquals(gitWrite.exitCode, kgitWrite.exitCode)
            assertContentEquals(before, Files.readAllBytes(global))

            val kgitLocal = runKg(directory, "config", "--local", "--get", "outside.key", env = env)
            val gitLocal = runGit(
                directory,
                "config", "--local", "--get", "outside.key",
                environment = env
            )
            assertEquals(128, gitLocal.exitCode)
            assertEquals(gitLocal.exitCode, kgitLocal.exitCode)

            assertConfigMatchesGit(directory, env, "--default", "fallback", "--get", "missing.key")
            assertConfigMatchesGit(directory, env, "--bool", "--default", "yes", "missing.key")
        }
    }

    @Test
    fun malformedKeysAreRejectedWithoutTouchingTheFile() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val env = isolatedEnv(home, Files.createDirectories(root.resolve("xdg")))
            val repo = initRepo(root)
            val before = readConfig(repo)

            for (key in listOf("badkey", "section.", ".key", "section.1key", "sec_tion.key")) {
                val result = runKg(repo, "config", key, "value", env = env)
                assertEquals(128, result.exitCode, "key '$key' was accepted")
                assertEquals("", result.stdoutText())
                assertEquals(before, readConfig(repo), "key '$key' changed the config file")
            }
        }
    }

    private fun isolatedEnv(home: Path, xdg: Path): Map<String, String> = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to xdg.toString(),
        "GIT_CONFIG_NOSYSTEM" to "1"
    )

    private fun initRepo(root: Path, name: String = "repo"): Path {
        val repo = Files.createDirectories(root.resolve(name))
        git(repo, "init", "-q", "-b", "main")
        return repo
    }

    private fun appendConfig(repo: Path, text: String) {
        Files.writeString(
            repo.resolve(".git/config"),
            text,
            StandardOpenOption.APPEND
        )
    }

    private fun readConfig(repo: Path): String =
        Files.readString(repo.resolve(".git/config"))

    private fun assertConfigMatchesGit(
        directory: Path,
        env: Map<String, String>,
        vararg args: String
    ) {
        val full = arrayOf("config") + args
        val kgit = runKg(directory, *full, env = env)
        val git = runGit(directory, *full, environment = env)
        val command = args.joinToString(" ")
        assertEquals(
            git.exitCode,
            kgit.exitCode,
            "exit code differs for 'config $command': ${kgit.stderr}"
        )
        assertContentEquals(
            git.stdout,
            kgit.stdout,
            "stdout differs for 'config $command': ${kgit.stderr}"
        )
    }

    private fun assertConfigMatchesGitWithoutGlobalOverride(
        directory: Path,
        env: Map<String, String>,
        vararg args: String
    ) {
        val full = arrayOf("config") + args
        val kgit = runKg(directory, *full, env = env)
        val git = runGitWithoutGlobalOverride(directory, env, *full)
        val command = args.joinToString(" ")
        assertEquals(
            git.exitCode,
            kgit.exitCode,
            "exit code differs for 'config $command': ${kgit.stderr}"
        )
        assertContentEquals(
            git.stdout,
            kgit.stdout,
            "stdout differs for 'config $command': ${kgit.stderr}"
        )
    }

    /**
     * Runs git without the shared helper's `GIT_CONFIG_GLOBAL` override, which
     * would otherwise hide the XDG and HOME global files.
     */
    private fun runGitWithoutGlobalOverride(
        directory: Path,
        environment: Map<String, String>,
        vararg args: String
    ): GitResult {
        val builder = ProcessBuilder(listOf("git") + args)
        builder.directory(directory.toFile())
        builder.environment().apply {
            remove("GIT_DIR")
            remove("GIT_WORK_TREE")
            remove("GIT_INDEX_FILE")
            remove("GIT_OBJECT_DIRECTORY")
            remove("GIT_ALTERNATE_OBJECT_DIRECTORIES")
            remove("GIT_CONFIG_GLOBAL")
            remove("GIT_CONFIG_SYSTEM")
            remove("XDG_CONFIG_HOME")
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
            putAll(environment)
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun ByteArray.containsByte(value: Byte): Boolean = any { it == value }
}
