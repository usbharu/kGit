package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class RepositoryTest {
    @Test
    fun initCreatesTheStandardLayoutAndConfig() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, workTree) }

        assertFalse(repository.isBare)
        assertNotNull(repository.workTree)
        assertEquals("ref: refs/heads/main\n", gitDir.read("HEAD").decodeToString())

        val config = GitConfig.parse(gitDir.read("config").decodeToString())
        assertEquals(0, config.getInt("core", null, "repositoryformatversion"))
        assertEquals(true, config.getBoolean("core", null, "filemode"))
        assertEquals(false, config.getBoolean("core", null, "bare"))
        assertEquals(true, config.getBoolean("core", null, "logallrefupdates"))

        for (directory in listOf(
            "objects/info",
            "objects/pack",
            "refs/heads",
            "refs/tags",
            "info",
            "hooks"
        )) {
            assertTrue(gitDir.isDirectory(directory), "missing directory $directory")
        }
        assertTrue(gitDir.isFile("description"))
        assertTrue(gitDir.isFile("info/exclude"))
        assertTrue(runUnderTest { Repository.isGitDir(gitDir) })
    }

    @Test
    fun bareRepositoriesHaveNoWorkTreeAndBareConfig() {
        val gitDir = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, null) }
        assertTrue(repository.isBare)
        assertNull(repository.workTree)

        val config = GitConfig.parse(gitDir.read("config").decodeToString())
        assertEquals(true, config.getBoolean("core", null, "bare"))
        assertNull(config.getString("core", null, "logallrefupdates"))
        assertTrue(gitDir.isDirectory("objects"))
        assertTrue(gitDir.isDirectory("refs"))
    }

    @Test
    fun customInitialBranchIsWrittenToHead() {
        val gitDir = MemoryFileStore()
        runUnderTest { Repository.init(gitDir, MemoryFileStore(), initialBranch = "trunk") }
        assertEquals("ref: refs/heads/trunk\n", gitDir.read("HEAD").decodeToString())
    }

    @Test
    fun reinitPreservesHeadConfigAndUserData() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val first = Repository.init(gitDir, workTree)
        first.refDatabase.setHeadSymbolic("refs/heads/topic")
        first.config.setString("user", null, "name", "Alice")
        first.saveConfig()
        gitDir.write("description", "my project\n".encodeToByteArray())

        val second = runUnderTest { Repository.init(gitDir, workTree) }
        assertEquals("ref: refs/heads/topic\n", gitDir.read("HEAD").decodeToString())
        assertEquals("Alice", second.config.getString("user", null, "name"))
        assertEquals("my project\n", gitDir.read("description").decodeToString())
        assertEquals(
            "Alice",
            GitConfig.load(gitDir, "config").getString("user", null, "name")
        )
    }

    @Test
    fun explicitReinitializePreservesHeadAndConfigAndFillsMissingKeys() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val first = Repository.init(gitDir, workTree)
        first.refDatabase.setHeadSymbolic("refs/heads/topic")
        first.saveConfig()
        gitDir.write(
            "config",
            (
                "# keep this comment\n" +
                    "[core]\n\trepositoryformatversion = 0\n" +
                    "[user]\n\tname = Alice\n"
                ).encodeToByteArray()
        )

        val second = runUnderTest {
            Repository.init(gitDir, workTree, initialBranch = "main", reinitialize = true)
        }
        assertEquals("ref: refs/heads/topic\n", gitDir.read("HEAD").decodeToString())
        assertEquals("Alice", second.config.getString("user", null, "name"))
        assertEquals(0, second.config.getInt("core", null, "repositoryformatversion"))
        assertEquals(true, second.config.getBoolean("core", null, "filemode"))
        assertEquals(false, second.config.getBoolean("core", null, "bare"))
        assertEquals(true, second.config.getBoolean("core", null, "logallrefupdates"))
        val saved = gitDir.read("config").decodeToString()
        assertTrue("# keep this comment" in saved, saved)
        assertTrue("name = Alice" in saved, saved)
    }

    @Test
    fun openRejectsNonRepositoriesAndUnsupportedFormats() {
        assertFailsWith<RepositoryNotFoundException> {
            runUnderTest { Repository.open(MemoryFileStore()) }
        }

        val gitDir = MemoryFileStore()
        Repository.init(gitDir, MemoryFileStore())
        gitDir.write(
            "config",
            "[core]\n\trepositoryformatversion = 2\n".encodeToByteArray()
        )
        val failure = assertFailsWith<IllegalStateException> {
            runUnderTest { Repository.open(gitDir, MemoryFileStore()) }
        }
        assertTrue(failure.message.orEmpty().contains("format version"))
    }

    @Test
    fun versionOneAcceptsNoExtensionsOrKnownExtensions() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        Repository.init(gitDir, workTree)
        gitDir.write(
            "config",
            "[core]\n\trepositoryformatversion = 1\n".encodeToByteArray()
        )
        val withoutExtensions = runUnderTest { Repository.open(gitDir, workTree) }
        assertFalse(withoutExtensions.isBare)

        gitDir.write(
            "config",
            (
                "[core]\n\trepositoryformatversion = 1\n" +
                    "[extensions]\n\tnoop = true\n\tworktreeConfig = true\n"
                ).encodeToByteArray()
        )
        val withExtensions = runUnderTest { Repository.open(gitDir, workTree) }
        assertFalse(withExtensions.isBare)
    }

    @Test
    fun versionOneRejectsUnknownExtensionsAndSha256ObjectFormat() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        Repository.init(gitDir, workTree)
        gitDir.write(
            "config",
            (
                "[core]\n\trepositoryformatversion = 1\n" +
                    "[extensions]\n\tfutureFeature = true\n"
                ).encodeToByteArray()
        )
        val unknown = assertFailsWith<IllegalStateException> {
            runUnderTest { Repository.open(gitDir, workTree) }
        }
        assertTrue(unknown.message.orEmpty().contains("unknown repository extension"))

        gitDir.write(
            "config",
            (
                "[core]\n\trepositoryformatversion = 1\n" +
                    "[extensions]\n\tobjectFormat = sha256\n"
                ).encodeToByteArray()
        )
        val sha256 = assertFailsWith<IllegalStateException> {
            runUnderTest { Repository.open(gitDir, workTree) }
        }
        assertTrue(sha256.message.orEmpty().contains("object format"))
    }

    @Test
    fun coreBareTrueRemovesTheWorkTreeEvenWhenOneWasSupplied() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, workTree) }
        repository.config.setString("core", null, "bare", "true")
        repository.saveConfig()

        val reopened = runUnderTest { Repository.open(gitDir, workTree) }

        assertTrue(reopened.isBare)
        assertNull(reopened.workTree)
    }

    @Test
    fun initPreservesHeadWhenTheDirectoryOnlyHasHead() {
        val gitDir = MemoryFileStore()
        gitDir.write("HEAD", "ref: refs/heads/topic\n".encodeToByteArray())

        val repository = runUnderTest { Repository.init(gitDir, MemoryFileStore()) }

        assertEquals("ref: refs/heads/topic\n", gitDir.read("HEAD").decodeToString())
        assertTrue(gitDir.isDirectory("objects"))
        assertTrue(gitDir.isDirectory("refs"))
        assertFalse(repository.isBare)
    }

    @Test
    fun limitsCanComeFromConfigurationOrAnExplicitOverride() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, workTree) }
        repository.config.setString("kgit", null, "maxObjectSizeBytes", "1024")
        repository.config.setString("kgit", null, "maxIndexSizeBytes", "2048")
        repository.config.setString("kgit", null, "maxDeltaDepth", "7")
        repository.config.setString("kgit", null, "maxCumulativeDeltaBytes", "4096")
        repository.config.setString("kgit", null, "maxPackSizeBytes", "8192")
        repository.config.setString("kgit", null, "maxPackObjects", "11")
        repository.saveConfig()

        val reopened = runUnderTest { Repository.open(gitDir, workTree) }
        assertEquals(1024, reopened.limits.maxObjectSizeBytes)
        assertEquals(2048L, reopened.limits.maxIndexSizeBytes)
        assertEquals(7, reopened.limits.maxDeltaDepth)
        assertEquals(4096L, reopened.limits.maxCumulativeDeltaBytes)
        assertEquals(8192L, reopened.limits.maxPackSizeBytes)
        assertEquals(11, reopened.limits.maxPackObjects)
        assertEquals(1024, reopened.objectDatabase.maxObjectSizeBytes)
        assertEquals(2048L, reopened.objectDatabase.maxIndexSizeBytes)
        assertEquals(7, reopened.objectDatabase.maxDeltaDepth)
        assertEquals(4096L, reopened.objectDatabase.maxCumulativeDeltaBytes)

        val explicit = runUnderTest {
            Repository.open(
                gitDir,
                workTree,
                RepositoryLimits(maxObjectSizeBytes = 2048, maxPackSizeBytes = 4096)
            )
        }
        assertEquals(2048, explicit.limits.maxObjectSizeBytes)
        assertEquals(4096L, explicit.limits.maxPackSizeBytes)
        assertEquals(2048, explicit.objectDatabase.maxObjectSizeBytes)
    }

    @Test
    fun externalConfigsAreReadButNeverWrittenIntoTheRepository() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        Repository.init(gitDir, workTree)
        val global = GitConfig().apply {
            setString("user", null, "name", "Global Name")
            setString("user", null, "email", "global@example.com")
            setString("core", null, "quotepath", "false")
        }

        val repository = runUnderTest {
            Repository.open(
                gitDir,
                workTree,
                externalConfigs = listOf(global)
            )
        }
        assertEquals("Global Name", repository.config.getString("user", null, "name"))
        assertEquals(false, repository.config.getBoolean("core", null, "quotepath"))

        runUnderTest { repository.config.setString("user", null, "name", "Local Name") }
        runUnderTest { repository.saveConfig() }

        val saved = GitConfig.load(gitDir, "config")
        assertEquals("Local Name", saved.getString("user", null, "name"))
        assertNull(saved.getString("user", null, "email"))
        assertNull(saved.getString("core", null, "quotepath"))
    }

    @Test
    fun explicitCaseSettingsAreWrittenDuringInit() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = runUnderTest {
            Repository.init(
                gitDir,
                workTree,
                ignoreCase = true,
                precomposeUnicode = true
            )
        }

        val config = GitConfig.load(gitDir, "config")
        assertEquals(true, config.getBoolean("core", null, "ignorecase"))
        assertEquals(true, config.getBoolean("core", null, "precomposeunicode"))
        assertEquals(true, repository.ignoreCase)

        val reopened = runUnderTest { Repository.open(gitDir, workTree) }
        assertEquals(true, reopened.ignoreCase)
    }

    @Test
    fun ignoreCaseDefaultsToFalseWhenNotConfigured() {
        val repository = runUnderTest { Repository.init(MemoryFileStore(), MemoryFileStore()) }
        assertEquals(false, repository.ignoreCase)
    }

    @Test
    fun configCanBeMutatedAndSaved() {
        val gitDir = MemoryFileStore()
        val repository = Repository.init(gitDir, MemoryFileStore())
        runUnderTest { repository.config.setString("user", null, "email", "alice@example.com") }
        runUnderTest { repository.saveConfig() }

        assertEquals(
            "alice@example.com",
            GitConfig.load(gitDir, "config").getString("user", null, "email")
        )

        val replacement = GitConfig()
        replacement.setString("user", null, "name", "Bob")
        runUnderTest { repository.config = replacement }
        assertEquals(
            "Bob",
            GitConfig.load(gitDir, "config").getString("user", null, "name")
        )
    }
}
