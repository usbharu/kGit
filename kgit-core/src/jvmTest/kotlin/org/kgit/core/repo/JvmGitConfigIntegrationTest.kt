package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
    fun repositoryIncludesApplyInlineAndStayOutOfSavedConfig() {
        requireGit()
        withTempDirectory { root ->
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            Files.createDirectories(repo)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)

            Files.writeString(
                repo.resolve(".git/inc"),
                """
                [user]
                    name = Included Name
                [kgit]
                    order = included
                    includeWins = included
                    fromInclude = yes
                """.trimIndent() + "\n"
            )
            Files.writeString(
                repo.resolve(".git/config"),
                """
                [core]
                    repositoryformatversion = 0
                    filemode = true
                    bare = false
                [user]
                    name = Local Before
                    email = local@example.com
                [kgit]
                    order = local-before
                    includeWins = local-before
                [include]
                    path = inc
                [user]
                    name = Local After
                [kgit]
                    order = local-after
                """.trimIndent() + "\n"
            )

            // Git's view of the inline order.
            assertEquals(
                "Local After",
                git(repo, "config", "--get", "user.name", environment = host.environment).trim()
            )
            assertEquals(
                listOf("local-before", "included", "local-after"),
                git(repo, "config", "--get-all", "kgit.order", environment = host.environment)
                    .lineSequence().filter { it.isNotEmpty() }.toList()
            )
            assertEquals(
                "included",
                git(repo, "config", "--get", "kgit.includeWins", environment = host.environment).trim()
            )

            val repository = JvmRepository.open(repo, host = host.jvm)
            assertEquals(
                "Local After",
                runUnderTest { repository.config.getString("user", null, "name") }
            )
            assertEquals(
                listOf("local-before", "included", "local-after"),
                runUnderTest { repository.config.getAll("kgit", null, "order") }
            )
            assertEquals(
                "included",
                runUnderTest { repository.config.getString("kgit", null, "includeWins") }
            )
            assertEquals(
                "yes",
                runUnderTest { repository.config.getString("kgit", null, "fromInclude") }
            )

            runUnderTest { repository.config.setString("kgit", null, "added", "local-only") }
            runUnderTest { repository.saveConfig() }
            val saved = Files.readString(repo.resolve(".git/config"))
            assertTrue(saved.contains("path = inc"))
            assertTrue(saved.contains("added = local-only"))
            assertFalse(saved.contains("Included Name"))
            assertFalse(saved.contains("fromInclude"))
            assertEquals(
                "local-only",
                git(repo, "config", "--get", "kgit.added", environment = host.environment).trim()
            )
            assertEquals(
                "yes",
                git(repo, "config", "--get", "kgit.fromInclude", environment = host.environment).trim()
            )
            assertEquals(
                "included",
                git(repo, "config", "--get", "kgit.includeWins", environment = host.environment).trim()
            )
        }
    }

    @Test
    fun linkedWorktreeResolvesCommonConfigIncludes() {
        requireGit()
        withTempDirectory { rawRoot ->
            val root = rawRoot.toRealPath()
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            val linked = root.resolve("linked")
            Files.createDirectories(repo)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            git(repo, "add", "a.txt", environment = host.environment)
            git(
                repo,
                "-c", "user.name=Setup",
                "-c", "user.email=setup@example.com",
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "baseline",
                environment = host.environment
            )

            val configFile = repo.resolve(".git/config")
            Files.writeString(
                configFile,
                Files.readString(configFile) +
                    """
                    [include]
                        path = common.inc
                    [includeIf "gitdir:./worktrees/linked"]
                        path = conditional.inc
                    """.trimIndent() + "\n"
            )
            Files.writeString(
                repo.resolve(".git/common.inc"),
                "[kgit]\n\tfromCommon = yes\n\torder = common\n"
            )
            Files.writeString(
                repo.resolve(".git/conditional.inc"),
                "[kgit]\n\tfromConditional = linked\n"
            )
            git(
                repo,
                "worktree", "add", "-q", linked.toString(), "-b", "linked",
                environment = host.environment
            )

            assertEquals(
                "yes",
                git(linked, "config", "--get", "kgit.fromCommon", environment = host.environment).trim()
            )
            assertEquals(
                "linked",
                git(linked, "config", "--get", "kgit.fromConditional", environment = host.environment).trim()
            )

            val linkedRepository = JvmRepository.open(linked, host = host.jvm)
            assertEquals(
                "yes",
                runUnderTest { linkedRepository.config.getString("kgit", null, "fromCommon") }
            )
            assertEquals(
                "linked",
                runUnderTest { linkedRepository.config.getString("kgit", null, "fromConditional") }
            )
            assertEquals(
                "common",
                runUnderTest { linkedRepository.config.getString("kgit", null, "order") }
            )

            val mainRepository = JvmRepository.open(repo, host = host.jvm)
            assertEquals(
                "yes",
                runUnderTest { mainRepository.config.getString("kgit", null, "fromCommon") }
            )
            assertNull(
                runUnderTest { mainRepository.config.getString("kgit", null, "fromConditional") }
            )
        }
    }

    @Test
    fun worktreeConfigIncludesResolveAgainstPrivateWorktreeGitDir() {
        requireGit()
        withTempDirectory { rawRoot ->
            val root = rawRoot.toRealPath()
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            val linked = root.resolve("linked")
            Files.createDirectories(repo)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            git(repo, "add", "a.txt", environment = host.environment)
            git(
                repo,
                "-c", "user.name=Setup",
                "-c", "user.email=setup@example.com",
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "baseline",
                environment = host.environment
            )
            git(
                repo,
                "config",
                "extensions.worktreeConfig",
                "true",
                environment = host.environment
            )
            git(
                repo,
                "worktree",
                "add", "-q", linked.toString(), "-b", "linked",
                environment = host.environment
            )

            val mainGitDir = repo.resolve(".git").toRealPath()
            val linkedGitDir = Path.of(
                git(
                    linked,
                    "rev-parse",
                    "--absolute-git-dir",
                    environment = host.environment
                ).trim()
            )
            assertEquals(repo.resolve(".git/worktrees/linked").toRealPath(), linkedGitDir)

            Files.writeString(
                mainGitDir.resolve("main-inc.inc"),
                "[kgit]\n\tfromInclude = main\n"
            )
            Files.writeString(
                mainGitDir.resolve("main-cond.inc"),
                "[kgit]\n\tfromConditional = main\n"
            )
            Files.writeString(
                mainGitDir.resolve("config.worktree"),
                """
                [include]
                	path = main-inc.inc
                [includeIf "gitdir:$mainGitDir"]
                	path = main-cond.inc
                """.trimIndent() + "\n"
            )
            Files.writeString(
                linkedGitDir.resolve("linked-inc.inc"),
                "[kgit]\n\tfromInclude = linked\n"
            )
            Files.writeString(
                linkedGitDir.resolve("linked-cond.inc"),
                "[kgit]\n\tfromConditional = linked\n"
            )
            Files.writeString(
                linkedGitDir.resolve("config.worktree"),
                """
                [include]
                	path = linked-inc.inc
                [includeIf "gitdir:$linkedGitDir"]
                	path = linked-cond.inc
                """.trimIndent() + "\n"
            )

            for ((workTree, expected) in listOf(repo to "main", linked to "linked")) {
                assertEquals(
                    expected,
                    git(
                        workTree,
                        "config",
                        "--get",
                        "kgit.fromInclude",
                        environment = host.environment
                    ).trim(),
                    "$expected git include"
                )
                assertEquals(
                    expected,
                    git(
                        workTree,
                        "config",
                        "--get",
                        "kgit.fromConditional",
                        environment = host.environment
                    ).trim(),
                    "$expected git conditional include"
                )
                val repository = runUnderTest { JvmRepository.open(workTree, host = host.jvm) }
                assertEquals(
                    expected,
                    runUnderTest {
                        repository.config.getString("kgit", null, "fromInclude")
                    },
                    "$expected kGit include"
                )
                assertEquals(
                    expected,
                    runUnderTest {
                        repository.config.getString("kgit", null, "fromConditional")
                    },
                    "$expected kGit conditional include"
                )
            }
        }
    }

    @Test
    fun relativeGitDirIncludeConditionsPreserveTrailingSlashLikeGit() {
        requireGit()
        withTempDirectory { rawRoot ->
            val root = rawRoot.toRealPath()
            val host = TestHost(Files.createDirectories(root.resolve("home")))
            val repo = root.resolve("repo")
            val linked = root.resolve("linked")
            Files.createDirectories(repo)
            git(repo, "init", "-q", "-b", "main", environment = host.environment)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            git(repo, "add", "a.txt", environment = host.environment)
            git(
                repo,
                "-c", "user.name=Setup",
                "-c", "user.email=setup@example.com",
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "baseline",
                environment = host.environment
            )
            git(
                repo,
                "worktree",
                "add", "-q", linked.toString(), "-b", "linked",
                environment = host.environment
            )
            val configPath = repo.resolve(".git/config")
            Files.writeString(repo.resolve(".git/cond.inc"), "[kgit]\n\tmatched = yes\n")
            val baseConfig = Files.readString(configPath)

            for (pattern in listOf(
                "./",
                "./.",
                "./worktrees/",
                "./worktrees/linked/",
                "./worktrees/linked",
                "././worktrees/"
            )) {
                Files.writeString(
                    configPath,
                    baseConfig +
                        "[includeIf \"gitdir:$pattern\"]\n\tpath = cond.inc\n"
                )
                for ((workTree, label) in listOf(repo to "main", linked to "linked")) {
                    val gitValue = runGit(
                        workTree,
                        "config",
                        "--get",
                        "kgit.matched",
                        environment = host.environment
                    )
                    val expected = if (gitValue.exitCode == 0) gitValue.stdout.trim() else null
                    val repository = runUnderTest {
                        JvmRepository.open(workTree, host = host.jvm)
                    }
                    val actual = runUnderTest {
                        repository.config.getString("kgit", null, "matched")
                    }
                    assertEquals(
                        expected,
                        actual,
                        "pattern=$pattern target=$label"
                    )
                }
            }
        }
    }

    @Test
    fun emptyConfigEnvironmentVariablesDisableGlobalAndSystemLayers() {
        requireGit()
        withTempDirectory { rawRoot ->
            val root = rawRoot.toRealPath()
            val home = Files.createDirectories(root.resolve("home"))
            val repo = root.resolve("repo")
            Files.createDirectories(repo)
            val baseEnvironment = mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to home.resolve(".config").toString(),
                "GIT_CONFIG_NOSYSTEM" to "0"
            )
            git(repo, "init", "-q", "-b", "main", environment = baseEnvironment)
            Files.createDirectories(home.resolve(".config/git"))
            Files.writeString(
                home.resolve(".config/git/config"),
                "[kgit]\n\txdgOnly = yes\n[user]\n\temail = xdg@example.com\n"
            )
            Files.writeString(
                home.resolve(".gitconfig"),
                "[kgit]\n\thomeOnly = yes\n[user]\n\tname = Home Name\n"
            )
            val systemConfig = root.resolve("system.gitconfig")
            Files.writeString(
                systemConfig,
                "[kgit]\n\tsystemOnly = yes\n[user]\n\tname = System Name\n"
            )
            val env = baseEnvironment + ("GIT_CONFIG_SYSTEM" to systemConfig.toString())

            fun gitValue(environment: Map<String, String>, key: String): String? {
                val result = runGit(
                    repo,
                    "config",
                    "--get",
                    key,
                    environment = environment
                )
                return if (result.exitCode == 0) result.stdout.trim() else null
            }

            fun kgitValue(environment: Map<String, String>, key: String): String? {
                val repository = runUnderTest {
                    JvmRepository.open(
                        repo,
                        host = JvmHostEnvironment(environment = environment)
                    )
                }
                return runUnderTest {
                    val parts = key.split('.')
                    repository.config.getString(parts[0], null, parts[1])
                }
            }

            val cases = listOf(
                Triple(
                    "normal",
                    env,
                    mapOf(
                        "kgit.systemOnly" to "yes",
                        "kgit.xdgOnly" to "yes",
                        "kgit.homeOnly" to "yes",
                        "user.name" to "Home Name"
                    )
                ),
                Triple(
                    "empty global",
                    env + ("GIT_CONFIG_GLOBAL" to ""),
                    mapOf(
                        "kgit.systemOnly" to "yes",
                        "kgit.xdgOnly" to null,
                        "kgit.homeOnly" to null,
                        "user.name" to "System Name"
                    )
                ),
                Triple(
                    "empty system",
                    env + ("GIT_CONFIG_SYSTEM" to ""),
                    mapOf(
                        "kgit.systemOnly" to null,
                        "kgit.xdgOnly" to "yes",
                        "kgit.homeOnly" to "yes",
                        "user.name" to "Home Name"
                    )
                ),
                Triple(
                    "empty both",
                    env + mapOf(
                        "GIT_CONFIG_GLOBAL" to "",
                        "GIT_CONFIG_SYSTEM" to ""
                    ),
                    mapOf(
                        "kgit.systemOnly" to null,
                        "kgit.xdgOnly" to null,
                        "kgit.homeOnly" to null,
                        "user.name" to null
                    )
                )
            )
            for ((label, caseEnv, expected) in cases) {
                for ((key, value) in expected) {
                    assertEquals(
                        value,
                        gitValue(caseEnv, key),
                        "git $label $key"
                    )
                    assertEquals(
                        value,
                        kgitValue(caseEnv, key),
                        "kgit $label $key"
                    )
                }
            }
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

    @Test
    fun jvmInitMatchesFilesystemProbeAndGit() {
        requireGit()
        withTempDirectory { root ->
            val emptyGlobal = root.resolve("empty.gitconfig")
            Files.writeString(emptyGlobal, "")
            val env = mapOf(
                "GIT_CONFIG_NOSYSTEM" to "1",
                "GIT_CONFIG_GLOBAL" to emptyGlobal.toString()
            )
            val host = JvmHostEnvironment(environment = env)

            val repository = runUnderTest {
                JvmRepository.init(Files.createDirectories(root.resolve("jvm-repo")), host = host)
            }
            val jvmConfig = GitConfig.load(repository.gitDir, "config")

            val gitRepo = Files.createDirectories(root.resolve("git-repo"))
            git(gitRepo, "init", "-q", environment = env)
            val gitConfig = GitConfig.load(NioFileStore(gitRepo.resolve(".git")), "config")

            val probeRepo = Files.createDirectories(root.resolve("probe-repo"))
            runUnderTest {
                Repository.init(NioFileStore(probeRepo.resolve(".git")), NioFileStore(probeRepo))
            }
            val probeConfig = GitConfig.load(NioFileStore(probeRepo.resolve(".git")), "config")

            for (key in listOf("ignorecase", "precomposeunicode")) {
                val gitValue = gitConfig.getBoolean("core", null, key) ?: false
                assertEquals(
                    gitValue,
                    jvmConfig.getBoolean("core", null, key) ?: false,
                    "JVM init disagreed with git for core.$key"
                )
                assertEquals(
                    probeConfig.getBoolean("core", null, key) ?: false,
                    jvmConfig.getBoolean("core", null, key) ?: false,
                    "JVM init disagreed with the shared probe for core.$key"
                )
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
