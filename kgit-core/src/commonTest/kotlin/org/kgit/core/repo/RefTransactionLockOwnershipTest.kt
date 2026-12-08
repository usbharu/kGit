package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * A ref transaction must release every lock it acquired exactly once. These
 * tests simulate another writer recreating an expectation lock immediately after
 * the first release; a second release must not delete that replacement.
 */
@MutationTest
class RefTransactionLockOwnershipTest {
    @Test
    fun abortReleasesAnExpectationLockOnlyOnce() {
        val backing = MemoryFileStore()
        val id = ObjectId.fromRaw(ByteArray(20) { 1 })
        backing.write("refs/heads/main", "${id.name()}\n".encodeToByteArray())
        val lock = "refs/heads/main.lock"
        val store = ReplacementLockStore(backing, lock)
        val database = RefDatabase(store)

        val transaction = database.beginTransaction(
            changes = listOf(
                RefChange.Expect("refs/heads/main", DirectRef("refs/heads/main", id))
            )
        )
        runUnderTest { transaction.abort() }

        assertEquals(1, store.replacements, "the lock was deleted more than once")
        assertTrue(backing.isFile(lock), "a replacement lock created after the first release was lost")
        backing.delete(lock)
    }

    @Test
    fun aPublishFailureReleasesAnExpectationLockOnlyOnce() {
        val backing = MemoryFileStore()
        val oldId = ObjectId.fromRaw(ByteArray(20) { 1 })
        val newId = ObjectId.fromRaw(ByteArray(20) { 2 })
        backing.write("refs/heads/main", "${oldId.name()}\n".encodeToByteArray())
        val guardLock = "refs/heads/main.lock"
        val store = ReplacementLockStore(backing, guardLock, failMoveTo = "refs/heads/target")
        val database = RefDatabase(store)

        val transaction = database.beginTransaction(
            changes = listOf(
                RefChange.Expect("refs/heads/main", DirectRef("refs/heads/main", oldId)),
                RefChange.Direct("refs/heads/target", newId, ObjectId.ZERO)
            )
        )

        assertFailsWith<RefUpdateException> { runUnderTest { transaction.publish() } }

        assertEquals(1, store.replacements, "the guard lock was deleted more than once")
        assertTrue(
            backing.isFile(guardLock),
            "a replacement guard lock created after the first release was lost"
        )
        assertFalse(backing.isFile("refs/heads/target"))
        assertFalse(backing.isFile("refs/heads/target.lock"))
        backing.delete(guardLock)
    }

    private class ReplacementLockStore(
        private val delegate: FileStore,
        private val replacedLock: String,
        private val failMoveTo: String? = null
    ) : FileStore by delegate {
        var replacements = 0
            private set

        override fun delete(path: String) {
            delegate.delete(path)
            if (path == replacedLock && replacements == 0) {
                replacements++
                check(delegate.createNew(replacedLock, "replacement\n".encodeToByteArray())) {
                    "could not simulate a replacement lock"
                }
            }
        }

        override fun move(from: String, to: String) {
            if (to == failMoveTo) {
                throw IllegalStateException("injected move failure: $from -> $to")
            }
            delegate.move(from, to)
        }
    }
}
