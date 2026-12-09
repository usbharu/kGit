package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.fs.NioFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.IgnoreRules
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

@MutationTest
class JvmGitConfigIntegrationTest {
    private data class TestHost(val home: Path) {
        val environment: Map<String, String> = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to home.resolve(".config").toString(),
            "GIT_CONFIG_NOSYSTEM" to "1"
        )
        val jvm: JvmHostEnvironment = JvmHostEnvironment(environment = environment)
    }

    private data class GitResult(val exitCode: Int, val stdout: String, val stderr: String)

    @Test
    fun globalIncludesAndIncludeIfMatchGitIdentityResolution() {
        requireGit()
        withTempDirectory { root ->
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            val other = root.resolve("other")
            Files.createDirectories(repo)
            Files.createDirectories(other)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)
            git(other, "init", "-q", "-b", "main", environment = host.environment)

            // include.path is relative to the including file, so this also
            // exercises resolution below $HOME.
            Files.createDirectories(host.home.resolve("conf"))
            Files.writeString(
                host.home.resolve("conf/identity.inc"),
                """
                [user]
                    name = Included Name
                    email = included@example.com
                """.trimIndent() + "\n"
            )
            Files.writeString(
                host.home.resolve("conditional.inc"),
                """
                [user]
                    name = Conditional Name
                    email = conditional@example.com
                """.trimIndent() + "\n"
            )
            Files.writeString(
                host.home.resolve("case-insensitive.inc"),
                """
                [user]
                    name = Case Name
                    email = case@example.com
                """.trimIndent() + "\n"
            )

            val repoPath = repo.toRealPath().toString().replace('\\', '/')
            val gitDir = "$repoPath/.git"
            Files.writeString(
                host.home.resolve(".gitconfig"),
                """
                [user]
                    name = Global Name
                    email = global@example.com
                [include]
                    path = conf/identity.inc
                [includeIf "gitdir:$repoPath/"]
                    path = conditional.inc
                [includeIf "gitdir/i:${gitDir.uppercase()}"]
                    path = case-insensitive.inc
                """.trimIndent() + "\n"
            )

            val expectedAuthor = git(
                repo,
                "var",
                "GIT_AUTHOR_IDENT",
                environment = host.environment
            )
            assertTrue(
                expectedAuthor.startsWith("Case Name <case@example.com>"),
                expectedAuthor
            )
            val expectedCommitter = git(
                repo,
                "var",
                "GIT_COMMITTER_IDENT",
                environment = host.environment
            )
            assertTrue(
                expectedCommitter.startsWith("Case Name <case@example.com>"),
                expectedCommitter
            )

            val repository = JvmRepository.open(repo, host = host.jvm)
            val resolver = IdentityResolver(
                repository.config,
                host.environment,
                nowEpochSeconds = 1_700_000_000,
                localOffsetMinutes = 0
            )
            val identities = runUnderTest { resolver.resolveIdentities() }
            assertEquals("Case Name", identities.author.name)
            assertEquals("case@example.com", identities.author.email)
            assertEquals("Case Name", identities.committer.name)
            assertEquals("case@example.com", identities.committer.email)

            // A repository the condition does not match must not see the
            // conditional identity.
            val otherRepository = JvmRepository.open(other, host = host.jvm)
            val otherResolver = IdentityResolver(
                otherRepository.config,
                host.environment,
                nowEpochSeconds = 1_700_000_000,
                localOffsetMinutes = 0
            )
            val otherIdentity = runUnderTest { otherResolver.resolveCommitter() }
            assertEquals("Included Name", otherIdentity.name)
            assertEquals("included@example.com", otherIdentity.email)
        }
    }

    @Test
    fun xdgAndHomeGlobalConfigsUseGitPrecedence() {
        requireGit()
        withTempDirectory { root ->
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            Files.createDirectories(repo)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)

            Files.createDirectories(host.home.resolve(".config/git"))
            Files.writeString(
                host.home.resolve(".config/git/config"),
                """
                [user]
                    name = XDG Name
                    email = xdg@example.com
                """.trimIndent() + "\n"
            )
            Files.writeString(
                host.home.resolve(".gitconfig"),
                """
                [user]
                    email = home@example.com
                """.trimIndent() + "\n"
            )

            val expected = git(repo, "var", "GIT_AUTHOR_IDENT", environment = host.environment)
            assertTrue(expected.startsWith("XDG Name <home@example.com>"), expected)

            val repository = JvmRepository.open(repo, host = host.jvm)
            val resolver = IdentityResolver(
                repository.config,
                host.environment,
                nowEpochSeconds = 1_700_000_000,
                localOffsetMinutes = 0
            )
            val identity = runUnderTest { resolver.resolveCommitter() }
            assertEquals("XDG Name", identity.name)
            assertEquals("home@example.com", identity.email)
        }
    }

    @Test
    fun includeCyclesAndMissingFilesDoNotBreakConfigurationLoading() {
        requireGit()
        withTempDirectory { root ->
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            Files.createDirectories(repo)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)

            Files.writeString(host.home.resolve("loop-a.inc"), "[include]\n\tpath = loop-b.inc\n")
            Files.writeString(host.home.resolve("loop-b.inc"), "[include]\n\tpath = loop-a.inc\n")
            Files.writeString(
                host.home.resolve(".gitconfig"),
                """
                [include]
                    path = loop-a.inc
                [include]
                    path = missing.inc
                [user]
                    name = Cycle Safe
                    email = cycle@example.com
                """.trimIndent() + "\n"
            )

            val repository = JvmRepository.open(repo, host = host.jvm)
            val resolver = IdentityResolver(
                repository.config,
                host.environment,
                nowEpochSeconds = 1_700_000_000,
                localOffsetMinutes = 0
            )
            val identity = runUnderTest { resolver.resolveCommitter() }
            assertEquals("Cycle Safe", identity.name)
            assertEquals("cycle@example.com", identity.email)
        }
    }

    @Test
    fun defaultGlobalIgnoreFileIsUsedByJvmRepositories() {
        requireGit()
        withTempDirectory { root ->
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            val repository = JvmRepository.init(repo, host = host.jvm)

            Files.createDirectories(host.home.resolve(".config/git"))
            Files.writeString(
                host.home.resolve(".config/git/ignore"),
                "*.log\n!keep.log\n"
            )
            Files.writeString(repo.resolve("notes.log"), "ignored\n")
            Files.writeString(repo.resolve("keep.log"), "kept\n")
            Files.writeString(repo.resolve("notes.txt"), "kept\n")

            val reopened = JvmRepository.open(repo, host = host.jvm)
            // Mirrors the CLI, which passes only the reader and home directory;
            // the JVM reader itself reports XDG_CONFIG_HOME.
            val rules = IgnoreRules(
                reopened.gitDir,
                reopened.workTree!!,
                reopened.config,
                reopened.externalFileReader,
                reopened.homeDirectory
            )
            assertTrue(runUnderTest { rules.isIgnored("notes.log", isDirectory = false) })
            assertTrue(runUnderTest { rules.isIgnored("sub/notes.log", isDirectory = false) })
            assertFalse(runUnderTest { rules.isIgnored("keep.log", isDirectory = false) })
            assertFalse(runUnderTest { rules.isIgnored("notes.txt", isDirectory = false) })

            val gitCheck = runGit(
                repo,
                "check-ignore",
                "-q",
                "notes.log",
                environment = host.environment
            )
            assertEquals(0, gitCheck.exitCode, gitCheck.stderr)
        }
    }

    @Test
    fun gitCliReadsNonUtf8ValueAfterUnrelatedConfigEdit() {
        requireGit()
        withTempDirectory { root ->
            val configPath = root.resolve("config")
            Files.write(
                configPath,
                "[x]\n\ty=".encodeToByteArray() +
                    byteArrayOf(0xFF.toByte()) +
                    "\n\tother = old\n".encodeToByteArray()
            )

            val store = NioFileStore(root)
            val config = GitConfig.load(store, "config")
            runUnderTest {
                config.setString("x", null, "other", "value")
                config.save(store, "config")
            }

            val rawValue = runGitBytes(
                root,
                "config",
                "--file",
                configPath.toString(),
                "--get",
                "x.y",
                environment = emptyMap()
            )
            assertEquals(0, rawValue.exitCode, rawValue.stderr.decodeToString())
            assertContentEquals(
                byteArrayOf(0xFF.toByte(), '\n'.code.toByte()),
                rawValue.stdout
            )
            assertEquals(
                "value\n",
                git(
                    root,
                    "config",
                    "--file",
                    configPath.toString(),
                    "--get",
                    "x.other",
                    environment = emptyMap()
                )
            )
        }
    }

    @Test
    fun jvmInitWritesPlatformCaseSettings() {
        assumeTrue(
            System.getProperty("os.name").orEmpty().let {
                it.startsWith("Mac", ignoreCase = true) ||
                    it.contains("Darwin", ignoreCase = true) ||
                    it.startsWith("Windows", ignoreCase = true)
            },
            "Git only writes these settings on macOS and Windows"
        )
        withTempDirectory { root ->
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repository = runUnderTest { JvmRepository.init(root.resolve("repo"), host = host.jvm) }
            val config = GitConfig.load(repository.gitDir, "config")

            assertEquals(true, config.getBoolean("core", null, "ignorecase"))
            if (host.jvm.isMac) {
                assertEquals(true, config.getBoolean("core", null, "precomposeunicode"))
            }
        }
    }

    @Test
    fun commonInitProbesTheFilesystemForCaseSettings() {
        assumeTrue(
            System.getProperty("os.name").orEmpty().let {
                it.startsWith("Mac", ignoreCase = true) ||
                    it.contains("Darwin", ignoreCase = true) ||
                    it.startsWith("Windows", ignoreCase = true)
            },
            "The probe only reports these settings on macOS and Windows"
        )
        withTempDirectory { root ->
            val gitDir = root.resolve(".git")
            val workTree = root
            runUnderTest { Repository.init(NioFileStore(gitDir), NioFileStore(workTree)) }
            val config = GitConfig.load(NioFileStore(gitDir), "config")
            assertEquals(true, config.getBoolean("core", null, "ignorecase"))
            if (JvmHostEnvironment().isMac) {
                assertEquals(true, config.getBoolean("core", null, "precomposeunicode"))
            }
        }
    }

    private data class GitBytesResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: ByteArray
    )

    private fun gitProcess(
        directory: Path,
        args: Array<out String>,
        environment: Map<String, String>
    ): ProcessBuilder {
        val builder = ProcessBuilder(listOf("git") + args)
        builder.directory(directory.toFile())
        builder.environment().apply {
            keys.filter {
                it.startsWith("GIT_CONFIG_") ||
                    it.startsWith("GIT_AUTHOR_") ||
                    it.startsWith("GIT_COMMITTER_") ||
                    it == "EMAIL"
            }.forEach(::remove)
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
            putAll(environment)
        }
        return builder
    }

    private fun runGit(
        directory: Path,
        vararg args: String,
        environment: Map<String, String>
    ): GitResult {
        val bytes = runGitBytes(directory, *args, environment = environment)
        return GitResult(
            bytes.exitCode,
            bytes.stdout.decodeToString(),
            bytes.stderr.decodeToString()
        )
    }

    private fun runGitBytes(
        directory: Path,
        vararg args: String,
        environment: Map<String, String>
    ): GitBytesResult {
        val process = gitProcess(directory, args, environment).start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes()
        val exitCode = process.waitFor()
        return GitBytesResult(exitCode, stdout, stderr)
    }

    private fun git(
        directory: Path,
        vararg args: String,
        environment: Map<String, String>
    ): String {
        val result = runGit(directory, *args, environment = environment)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
        return result.stdout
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
        val directory = Files.createTempDirectory("kgit-config-test-")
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
}
