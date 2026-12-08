package org.kgit.core.worktree

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.CommitService
import org.kgit.core.repo.JvmRepository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The transactional `rm` guarantee is easiest to observe on a POSIX host: a
 * write-protected directory makes unlinking a tracked file fail after the
 * removal plan is known but before the index is published.
 */
@MutationTest
class IndexOperationsReadOnlyTest {
    @Test
    fun rmLeavesTheIndexAndFilesAloneWhenAWorktreeDeletionFails() {
        val directory = Files.createTempDirectory("kgit-rm-readonly-")
        val protectedDirectory = directory.resolve("d")
        try {
            assumeTrue(
                Files.getFileAttributeView(
                    directory,
                    PosixFileAttributeView::class.java
                ) != null,
                "POSIX permissions are required"
            )
            assumeTrue(
                System.getProperty("user.name") != "root",
                "root can delete files from a read-only directory"
            )

            val repository = JvmRepository.init(directory)
            Files.createDirectories(protectedDirectory)
            Files.writeString(protectedDirectory.resolve("f"), "f\n")
            Files.writeString(protectedDirectory.resolve("g"), "g\n")
            val operations = IndexOperations(repository)
            operations.add(listOf("d"))
            CommitService(repository).commit(
                author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
                committer = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
                messageBytes = "baseline\n".encodeToByteArray()
            )
            val before = repository.indexFile.read()
            val reported = ArrayList<String>()

            Files.setPosixFilePermissions(
                protectedDirectory,
                PosixFilePermissions.fromString("r-xr-xr-x")
            )
            assertFailsWith<Exception> {
                runUnderTest {
                    operations.remove(
                        pathspecs = listOf("d"),
                        recursive = true,
                        onRemoved = { reported.add(it) }
                    )
                }
            }

            assertEquals(before, repository.indexFile.read())
            assertTrue(reported.isEmpty())
            assertTrue(Files.exists(protectedDirectory.resolve("f")))
            assertTrue(Files.exists(protectedDirectory.resolve("g")))
            assertFalse(Files.exists(directory.resolve(".git/index.lock")))
        } finally {
            if (Files.exists(protectedDirectory)) {
                Files.setPosixFilePermissions(
                    protectedDirectory,
                    PosixFilePermissions.fromString("rwxr-xr-x")
                )
            }
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder())
                        .forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
