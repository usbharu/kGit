package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorktreeFileStoreTest {
    @Test
    fun routesPrivateAndSharedPathsToTheirOwners() {
        val worktree = MemoryFileStore()
        val common = MemoryFileStore()
        val store = WorktreeFileStore(worktree, common)

        store.write("HEAD", "ref: refs/heads/linked\n".encodeToByteArray())
        store.write("index", byteArrayOf(1, 2, 3))
        store.write("ORIG_HEAD", "a".repeat(40).encodeToByteArray())
        store.write("COMMIT_EDITMSG", "message\n".encodeToByteArray())
        store.write("logs/HEAD", "head log\n".encodeToByteArray())
        store.write("refs/bisect/good", "b".repeat(40).encodeToByteArray())

        store.write("config", "[core]\n\tbare = false\n".encodeToByteArray())
        store.write("refs/heads/main", "c".repeat(40).encodeToByteArray())
        store.write("logs/refs/heads/main", "branch log\n".encodeToByteArray())
        store.write("packed-refs", "# pack-refs\n".encodeToByteArray())
        store.write("objects/info/alternates", "/objects\n".encodeToByteArray())

        assertTrue(worktree.isFile("HEAD"))
        assertFalse(common.isFile("HEAD"))
        assertTrue(worktree.isFile("index"))
        assertFalse(common.isFile("index"))
        assertTrue(worktree.isFile("ORIG_HEAD"))
        assertTrue(worktree.isFile("COMMIT_EDITMSG"))
        assertTrue(worktree.isFile("logs/HEAD"))
        assertTrue(worktree.isFile("refs/bisect/good"))
        assertEquals("head log\n", store.read("logs/HEAD").decodeToString())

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
            store.read("refs/heads/main")
        )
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
            store.list("").map { it.name }
        )
        assertEquals(
            listOf("bisect", "heads"),
            store.list("refs").map { it.name }
        )
        assertEquals(
            listOf("HEAD", "refs"),
            store.list("logs").map { it.name }
        )
        assertTrue(store.isDirectory("refs"))
        assertTrue(store.isDirectory("refs/bisect"))
        assertTrue(store.isDirectory("refs/heads"))
    }

    @Test
    fun writesAndDeletesUseTheRoutedStore() {
        val worktree = MemoryFileStore()
        val common = MemoryFileStore()
        val store = WorktreeFileStore(worktree, common)

        store.write("config", "[user]\n".encodeToByteArray())
        assertEquals("[user]\n", common.read("config").decodeToString())
        assertFalse(worktree.exists("config"))

        store.write("index", byteArrayOf(9))
        assertContentEquals(byteArrayOf(9), worktree.read("index"))
        assertFalse(common.exists("index"))

        store.delete("config")
        assertFalse(common.exists("config"))
        store.delete("index")
        assertFalse(worktree.exists("index"))
    }
}
