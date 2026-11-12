package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RefDatabaseTest {
    private fun id(value: Int): ObjectId =
        ObjectId.fromString(value.toString(16).padStart(40, '0'))

    @Test
    fun headSupportsSymbolicAndDetachedForms() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        assertNull(database.head())

        database.setHeadSymbolic("refs/heads/main")
        assertEquals(SymbolicRef("HEAD", "refs/heads/main"), database.head())
        assertNull(database.resolve("HEAD"))

        store.write("refs/heads/main", "${id(1).name()}\n".encodeToByteArray())
        assertEquals(id(1), database.resolve("HEAD"))

        database.setHeadDetached(id(2))
        assertEquals(DirectRef("HEAD", id(2)), database.head())
        assertEquals(id(2), database.resolve("HEAD"))
    }

    @Test
    fun symbolicRefsAreFollowedAndCyclesAreDetected() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.link("refs/heads/a", "refs/heads/b")
        database.link("refs/heads/b", "refs/heads/c")
        database.update("refs/heads/c", id(3))
        assertEquals(id(3), database.resolve("refs/heads/a"))
        assertEquals(id(3), database.resolve("refs/heads/b"))

        database.link("refs/heads/c", "refs/heads/a")
        assertFailsWith<IllegalStateException> { database.resolve("refs/heads/a") }

        database.delete("refs/heads/c")
        database.setHeadSymbolic("refs/heads/missing")
        assertNull(database.resolve("HEAD"))
    }

    @Test
    fun symbolicChainsDeeperThanTheLimitAreRejected() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        for (index in 0 until RefDatabase.MAX_SYMBOLIC_DEPTH) {
            database.link("refs/heads/r$index", "refs/heads/r${index + 1}")
        }
        database.update("refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH}", id(1))
        assertEquals(id(1), database.resolve("refs/heads/r0"))

        database.link(
            "refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH}",
            "refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH + 1}"
        )
        database.update("refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH + 1}", id(2))
        assertFailsWith<IllegalStateException> { database.resolve("refs/heads/r0") }
    }

    @Test
    fun readsPackedRefsAndLetsLooseRefsOverrideThem() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            """
            # pack-refs with: peeled fully-peeled sorted
            ${id(1).name()} refs/heads/main
            ${id(2).name()} refs/tags/v1.0.0
            ^${id(3).name()}

            """.trimIndent().encodeToByteArray()
        )
        val database = RefDatabase(store)

        assertEquals(DirectRef("refs/heads/main", id(1)), database.get("refs/heads/main"))
        assertEquals(
            DirectRef("refs/tags/v1.0.0", id(2), id(3)),
            database.get("refs/tags/v1.0.0")
        )

        store.write("refs/heads/main", "${id(4).name()}\n".encodeToByteArray())
        assertEquals(DirectRef("refs/heads/main", id(4)), database.get("refs/heads/main"))
        assertEquals(
            listOf("refs/heads/main", "refs/tags/v1.0.0"),
            database.list().map { it.name }
        )
    }

    @Test
    fun listHonoursPrefixesAndExcludesHeadByDefault() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.setHeadSymbolic("refs/heads/b")
        database.update("refs/heads/b", id(2))
        database.update("refs/heads/a", id(1))
        database.update("refs/tags/v1", id(3))

        assertEquals(
            listOf("refs/heads/a", "refs/heads/b", "refs/tags/v1"),
            database.list().map { it.name }
        )
        assertEquals(
            listOf("refs/heads/a", "refs/heads/b"),
            database.list("refs/heads/").map { it.name }
        )
        assertEquals(listOf("refs/tags/v1"), database.list("refs/tags/").map { it.name })
        assertEquals(listOf("refs/heads/a"), database.list("refs/heads/a").map { it.name })
        assertEquals(listOf("HEAD"), database.list("HEAD").map { it.name })
    }

    @Test
    fun oneLevelPseudoRefsCanBeReadWrittenAndDeleted() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)

        database.update("ORIG_HEAD", id(1))
        assertEquals(DirectRef("ORIG_HEAD", id(1)), database.get("ORIG_HEAD"))
        assertEquals(id(1), database.resolve("ORIG_HEAD"))
        assertEquals(listOf("ORIG_HEAD"), database.list("ORIG_HEAD").map { it.name })

        database.update("ORIG_HEAD", id(2), expectedOld = id(1))
        assertEquals(id(2), database.resolve("ORIG_HEAD"))
        assertFailsWith<RefUpdateException> {
            database.update("ORIG_HEAD", id(3), expectedOld = id(1))
        }

        database.writeDirect("AUTO_MERGE", id(4))
        assertEquals(id(4), database.resolve("AUTO_MERGE"))

        database.delete("ORIG_HEAD", expectedOld = id(2))
        assertNull(database.get("ORIG_HEAD"))
        assertFailsWith<RefUpdateException> { database.update("bad name", id(1)) }
        assertFailsWith<RefUpdateException> { database.update("lowercase", id(1)) }
    }

    @Test
    fun fetchHeadResolvesTheFirstObjectIdFromMultipleLines() {
        val store = MemoryFileStore()
        store.write(
            "FETCH_HEAD",
            (
                "${id(1).name()}\t\tbranch 'main' of https://example.com/repo\n" +
                    "${id(2).name()}\t\tbranch 'next' of https://example.com/repo\n"
                ).encodeToByteArray()
        )
        val database = RefDatabase(store)

        assertEquals(DirectRef("FETCH_HEAD", id(1)), database.get("FETCH_HEAD"))
        assertEquals(id(1), database.resolve("FETCH_HEAD"))
    }

    @Test
    fun detachedHeadCannotBeDeleted() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.setHeadDetached(id(1))

        assertFailsWith<RefUpdateException> { database.delete("HEAD") }
        assertEquals(DirectRef("HEAD", id(1)), database.get("HEAD"))
    }

    @Test
    fun expectedZeroRejectsAnExistingSymbolicRef() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.update("refs/heads/main", id(1))
        database.link("refs/heads/alias", "refs/heads/main")

        assertFailsWith<RefUpdateException> {
            database.writeDirect("refs/heads/alias", id(2), expectedOld = ObjectId.ZERO)
        }
        // A non-zero expected value cannot be compared with a symbolic ref.
        assertFailsWith<RefUpdateException> {
            database.writeDirect("refs/heads/alias", id(2), expectedOld = id(1))
        }
        assertEquals(SymbolicRef("refs/heads/alias", "refs/heads/main"), database.get("refs/heads/alias"))
    }

    @Test
    fun updateIsAtomicAndChecksExpectedOldValues() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)

        database.update("refs/heads/main", id(1))
        assertEquals("${id(1).name()}\n", store.read("refs/heads/main").decodeToString())

        database.update("refs/heads/main", id(2), expectedOld = id(1))
        assertEquals(id(2), database.resolve("refs/heads/main"))

        assertFailsWith<RefUpdateException> {
            database.update("refs/heads/main", id(3), expectedOld = id(1))
        }
        assertEquals(id(2), database.resolve("refs/heads/main"))
        assertFalse(store.exists("refs/heads/main.lock"), "failed update must remove its own lock")

        database.update("refs/heads/new", id(4), expectedOld = ObjectId.ZERO)
        assertEquals(id(4), database.resolve("refs/heads/new"))
        assertFailsWith<RefUpdateException> {
            database.update("refs/heads/new", id(5), expectedOld = ObjectId.ZERO)
        }
        assertFalse(store.exists("refs/heads/new.lock"))

        assertFailsWith<RefUpdateException> { database.update("bad name", id(1)) }
    }

    @Test
    fun updateRefusesSymbolicRefsAndExistingLocks() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.update("refs/heads/main", id(1))
        database.link("refs/heads/alias", "refs/heads/main")

        assertFailsWith<RefUpdateException> {
            database.update("refs/heads/alias", id(2))
        }
        assertEquals(id(1), database.resolve("refs/heads/alias"))

        store.write("refs/heads/main.lock", "someone-else".encodeToByteArray())
        assertFailsWith<RefUpdateException> {
            database.update("refs/heads/main", id(2))
        }
        assertEquals(id(1), database.resolve("refs/heads/main"))
        assertContentEquals(
            "someone-else".encodeToByteArray(),
            store.read("refs/heads/main.lock"),
            "a lock owned by another process must never be deleted or overwritten"
        )
        store.delete("refs/heads/main.lock")
        database.update("refs/heads/main", id(2))
        assertEquals(id(2), database.resolve("refs/heads/main"))
    }

    @Test
    fun writeDirectOverwritesSymbolicRefsForNoDerefUse() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.setHeadSymbolic("refs/heads/main")

        database.writeDirect("HEAD", id(7))
        assertEquals(DirectRef("HEAD", id(7)), database.get("HEAD"))
        assertEquals(id(7), database.resolve("HEAD"))
    }

    @Test
    fun deleteRemovesLooseAndPackedEntries() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            """
            ${id(1).name()} refs/heads/main
            ${id(2).name()} refs/tags/v1
            ^${id(3).name()}
            """.trimIndent().encodeToByteArray()
        )
        val database = RefDatabase(store)

        database.delete("refs/heads/main", expectedOld = id(1))
        assertNull(database.get("refs/heads/main"))
        assertTrue(store.exists("refs/tags/v1") || database.get("refs/tags/v1") != null)
        assertEquals(id(2), database.resolve("refs/tags/v1"))
        assertEquals(id(3), (database.get("refs/tags/v1") as DirectRef).peeledObjectId)

        assertFailsWith<RefUpdateException> {
            database.delete("refs/tags/v1", expectedOld = id(1))
        }
        assertEquals(id(2), database.resolve("refs/tags/v1"))

        database.delete("refs/tags/v1", expectedOld = id(2))
        assertNull(database.get("refs/tags/v1"))
        assertFalse(store.exists("packed-refs"))

        database.delete("refs/heads/missing")
        assertFailsWith<RefUpdateException> {
            database.delete("refs/heads/missing", expectedOld = id(1))
        }
    }

    @Test
    fun deleteRemovesTheReflogAndStaleLogsForMissingRefs() {
        val store = MemoryFileStore()
        store.write("refs/heads/main", "${id(1).name()}\n".encodeToByteArray())
        store.write(
            "logs/refs/heads/main",
            "${"0".repeat(40)} ${id(1).name()} A <a@example.com> 1700000000 +0000\tcreate\n"
                .encodeToByteArray()
        )
        val database = RefDatabase(store)

        database.delete("refs/heads/main", expectedOld = id(1))
        assertFalse(store.exists("logs/refs/heads/main"))

        store.write(
            "logs/refs/heads/stale",
            "${"0".repeat(40)} ${id(1).name()} A <a@example.com> 1700000000 +0000\tstale\n"
                .encodeToByteArray()
        )
        database.delete("refs/heads/stale")
        assertFalse(store.exists("logs/refs/heads/stale"))

        // A failed expected-old check must leave both the ref and its log.
        store.write("refs/heads/kept", "${id(2).name()}\n".encodeToByteArray())
        store.write(
            "logs/refs/heads/kept",
            "${"0".repeat(40)} ${id(2).name()} A <a@example.com> 1700000000 +0000\tkeep\n"
                .encodeToByteArray()
        )
        assertFailsWith<RefUpdateException> {
            database.delete("refs/heads/kept", expectedOld = id(1))
        }
        assertTrue(store.exists("refs/heads/kept"))
        assertTrue(store.exists("logs/refs/heads/kept"))
    }

    @Test
    fun deleteRemovesLooseOverrideAndPackedEntryTogether() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            "${id(1).name()} refs/heads/main\n".encodeToByteArray()
        )
        store.write("refs/heads/main", "${id(2).name()}\n".encodeToByteArray())
        val database = RefDatabase(store)

        database.delete("refs/heads/main", expectedOld = id(2))
        assertNull(database.get("refs/heads/main"))
        assertFalse(store.exists("packed-refs"))
    }

    @Test
    fun linkValidatesNameAndTarget() {
        val database = RefDatabase(MemoryFileStore())
        database.link("HEAD", "refs/heads/main")
        assertEquals(SymbolicRef("HEAD", "refs/heads/main"), database.get("HEAD"))

        assertFailsWith<RefUpdateException> { database.link("HEAD", "bad name") }
        assertFailsWith<RefUpdateException> { database.link("bad name", "refs/heads/main") }
        assertFailsWith<RefUpdateException> { database.link("HEAD", "HEAD") }
    }

    @Test
    fun updateComparesExpectedOldAfterAcquiringTheLock() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        database.update("refs/heads/main", id(1))

        assertFailsWith<RefUpdateException> {
            database.update("refs/heads/main", id(2), expectedOld = id(9))
        }
        assertEquals(DirectRef("refs/heads/main", id(1)), database.get("refs/heads/main"))
        assertFalse(store.exists("refs/heads/main.lock"))
    }

    @Test
    fun deletePreservesUnrelatedPackedRefLinesAndComments() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            """
            # pack-refs with: peeled fully-peeled sorted
            ${id(1).name()} refs/heads/main
            ${id(2).name()} refs/tags/v1
            ^${id(3).name()}
            # trailing comment
            """.trimIndent().encodeToByteArray()
        )
        val database = RefDatabase(store)

        database.delete("refs/tags/v1", expectedOld = id(2))

        val text = store.read("packed-refs").decodeToString()
        assertTrue("# pack-refs with: peeled fully-peeled sorted" in text)
        assertTrue("${id(1).name()} refs/heads/main" in text)
        assertTrue("# trailing comment" in text)
        assertFalse("refs/tags/v1" in text)
        assertFalse("^${id(3).name()}" in text)
        assertFalse(store.exists("packed-refs.lock"))
        assertNull(database.get("refs/tags/v1"))
        assertEquals(DirectRef("refs/heads/main", id(1)), database.get("refs/heads/main"))
    }

    @Test
    fun updateAndDeleteCanReplaceAPackedRef() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            "# keep me\n${id(1).name()} refs/heads/main\n".encodeToByteArray()
        )
        val database = RefDatabase(store)

        database.update("refs/heads/main", id(2), expectedOld = id(1))
        assertEquals(DirectRef("refs/heads/main", id(2)), database.get("refs/heads/main"))
        assertTrue("# keep me" in store.read("packed-refs").decodeToString())

        database.delete("refs/heads/main", expectedOld = id(2))
        assertNull(database.get("refs/heads/main"))
        assertEquals("# keep me\n", store.read("packed-refs").decodeToString())
    }

    @Test
    fun deleteDoesNotStealAnExistingPackedRefsLock() {
        val store = MemoryFileStore()
        store.write("packed-refs", "${id(1).name()} refs/heads/main\n".encodeToByteArray())
        store.write("packed-refs.lock", "other-owner".encodeToByteArray())
        val database = RefDatabase(store)

        assertFailsWith<RefUpdateException> {
            database.delete("refs/heads/main", expectedOld = id(1))
        }
        assertEquals(DirectRef("refs/heads/main", id(1)), database.get("refs/heads/main"))
        assertContentEquals("other-owner".encodeToByteArray(), store.read("packed-refs.lock"))
        assertFalse(store.exists("refs/heads/main.lock"))
    }

    @Test
    fun deleteAcquiresPackedRefsLockEvenWhenPackedRefsIsAbsent() {
        val store = MemoryFileStore()
        store.write("refs/heads/main", "${id(1).name()}\n".encodeToByteArray())
        val created = mutableListOf<String>()
        val observing = ObservingFileStore(store, onCreated = { created.add(it) })
        val database = RefDatabase(observing)

        database.delete("refs/heads/main", expectedOld = id(1))

        assertEquals(
            listOf("refs/heads/main.lock", "packed-refs.lock"),
            created,
            "delete must take both locks in a fixed order before reading refs"
        )
        assertFalse(store.exists("refs/heads/main.lock"))
        assertFalse(store.exists("packed-refs.lock"))
    }

    @Test
    fun deleteDoesNotRemoveAPackedRefsLockAcquiredAfterPublishing() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            """
            ${id(1).name()} refs/heads/keep
            ${id(2).name()} refs/heads/main
            """.trimIndent().encodeToByteArray()
        )
        var observedPublish = false
        val observing = ObservingFileStore(
            store,
            onMove = { from, to ->
                if (from == "packed-refs.lock" && to == "packed-refs") {
                    observedPublish = true
                    // Simulate another process winning the lock immediately after
                    // our atomic rename released it.
                    store.write("packed-refs.lock", "new-owner".encodeToByteArray())
                }
            }
        )
        val database = RefDatabase(observing)

        database.delete("refs/heads/main", expectedOld = id(2))

        assertTrue(observedPublish, "the rewrite should publish through a rename")
        assertContentEquals(
            "new-owner".encodeToByteArray(),
            store.read("packed-refs.lock"),
            "a lock acquired after our rename must not be deleted by cleanup"
        )
        assertNull(database.get("refs/heads/main"))
        assertEquals(id(1), database.resolve("refs/heads/keep"))
    }

    @Test
    fun deleteDoesNotRemoveAPackedRefsLockAcquiredAfterEmptyingPackedRefs() {
        val store = MemoryFileStore()
        store.write("packed-refs", "${id(1).name()} refs/heads/only\n".encodeToByteArray())
        var observedLockDelete = false
        val observing = ObservingFileStore(
            store,
            onDelete = { path ->
                if (path == "packed-refs.lock") {
                    observedLockDelete = true
                    store.write("packed-refs.lock", "new-owner".encodeToByteArray())
                }
            }
        )
        val database = RefDatabase(observing)

        database.delete("refs/heads/only", expectedOld = id(1))

        assertTrue(observedLockDelete, "an empty rewrite should consume the lock")
        assertFalse(store.exists("packed-refs"))
        assertContentEquals(
            "new-owner".encodeToByteArray(),
            store.read("packed-refs.lock"),
            "cleanup must not delete a lock created after the lock was consumed"
        )
    }

    @Test
    fun corruptLooseRefsAreNotTreatedAsMissing() {
        val store = MemoryFileStore()
        store.write("refs/heads/broken", byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        val database = RefDatabase(store)

        assertFailsWith<IllegalStateException> { database.get("refs/heads/broken") }
        assertFailsWith<IllegalStateException> { database.list("refs/heads/") }
    }
}

/**
 * Test decorator that observes lock-relevant operations. The callbacks run
 * after the delegated operation completes, so they can simulate another process
 * acting in the window between lock release and our cleanup.
 */
private class ObservingFileStore(
    private val delegate: FileStore,
    private val onCreated: (String) -> Unit = {},
    private val onMove: (String, String) -> Unit = { _, _ -> },
    private val onDelete: (String) -> Unit = {}
) : FileStore by delegate {
    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        val created = delegate.createNew(path, data, executable)
        if (created) onCreated(path)
        return created
    }

    override fun move(from: String, to: String) {
        delegate.move(from, to)
        onMove(from, to)
    }

    override fun delete(path: String) {
        delegate.delete(path)
        onDelete(path)
    }
}
