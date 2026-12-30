package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class RefDatabaseTest {
    private fun id(value: Int): ObjectId =
        ObjectId.fromString(value.toString(16).padStart(40, '0'))

    @Test
    fun headSupportsSymbolicAndDetachedForms() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        assertNull(runUnderTest { database.head() })

        runUnderTest { database.setHeadSymbolic("refs/heads/main") }
        assertEquals(SymbolicRef("HEAD", "refs/heads/main"), runUnderTest { database.head() })
        assertNull(runUnderTest { database.resolve("HEAD") })

        store.write("refs/heads/main", "${id(1).name()}\n".encodeToByteArray())
        assertEquals(id(1), runUnderTest { database.resolve("HEAD") })

        runUnderTest { database.setHeadDetached(id(2)) }
        assertEquals(DirectRef("HEAD", id(2)), runUnderTest { database.head() })
        assertEquals(id(2), runUnderTest { database.resolve("HEAD") })
    }

    @Test
    fun symbolicRefsAreFollowedAndCyclesAreDetected() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.link("refs/heads/a", "refs/heads/b") }
        runUnderTest { database.link("refs/heads/b", "refs/heads/c") }
        runUnderTest { database.update("refs/heads/c", id(3)) }
        assertEquals(id(3), runUnderTest { database.resolve("refs/heads/a") })
        assertEquals(id(3), runUnderTest { database.resolve("refs/heads/b") })

        runUnderTest { database.link("refs/heads/c", "refs/heads/a") }
        assertFailsWith<IllegalStateException> { runUnderTest { database.resolve("refs/heads/a") } }

        runUnderTest { database.delete("refs/heads/c") }
        runUnderTest { database.setHeadSymbolic("refs/heads/missing") }
        assertNull(runUnderTest { database.resolve("HEAD") })
    }

    @Test
    fun symbolicRefsUnderRefsCanTargetRootAndPseudoRefs() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.setHeadSymbolic("refs/heads/main") }
        runUnderTest { database.update("refs/heads/main", id(1)) }
        runUnderTest { database.update("ORIG_HEAD", id(2)) }

        runUnderTest { database.link("refs/heads/alias", "HEAD") }
        assertEquals(
            SymbolicRef("refs/heads/alias", "HEAD"),
            runUnderTest { database.get("refs/heads/alias") }
        )
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/alias") })

        runUnderTest { database.link("refs/heads/from-orig", "ORIG_HEAD") }
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/from-orig") })

        // Git-written refs under refs/ may point at HEAD as well.
        store.write("refs/heads/manual", "ref: HEAD\n".encodeToByteArray())
        assertEquals(
            SymbolicRef("refs/heads/manual", "HEAD"),
            runUnderTest { database.get("refs/heads/manual") }
        )
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/manual") })

        val transaction = runUnderTest {
            database.beginTransaction(
                listOf(RefChange.Symbolic("refs/heads/tx-alias", "HEAD"))
            )
        }
        runUnderTest { transaction.publish() }
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/tx-alias") })

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.link("refs/heads/self", "refs/heads/self") }
        }
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.link("refs/heads/bad", "config") }
        }
    }

    @Test
    fun symbolicChainsAtGitsDepthLimitResolveAsDangling() {
        assertEquals(5, RefDatabase.MAX_SYMBOLIC_DEPTH)
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        // Four symbolic hops followed by a direct ref resolve, matching Git.
        for (index in 0 until RefDatabase.MAX_SYMBOLIC_DEPTH - 1) {
            runUnderTest { database.link("refs/heads/r$index", "refs/heads/r${index + 1}") }
        }
        runUnderTest { database.update("refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH - 1}", id(1)) }
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/r0") })

        // A fifth symbolic ref exceeds Git's SYMREF_MAXDEPTH and is dangling.
        runUnderTest {
            database.link(
                "refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH - 1}",
                "refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH}"
            )
        }
        runUnderTest { database.update("refs/heads/r${RefDatabase.MAX_SYMBOLIC_DEPTH}", id(2)) }
        assertNull(runUnderTest { database.resolve("refs/heads/r0") })
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/r1") })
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

        assertEquals(DirectRef("refs/heads/main", id(1)), runUnderTest { database.get("refs/heads/main") })
        assertEquals(
            DirectRef("refs/tags/v1.0.0", id(2), id(3)),
            runUnderTest { database.get("refs/tags/v1.0.0") }
        )

        store.write("refs/heads/main", "${id(4).name()}\n".encodeToByteArray())
        assertEquals(DirectRef("refs/heads/main", id(4)), runUnderTest { database.get("refs/heads/main") })
        assertEquals(
            listOf("refs/heads/main", "refs/tags/v1.0.0"),
            runUnderTest { database.list() }.map { it.name }
        )
    }

    @Test
    fun listHonoursPrefixesAndExcludesHeadByDefault() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.setHeadSymbolic("refs/heads/b") }
        runUnderTest { database.update("refs/heads/b", id(2)) }
        runUnderTest { database.update("refs/heads/a", id(1)) }
        runUnderTest { database.update("refs/tags/v1", id(3)) }

        assertEquals(
            listOf("refs/heads/a", "refs/heads/b", "refs/tags/v1"),
            runUnderTest { database.list() }.map { it.name }
        )
        assertEquals(
            listOf("refs/heads/a", "refs/heads/b"),
            runUnderTest { database.list("refs/heads/") }.map { it.name }
        )
        assertEquals(listOf("refs/tags/v1"), runUnderTest { database.list("refs/tags/") }.map { it.name })
        assertEquals(listOf("refs/heads/a"), runUnderTest { database.list("refs/heads/a") }.map { it.name })
        assertEquals(listOf("HEAD"), runUnderTest { database.list("HEAD") }.map { it.name })
    }

    @Test
    fun oneLevelPseudoRefsCanBeReadWrittenAndDeleted() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)

        runUnderTest { database.update("ORIG_HEAD", id(1)) }
        assertEquals(DirectRef("ORIG_HEAD", id(1)), runUnderTest { database.get("ORIG_HEAD") })
        assertEquals(id(1), runUnderTest { database.resolve("ORIG_HEAD") })
        assertEquals(listOf("ORIG_HEAD"), runUnderTest { database.list("ORIG_HEAD") }.map { it.name })

        runUnderTest { database.update("ORIG_HEAD", id(2), expectedOld = id(1)) }
        assertEquals(id(2), runUnderTest { database.resolve("ORIG_HEAD") })
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.update("ORIG_HEAD", id(3), expectedOld = id(1)) }
        }

        runUnderTest { database.writeDirect("AUTO_MERGE", id(4)) }
        assertEquals(id(4), runUnderTest { database.resolve("AUTO_MERGE") })

        runUnderTest { database.delete("ORIG_HEAD", expectedOld = id(2)) }
        assertNull(runUnderTest { database.get("ORIG_HEAD") })
        assertFailsWith<RefUpdateException> { runUnderTest { database.update("bad name", id(1)) } }
        assertFailsWith<RefUpdateException> { runUnderTest { database.update("lowercase", id(1)) } }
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

        assertEquals(DirectRef("FETCH_HEAD", id(1)), runUnderTest { database.get("FETCH_HEAD") })
        assertEquals(id(1), runUnderTest { database.resolve("FETCH_HEAD") })
    }

    @Test
    fun detachedHeadCannotBeDeleted() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.setHeadDetached(id(1)) }

        assertFailsWith<RefUpdateException> { runUnderTest { database.delete("HEAD") } }
        assertEquals(DirectRef("HEAD", id(1)), runUnderTest { database.get("HEAD") })
    }

    @Test
    fun expectedZeroRejectsAnExistingSymbolicRef() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.update("refs/heads/main", id(1)) }
        runUnderTest { database.link("refs/heads/alias", "refs/heads/main") }

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.writeDirect("refs/heads/alias", id(2), expectedOld = ObjectId.ZERO) }
        }
        // A non-zero expected value cannot be compared with a symbolic ref.
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.writeDirect("refs/heads/alias", id(2), expectedOld = id(1)) }
        }
        assertEquals(SymbolicRef("refs/heads/alias", "refs/heads/main"), runUnderTest { database.get("refs/heads/alias") })
    }

    @Test
    fun updateIsAtomicAndChecksExpectedOldValues() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)

        runUnderTest { database.update("refs/heads/main", id(1)) }
        assertEquals("${id(1).name()}\n", store.read("refs/heads/main").decodeToString())

        runUnderTest { database.update("refs/heads/main", id(2), expectedOld = id(1)) }
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/main") })

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.update("refs/heads/main", id(3), expectedOld = id(1)) }
        }
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/main") })
        assertFalse(store.exists("refs/heads/main.lock"), "failed update must remove its own lock")

        runUnderTest { database.update("refs/heads/new", id(4), expectedOld = ObjectId.ZERO) }
        assertEquals(id(4), runUnderTest { database.resolve("refs/heads/new") })
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.update("refs/heads/new", id(5), expectedOld = ObjectId.ZERO) }
        }
        assertFalse(store.exists("refs/heads/new.lock"))

        assertFailsWith<RefUpdateException> { runUnderTest { database.update("bad name", id(1)) } }
    }

    @Test
    fun updateRefusesSymbolicRefsAndExistingLocks() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.update("refs/heads/main", id(1)) }
        runUnderTest { database.link("refs/heads/alias", "refs/heads/main") }

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.update("refs/heads/alias", id(2)) }
        }
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/alias") })

        store.write("refs/heads/main.lock", "someone-else".encodeToByteArray())
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.update("refs/heads/main", id(2)) }
        }
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/main") })
        assertContentEquals(
            "someone-else".encodeToByteArray(),
            store.read("refs/heads/main.lock"),
            "a lock owned by another process must never be deleted or overwritten"
        )
        store.delete("refs/heads/main.lock")
        runUnderTest { database.update("refs/heads/main", id(2)) }
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/main") })
    }

    @Test
    fun writeDirectOverwritesSymbolicRefsForNoDerefUse() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.setHeadSymbolic("refs/heads/main") }

        runUnderTest { database.writeDirect("HEAD", id(7)) }
        assertEquals(DirectRef("HEAD", id(7)), runUnderTest { database.get("HEAD") })
        assertEquals(id(7), runUnderTest { database.resolve("HEAD") })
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

        runUnderTest { database.delete("refs/heads/main", expectedOld = id(1)) }
        assertNull(runUnderTest { database.get("refs/heads/main") })
        assertEquals(id(2), runUnderTest { database.resolve("refs/tags/v1") })
        assertEquals(id(3), (runUnderTest { database.get("refs/tags/v1") } as DirectRef).peeledObjectId)

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.delete("refs/tags/v1", expectedOld = id(1)) }
        }
        assertEquals(id(2), runUnderTest { database.resolve("refs/tags/v1") })

        runUnderTest { database.delete("refs/tags/v1", expectedOld = id(2)) }
        assertNull(runUnderTest { database.get("refs/tags/v1") })
        assertFalse(store.exists("packed-refs"))

        runUnderTest { database.delete("refs/heads/missing") }
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.delete("refs/heads/missing", expectedOld = id(1)) }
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

        runUnderTest { database.delete("refs/heads/main", expectedOld = id(1)) }
        assertFalse(store.exists("logs/refs/heads/main"))

        store.write(
            "logs/refs/heads/stale",
            "${"0".repeat(40)} ${id(1).name()} A <a@example.com> 1700000000 +0000\tstale\n"
                .encodeToByteArray()
        )
        runUnderTest { database.delete("refs/heads/stale") }
        assertFalse(store.exists("logs/refs/heads/stale"))

        // A failed expected-old check must leave both the ref and its log.
        store.write("refs/heads/kept", "${id(2).name()}\n".encodeToByteArray())
        store.write(
            "logs/refs/heads/kept",
            "${"0".repeat(40)} ${id(2).name()} A <a@example.com> 1700000000 +0000\tkeep\n"
                .encodeToByteArray()
        )
        assertFailsWith<RefUpdateException> {
            runUnderTest { database.delete("refs/heads/kept", expectedOld = id(1)) }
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

        runUnderTest { database.delete("refs/heads/main", expectedOld = id(2)) }
        assertNull(runUnderTest { database.get("refs/heads/main") })
        assertFalse(store.exists("packed-refs"))
    }

    @Test
    fun transactionDeleteLockContentionLeavesUpdatesUnapplied() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.update("refs/heads/aupdate", id(1)) }
        runUnderTest { database.update("refs/heads/zdelete", id(2)) }
        store.write("refs/heads/zdelete.lock", "other-owner".encodeToByteArray())

        assertFailsWith<RefUpdateException> {
            runUnderTest {
                database.beginTransaction(
                    listOf(
                        RefChange.Direct("refs/heads/aupdate", id(3), id(1)),
                        RefChange.Delete("refs/heads/zdelete", id(2))
                    )
                )
            }
        }

        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/aupdate") })
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/zdelete") })
        assertFalse(store.exists("refs/heads/aupdate.lock"))
        assertContentEquals(
            "other-owner".encodeToByteArray(),
            store.read("refs/heads/zdelete.lock"),
            "a lock owned by another writer must never be removed"
        )
    }

    @Test
    fun transactionDeleteRemovesLoosePackedAndReflogEntries() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            """
            ${id(1).name()} refs/heads/packed
            ${id(2).name()} refs/heads/keep
            """.trimIndent().encodeToByteArray()
        )
        store.write("refs/heads/loose", "${id(3).name()}\n".encodeToByteArray())
        store.write(
            "logs/refs/heads/loose",
            "${"0".repeat(40)} ${id(3).name()} A <a@example.com> 1700000000 +0000\tcreate\n"
                .encodeToByteArray()
        )
        val database = RefDatabase(store)
        runUnderTest { database.setHeadSymbolic("refs/heads/loose") }
        runUnderTest { database.update("refs/heads/new", id(4)) }

        val transaction = runUnderTest {
            database.beginTransaction(
                listOf(
                    RefChange.Direct("refs/heads/new", id(6), id(4)),
                    RefChange.Delete("refs/heads/loose", id(3)),
                    RefChange.Delete("refs/heads/packed", id(1))
                )
            )
        }
        runUnderTest { transaction.publish() }

        assertEquals(id(6), runUnderTest { database.resolve("refs/heads/new") })
        assertNull(runUnderTest { database.resolve("refs/heads/loose") })
        assertNull(runUnderTest { database.resolve("refs/heads/packed") })
        assertEquals(id(2), runUnderTest { database.resolve("refs/heads/keep") })
        assertFalse(store.exists("logs/refs/heads/loose"))
        assertFalse(store.exists("refs/heads/packed.lock"))
        assertFalse(store.exists("refs/heads/loose.lock"))
        assertFalse(store.exists("packed-refs.lock"))
        assertEquals(
            "${id(2).name()} refs/heads/keep",
            store.read("packed-refs").decodeToString()
        )
    }

    @Test
    fun linkValidatesNameAndTarget() {
        val database = RefDatabase(MemoryFileStore())
        runUnderTest { database.link("HEAD", "refs/heads/main") }
        assertEquals(SymbolicRef("HEAD", "refs/heads/main"), runUnderTest { database.get("HEAD") })

        assertFailsWith<RefUpdateException> { runUnderTest { database.link("HEAD", "bad name") } }
        assertFailsWith<RefUpdateException> { runUnderTest { database.link("bad name", "refs/heads/main") } }
        assertFailsWith<RefUpdateException> { runUnderTest { database.link("HEAD", "HEAD") } }
    }

    @Test
    fun updateComparesExpectedOldAfterAcquiringTheLock() {
        val store = MemoryFileStore()
        val database = RefDatabase(store)
        runUnderTest { database.update("refs/heads/main", id(1)) }

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.update("refs/heads/main", id(2), expectedOld = id(9)) }
        }
        assertEquals(DirectRef("refs/heads/main", id(1)), runUnderTest { database.get("refs/heads/main") })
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

        runUnderTest { database.delete("refs/tags/v1", expectedOld = id(2)) }

        val text = store.read("packed-refs").decodeToString()
        assertTrue("# pack-refs with: peeled fully-peeled sorted" in text)
        assertTrue("${id(1).name()} refs/heads/main" in text)
        assertTrue("# trailing comment" in text)
        assertFalse("refs/tags/v1" in text)
        assertFalse("^${id(3).name()}" in text)
        assertFalse(store.exists("packed-refs.lock"))
        assertNull(runUnderTest { database.get("refs/tags/v1") })
        assertEquals(DirectRef("refs/heads/main", id(1)), runUnderTest { database.get("refs/heads/main") })
    }

    @Test
    fun updateAndDeleteCanReplaceAPackedRef() {
        val store = MemoryFileStore()
        store.write(
            "packed-refs",
            "# keep me\n${id(1).name()} refs/heads/main\n".encodeToByteArray()
        )
        val database = RefDatabase(store)

        runUnderTest { database.update("refs/heads/main", id(2), expectedOld = id(1)) }
        assertEquals(DirectRef("refs/heads/main", id(2)), runUnderTest { database.get("refs/heads/main") })
        assertTrue("# keep me" in store.read("packed-refs").decodeToString())

        runUnderTest { database.delete("refs/heads/main", expectedOld = id(2)) }
        assertNull(runUnderTest { database.get("refs/heads/main") })
        assertEquals("# keep me\n", store.read("packed-refs").decodeToString())
    }

    @Test
    fun deleteDoesNotStealAnExistingPackedRefsLock() {
        val store = MemoryFileStore()
        store.write("packed-refs", "${id(1).name()} refs/heads/main\n".encodeToByteArray())
        store.write("packed-refs.lock", "other-owner".encodeToByteArray())
        val database = RefDatabase(store)

        assertFailsWith<RefUpdateException> {
            runUnderTest { database.delete("refs/heads/main", expectedOld = id(1)) }
        }
        assertEquals(DirectRef("refs/heads/main", id(1)), runUnderTest { database.get("refs/heads/main") })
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

        runUnderTest { database.delete("refs/heads/main", expectedOld = id(1)) }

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

        runUnderTest { database.delete("refs/heads/main", expectedOld = id(2)) }

        assertTrue(observedPublish, "the rewrite should publish through a rename")
        assertContentEquals(
            "new-owner".encodeToByteArray(),
            store.read("packed-refs.lock"),
            "a lock acquired after our rename must not be deleted by cleanup"
        )
        assertNull(runUnderTest { database.get("refs/heads/main") })
        assertEquals(id(1), runUnderTest { database.resolve("refs/heads/keep") })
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

        runUnderTest { database.delete("refs/heads/only", expectedOld = id(1)) }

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

        assertFailsWith<IllegalStateException> { runUnderTest { database.get("refs/heads/broken") } }
        assertFailsWith<IllegalStateException> { runUnderTest { database.list("refs/heads/") } }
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
