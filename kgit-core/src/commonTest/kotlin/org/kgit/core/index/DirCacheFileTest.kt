package org.kgit.core.index

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.fs.FileInfo
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.FileMode
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class DirCacheFileTest {
    private fun entry(path: String): DirCacheEntry = DirCacheEntry(
        path = path,
        objectId = ObjectId(ByteArray(20) { 7 }),
        mode = FileMode.REGULAR_FILE
    )

    @Test
    fun missingIndexReadsAsEmpty() {
        val store = MemoryFileStore()
        val file = DirCacheFile(store)
        val cache = runUnderTest { file.read() }
        assertTrue(cache.entries.isEmpty())
        assertEquals(2, cache.version)
    }

    @Test
    fun updateReadsAndPublishesUnderTheLock() {
        val store = MemoryFileStore()
        store.write("index", DirCache(listOf(entry("one"))).encode())
        val file = DirCacheFile(store)

        val observed = ArrayList<List<String>>()
        val updated = runUnderTest {
            file.update { current ->
                observed += current.entries.map { it.path }
                DirCache(current.entries + entry("two"))
            }
        }

        assertEquals(listOf(listOf("one")), observed)
        assertEquals(listOf("one", "two"), updated.entries.map { it.path })
        assertEquals(listOf("one", "two"), runUnderTest { file.read() }.entries.map { it.path })
        assertFalse(store.exists("index.lock"))
    }

    @Test
    fun structurallyUnchangedUpdateDoesNotRewriteTheIndex() {
        val delegate = MemoryFileStore()
        val store = CountingStore(delegate)
        store.write("index", DirCache(listOf(entry("one"))).encode())
        store.reset()

        val file = DirCacheFile(store)
        val before = delegate.read("index")
        runUnderTest { file.update { it } }

        assertEquals(0, store.writes)
        assertEquals(0, store.moves)
        assertContentEquals(before, delegate.read("index"))
        assertFalse(delegate.exists("index.lock"))
    }

    @Test
    fun changedUpdateWritesThenAtomicallyMovesTheLock() {
        val delegate = MemoryFileStore()
        val store = CountingStore(delegate)
        val file = DirCacheFile(store)
        store.reset()

        runUnderTest { file.update { DirCache(listOf(entry("one"))) } }

        assertEquals(1, store.writes)
        assertEquals(1, store.moves)
        assertEquals(listOf("one"), runUnderTest { file.read() }.entries.map { it.path })
        assertFalse(delegate.exists("index.lock"))
    }

    @Test
    fun lockContentionFailsWithoutTouchingTheIndexOrTheExistingLock() {
        val store = MemoryFileStore()
        val original = DirCache(listOf(entry("one"))).encode()
        store.write("index", original)
        store.write("index.lock", "other process".encodeToByteArray())

        val file = DirCacheFile(store)
        assertFailsWith<IndexLockException> {
            runUnderTest { file.update { DirCache(listOf(entry("two"))) } }
        }

        assertContentEquals(original, store.read("index"))
        assertContentEquals("other process".encodeToByteArray(), store.read("index.lock"))
    }

    @Test
    fun exceptionsInsideTheBlockRemoveOnlyOurLock() {
        val store = MemoryFileStore()
        val original = DirCache(listOf(entry("one"))).encode()
        store.write("index", original)
        val file = DirCacheFile(store)

        assertFailsWith<IllegalStateException> {
            runUnderTest { file.update { throw IllegalStateException("block failed") } }
        }

        assertFalse(store.exists("index.lock"))
        assertContentEquals(original, store.read("index"))
    }

    @Test
    fun restoringAMissingIndexRemovesItAndReleasesTheLock() {
        val store = MemoryFileStore()
        store.write("index", DirCache(listOf(entry("one"))).encode())
        val file = DirCacheFile(store)

        runUnderTest { file.restoreRaw(null) }

        assertFalse(store.exists("index"))
        assertFalse(store.exists("index.lock"))

        // The next writer must be able to acquire the lock normally.
        runUnderTest { file.update { DirCache(listOf(entry("two"))) } }
        assertEquals(listOf("two"), runUnderTest { file.read() }.entries.map { it.path })
        assertFalse(store.exists("index.lock"))
    }

    @Test
    fun encodingFailuresAlsoRemoveTheLock() {
        val store = MemoryFileStore()
        val file = DirCacheFile(store)
        val extended = DirCacheEntry(
            path = "a",
            objectId = ObjectId(ByteArray(20) { 1 }),
            mode = FileMode.REGULAR_FILE,
            skipWorktree = true
        )

        assertFailsWith<IllegalArgumentException> {
            runUnderTest { file.update { DirCache(listOf(extended), version = 2) } }
        }
        assertFalse(store.exists("index.lock"))
        assertFalse(store.exists("index"))
    }

    private class CountingStore(private val delegate: FileStore) : FileStore by delegate {
        var writes = 0
        var moves = 0

        override fun write(path: String, data: ByteArray, executable: Boolean) {
            writes++
            delegate.write(path, data, executable)
        }

        override fun move(from: String, to: String) {
            moves++
            delegate.move(from, to)
        }

        override fun list(path: String): List<FileInfo> = delegate.list(path)

        fun reset() {
            writes = 0
            moves = 0
        }
    }
}
