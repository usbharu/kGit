package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.NioFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

@MutationTest
class JvmRepositoryTest {
    @Test
    fun initAndOpenResolveGitDirectoryAndWorkTree() {
        withTempDirectory { root ->
            val workTree = root.resolve("project")
            val repository = runUnderTest { JvmRepository.init(workTree) }

            val gitDir = (repository.gitDir as NioFileStore).root
            val resolvedWorkTree = (repository.workTree as NioFileStore).root
            assertEquals(workTree.resolve(".git").toAbsolutePath().normalize(), gitDir)
            assertEquals(workTree.toAbsolutePath().normalize(), resolvedWorkTree)
            assertFalse(repository.isBare)

            val reopened = runUnderTest { JvmRepository.open(workTree) }
            assertEquals(gitDir, (reopened.gitDir as NioFileStore).root)
            assertEquals(repository.refDatabase.head(), reopened.refDatabase.head())

            val openedByGitDir = runUnderTest { JvmRepository.openGitDir(workTree.resolve(".git")) }
            assertEquals(gitDir, (openedByGitDir.gitDir as NioFileStore).root)
            assertFalse(openedByGitDir.isBare)
        }
    }

    @Test
    fun discoverWalksUpFromNestedDirectories() {
        withTempDirectory { root ->
            val workTree = root.resolve("project")
            runUnderTest { JvmRepository.init(workTree) }
            val nested = workTree.resolve("a/b/c")
            Files.createDirectories(nested)

            val discovered = runUnderTest { JvmRepository.discover(nested) }
            assertEquals(
                workTree.resolve(".git").toAbsolutePath().normalize(),
                (discovered.gitDir as NioFileStore).root
            )
            assertEquals(
                workTree.toAbsolutePath().normalize(),
                (discovered.workTree as NioFileStore).root
            )
        }
    }

    @Test
    fun discoverFindsBareRepositories() {
        withTempDirectory { root ->
            val bare = root.resolve("bare.git")
            val repository = runUnderTest { JvmRepository.init(bare, bare = true) }
            assertTrue(repository.isBare)
            assertNull(repository.workTree)

            val discovered = runUnderTest { JvmRepository.discover(bare) }
            assertTrue(discovered.isBare)
            assertEquals(
                bare.toAbsolutePath().normalize(),
                (discovered.gitDir as NioFileStore).root
            )
        }
    }

    @Test
    fun coreBareTrueIsReflectedWhenOpeningOrDiscoveringAWorkTree() {
        withTempDirectory { root ->
            val workTree = root.resolve("project")
            runUnderTest { JvmRepository.init(workTree) }
            val gitDir = workTree.resolve(".git")
            val config = GitConfig.load(NioFileStore(gitDir), "config")
            config.setString("core", null, "bare", "true")
            config.save(NioFileStore(gitDir), "config")

            val opened = runUnderTest { JvmRepository.open(workTree) }
            assertTrue(opened.isBare)
            assertNull(opened.workTree)

            val discovered = runUnderTest { JvmRepository.discover(workTree) }
            assertTrue(discovered.isBare)
            assertNull(discovered.workTree)
        }
    }

    @Test
    fun openGitDirWithoutCoreBareKeepsTreatingTheDirectoryAsBare() {
        withTempDirectory { root ->
            val gitDir = root.resolve("repository.git")
            runUnderTest { JvmRepository.init(gitDir, bare = true) }
            Files.delete(gitDir.resolve("config"))

            val opened = runUnderTest { JvmRepository.openGitDir(gitDir) }

            assertTrue(opened.isBare)
            assertNull(opened.workTree)
        }
    }

    @Test
    fun gitDirFileIndirectionIsFollowed() {
        withTempDirectory { root ->
            val original = root.resolve("original")
            runUnderTest { JvmRepository.init(original) }
            val linkedWorkTree = root.resolve("linked")
            Files.createDirectories(linkedWorkTree)
            val realGitDir = original.resolve(".git").toAbsolutePath().normalize()
            Files.writeString(
                linkedWorkTree.resolve(".git"),
                "gitdir: ${realGitDir}\n"
            )

            val discovered = runUnderTest { JvmRepository.discover(linkedWorkTree) }
            assertEquals(realGitDir, (discovered.gitDir as NioFileStore).root)
            assertEquals(
                linkedWorkTree.toAbsolutePath().normalize(),
                (discovered.workTree as NioFileStore).root
            )

            val opened = runUnderTest { JvmRepository.open(linkedWorkTree) }
            assertEquals(realGitDir, (opened.gitDir as NioFileStore).root)
        }
    }

    @Test
    fun discoverRejectsABrokenGitFileInsteadOfUsingTheParentRepository() {
        withTempDirectory { root ->
            val workTree = root.resolve("project")
            runUnderTest { JvmRepository.init(workTree) }
            val nested = workTree.resolve("sub")
            Files.createDirectories(nested)
            val gitFile = nested.resolve(".git")
            Files.writeString(gitFile, "gitdir: ${root.resolve("missing.git")}\n")

            val failure = assertFailsWith<RepositoryNotFoundException> {
                runUnderTest { JvmRepository.discover(nested) }
            }

            assertEquals(
                "not a git repository: $gitFile does not point to a valid repository " +
                    "(gitdir: ${root.resolve("missing.git")})",
                failure.message
            )
        }
    }

    @Test
    fun discoverIgnoresANonRepositoryGitDirectoryAndFindsTheParent() {
        withTempDirectory { root ->
            val workTree = root.resolve("project")
            runUnderTest { JvmRepository.init(workTree) }
            val nested = workTree.resolve("sub")
            Files.createDirectories(nested.resolve(".git"))

            val discovered = runUnderTest { JvmRepository.discover(nested) }

            assertEquals(
                workTree.resolve(".git").toAbsolutePath().normalize(),
                (discovered.gitDir as NioFileStore).root
            )
        }
    }

    @Test
    fun discoverThrowsAtFilesystemRootWhenNoRepositoryExists() {
        withTempDirectory { root ->
            val empty = root.resolve("empty/sub")
            Files.createDirectories(empty)
            assertFailsWith<RepositoryNotFoundException> {
                runUnderTest { JvmRepository.discover(empty) }
            }
        }
    }

    private fun withTempDirectory(block: (Path) -> Unit) {
        val directory = Files.createTempDirectory("kgit-jvmrepo-")
        try {
            block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
