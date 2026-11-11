package org.kgit.core.repo

import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RepositoryTest {
    @Test
    fun initCreatesTheStandardLayoutAndConfig() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(gitDir, workTree)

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
        assertTrue(Repository.isGitDir(gitDir))
    }

    @Test
    fun bareRepositoriesHaveNoWorkTreeAndBareConfig() {
        val gitDir = MemoryFileStore()
        val repository = Repository.init(gitDir, null)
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
        Repository.init(gitDir, MemoryFileStore(), initialBranch = "trunk")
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

        val second = Repository.init(gitDir, workTree)
        assertEquals("ref: refs/heads/topic\n", gitDir.read("HEAD").decodeToString())
        assertEquals("Alice", second.config.getString("user", null, "name"))
        assertEquals("my project\n", gitDir.read("description").decodeToString())
        assertEquals(
            "Alice",
            GitConfig.load(gitDir, "config").getString("user", null, "name")
        )
    }

    @Test
    fun explicitReinitializeResetsHeadAndConfig() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val first = Repository.init(gitDir, workTree)
        first.refDatabase.setHeadSymbolic("refs/heads/topic")
        first.config.setString("user", null, "name", "Alice")
        first.saveConfig()

        val second = Repository.init(gitDir, workTree, initialBranch = "main", reinitialize = true)
        assertEquals("ref: refs/heads/main\n", gitDir.read("HEAD").decodeToString())
        assertNull(second.config.getString("user", null, "name"))
        assertEquals(0, second.config.getInt("core", null, "repositoryformatversion"))
    }

    @Test
    fun openRejectsNonRepositoriesAndUnsupportedFormats() {
        assertFailsWith<RepositoryNotFoundException> {
            Repository.open(MemoryFileStore())
        }

        val gitDir = MemoryFileStore()
        Repository.init(gitDir, MemoryFileStore())
        gitDir.write(
            "config",
            "[core]\n\trepositoryformatversion = 1\n".encodeToByteArray()
        )
        val failure = assertFailsWith<IllegalStateException> {
            Repository.open(gitDir, MemoryFileStore())
        }
        assertTrue(failure.message.orEmpty().contains("format version"))
    }

    @Test
    fun configCanBeMutatedAndSaved() {
        val gitDir = MemoryFileStore()
        val repository = Repository.init(gitDir, MemoryFileStore())
        repository.config.setString("user", null, "email", "alice@example.com")
        repository.saveConfig()

        assertEquals(
            "alice@example.com",
            GitConfig.load(gitDir, "config").getString("user", null, "email")
        )

        val replacement = GitConfig()
        replacement.setString("user", null, "name", "Bob")
        repository.config = replacement
        assertEquals(
            "Bob",
            GitConfig.load(gitDir, "config").getString("user", null, "name")
        )
    }
}
