package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.fs.NioFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@MutationTest
class RefDatabaseDeleteAllTest {
    private fun id(value: Int): ObjectId =
        ObjectId.fromString(value.toString(16).padStart(40, '0'))

    @Test
    fun deleteAllLeavesEveryRefWhenOneLockIsHeld() {
        withTempDirectory { directory ->
            val database = RefDatabase(NioFileStore(directory))
            database.update("refs/heads/a", id(10))
            database.update("refs/heads/b", id(11))
            val log = directory.resolve("logs/refs/heads/a")
            Files.createDirectories(log.parent)
            Files.writeString(
                log,
                "${ObjectId.ZERO.name()} ${id(10).name()} A <a@x> 1700000000 +0000\tupdate\n"
            )

            val lock = directory.resolve("refs/heads/b.lock")
            Files.writeString(lock, "")
            assertTrue(
                runCatching {
                    runUnderTest { database.deleteAll(listOf("refs/heads/a", "refs/heads/b")) }
                }.isFailure
            )

            assertEquals(id(10), database.resolve("refs/heads/a"))
            assertEquals(id(11), database.resolve("refs/heads/b"))
            assertTrue(Files.exists(log), "lock failure must not delete the first ref's reflog")

            Files.delete(lock)
            runUnderTest { database.deleteAll(listOf("refs/heads/a", "refs/heads/b")) }
            assertNull(database.resolve("refs/heads/a"))
            assertNull(database.resolve("refs/heads/b"))
            assertFalse(Files.exists(log))
            assertFalse(Files.exists(directory.resolve("refs/heads/a.lock")))
            assertFalse(Files.exists(directory.resolve("refs/heads/b.lock")))
        }
    }

    @Test
    fun deleteAllRefusesToDeleteHead() {
        withTempDirectory { directory ->
            val database = RefDatabase(NioFileStore(directory))
            database.setHeadDetached(id(40))
            assertTrue(
                runCatching { runUnderTest { database.deleteAll(listOf("HEAD")) } }.isFailure
            )
            assertEquals(id(40), database.resolve("HEAD"))
        }
    }

    @Test
    fun deleteAllAbortsWhenPackedRefsIsLocked() {
        withTempDirectory { directory ->
            val database = RefDatabase(NioFileStore(directory))
            database.update("refs/heads/a", id(30))
            database.update("refs/heads/b", id(31))
            val packedLock = directory.resolve("packed-refs.lock")
            Files.writeString(packedLock, "")

            assertTrue(
                runCatching {
                    runUnderTest { database.deleteAll(listOf("refs/heads/a", "refs/heads/b")) }
                }.isFailure
            )
            assertEquals(id(30), database.resolve("refs/heads/a"))
            assertEquals(id(31), database.resolve("refs/heads/b"))

            Files.delete(packedLock)
            runUnderTest { database.deleteAll(listOf("refs/heads/a", "refs/heads/b")) }
            assertNull(database.resolve("refs/heads/a"))
            assertNull(database.resolve("refs/heads/b"))
        }
    }

    @Test
    fun deleteAllRemovesPackedEntriesAndLooseRefsTogether() {
        withTempDirectory { directory ->
            val database = RefDatabase(NioFileStore(directory))
            database.update("refs/heads/loose", id(20))
            Files.writeString(
                directory.resolve("packed-refs"),
                "# pack-refs with: peeled fully-peeled sorted\n" +
                    "${id(21).name()} refs/heads/packed\n"
            )

            runUnderTest { database.deleteAll(listOf("refs/heads/loose", "refs/heads/packed")) }

            assertNull(database.get("refs/heads/loose"))
            assertNull(database.get("refs/heads/packed"))
            assertFalse(Files.exists(directory.resolve("refs/heads/loose")))
            assertFalse(Files.exists(directory.resolve("packed-refs.lock")))
            val packed = directory.resolve("packed-refs")
            if (Files.exists(packed)) {
                assertFalse(Files.readString(packed).contains("refs/heads/packed"))
            }
        }
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-ref-delete-all-")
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
