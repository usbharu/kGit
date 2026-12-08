package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.fs.MemoryFileStore.SpecialFileType
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class WorktreeTransactionsTest {
    @Test
    fun captureRecursesThroughDirectoriesWithoutReadingSpecialFiles() {
        val store = MemoryFileStore()
        store.mkdirs("tree")
        store.write("tree/file.txt", "kept".encodeToByteArray())
        store.writeSpecialFile("tree/pipe", SpecialFileType.FIFO)

        val snapshots = runUnderTest { WorktreeTransactions.capture(store, listOf("tree")) }

        assertEquals(WorktreeSnapshot.Directory, snapshots["tree"])
        assertContentEquals(
            "kept".encodeToByteArray(),
            (snapshots["tree/file.txt"] as WorktreeSnapshot.File).data
        )
        assertTrue(
            snapshots["tree/pipe"] is WorktreeSnapshot.NonRegular,
            "a FIFO must be recorded as a non-regular marker, not read"
        )
    }

    @Test
    fun rollbackReportsNonRegularEntriesItCannotRecreate() {
        val store = MemoryFileStore()
        store.mkdirs("tree")
        store.writeSpecialFile("tree/pipe", SpecialFileType.FIFO)
        val snapshots = WorktreeTransactions.capture(store, listOf("tree"))

        store.deleteRecursively("tree")
        store.write("tree", "replacement".encodeToByteArray())

        val errors = runUnderTest { WorktreeTransactions.rollback(store, snapshots, listOf("tree")) }

        assertTrue(
            errors.any { "cannot recreate" in it },
            "rollback must be explicit about the lost FIFO: $errors"
        )
        assertTrue(store.isDirectory("tree"))
        assertTrue(store.list("tree").isEmpty())
    }

    @Test
    fun rollbackRestoresRawSymbolicLinkTargetsByteForByte() {
        val store = MemoryFileStore()
        val original = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        store.writeSymbolicLinkBytes("link", original)
        val snapshots = WorktreeTransactions.capture(store, listOf("link"))

        store.writeSymbolicLinkBytes("link", byteArrayOf('x'.code.toByte()))

        assertEquals(
            emptyList(),
            runUnderTest { WorktreeTransactions.rollback(store, snapshots, listOf("link")) }
        )
        assertContentEquals(original, store.readSymbolicLinkBytes("link"))
    }
}
