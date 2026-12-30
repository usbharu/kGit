package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class WorktreeFileStoreTest {
    @Test
    fun routesPrivateAndSharedPathsToTheirOwners() {
        val worktree = MemoryFileStore()
        val common = MemoryFileStore()
        val store = WorktreeFileStore(worktree, common)

        runUnderTest { store.write("HEAD", "ref: refs/heads/linked\n".encodeToByteArray()) }
        runUnderTest { store.write("index", byteArrayOf(1, 2, 3)) }
        runUnderTest { store.write("ORIG_HEAD", "a".repeat(40).encodeToByteArray()) }
        runUnderTest { store.write("COMMIT_EDITMSG", "message\n".encodeToByteArray()) }
        runUnderTest { store.write("logs/HEAD", "head log\n".encodeToByteArray()) }
        runUnderTest { store.write("refs/bisect/good", "b".repeat(40).encodeToByteArray()) }

        runUnderTest { store.write("config", "[core]\n\tbare = false\n".encodeToByteArray()) }
        runUnderTest { store.write("refs/heads/main", "c".repeat(40).encodeToByteArray()) }
        runUnderTest { store.write("logs/refs/heads/main", "branch log\n".encodeToByteArray()) }
        runUnderTest { store.write("packed-refs", "# pack-refs\n".encodeToByteArray()) }
        runUnderTest { store.write("objects/info/alternates", "/objects\n".encodeToByteArray()) }

        assertTrue(worktree.isFile("HEAD"))
        assertFalse(common.isFile("HEAD"))
        assertTrue(worktree.isFile("index"))
        assertFalse(common.isFile("index"))
        assertTrue(worktree.isFile("ORIG_HEAD"))
        assertTrue(worktree.isFile("COMMIT_EDITMSG"))
        assertTrue(worktree.isFile("logs/HEAD"))
        assertTrue(worktree.isFile("refs/bisect/good"))
        assertEquals("head log\n", runUnderTest { store.read("logs/HEAD").decodeToString() })

        assertTrue(common.isFile("config"))
        assertFalse(worktree.isFile("config"))
        assertTrue(common.isFile("refs/heads/main"))
        assertFalse(worktree.isFile("refs/heads/main"))
        assertTrue(common.isFile("logs/refs/heads/main"))
        assertFalse(worktree.isFile("logs/refs/heads/main"))
        assertTrue(common.isFile("packed-refs"))
        assertTrue(common.isFile("objects/info/alternates"))
        assertContentEquals(
            "c".repeat(40).encodeToByteArray(),
            runUnderTest { store.read("refs/heads/main") }
        )
    }

    @Test
    fun routesLockFilesByTheirBasePathOwner() {
        val worktree = MemoryFileStore()
        val common = MemoryFileStore()
        val store = WorktreeFileStore(worktree, common)

        val perWorktree = listOf(
            "index.lock",
            "HEAD.lock",
            "MERGE_HEAD.lock",
            "ORIG_HEAD.lock",
            "MERGE_MSG.lock",
            "logs/HEAD.lock",
            "refs/worktree/x.lock",
            "config.worktree.lock"
        )
        val shared = listOf(
            "refs/heads/main.lock",
            "logs/refs/heads/main.lock",
            "config.lock"
        )

        for (path in perWorktree) {
            runUnderTest { store.write(path, path.encodeToByteArray()) }
            assertTrue(worktree.isFile(path), path)
            assertFalse(common.exists(path), path)
            assertEquals(path, runUnderTest { store.read(path).decodeToString() })
        }
        for (path in shared) {
            runUnderTest { store.write(path, path.encodeToByteArray()) }
            assertTrue(common.isFile(path), path)
            assertFalse(worktree.exists(path), path)
            assertEquals(path, runUnderTest { store.read(path).decodeToString() })
        }
    }

    @Test
    fun mergesDirectoryListingsAcrossBothStores() {
        val worktree = MemoryFileStore()
        val common = MemoryFileStore()
        val store = WorktreeFileStore(worktree, common)

        worktree.write("HEAD", "ref: refs/heads/linked\n".encodeToByteArray())
        worktree.write("logs/HEAD", "head\n".encodeToByteArray())
        worktree.write("refs/bisect/good", "a".repeat(40).encodeToByteArray())
        common.write("config", "[core]\n".encodeToByteArray())
        common.write("refs/heads/main", "b".repeat(40).encodeToByteArray())
        common.write("logs/refs/heads/main", "branch\n".encodeToByteArray())

        assertEquals(
            listOf("HEAD", "config", "logs", "refs"),
            runUnderTest { store.list("") }.map { it.name }
        )
        assertEquals(
            listOf("bisect", "heads"),
            runUnderTest { store.list("refs") }.map { it.name }
        )
        assertEquals(
            listOf("HEAD", "refs"),
            runUnderTest { store.list("logs") }.map { it.name }
        )
        assertTrue(runUnderTest { store.isDirectory("refs") })
        assertTrue(runUnderTest { store.isDirectory("refs/bisect") })
        assertTrue(runUnderTest { store.isDirectory("refs/heads") })
    }

    @Test
    fun writesAndDeletesUseTheRoutedStore() {
        val worktree = MemoryFileStore()
        val common = MemoryFileStore()
        val store = WorktreeFileStore(worktree, common)

        runUnderTest { store.write("config", "[user]\n".encodeToByteArray()) }
        assertEquals("[user]\n", common.read("config").decodeToString())
        assertFalse(worktree.exists("config"))

        runUnderTest { store.write("index", byteArrayOf(9)) }
        assertContentEquals(byteArrayOf(9), worktree.read("index"))
        assertFalse(common.exists("index"))

        runUnderTest { store.delete("config") }
        assertFalse(common.exists("config"))
        runUnderTest { store.delete("index") }
        assertFalse(worktree.exists("index"))
    }
}
