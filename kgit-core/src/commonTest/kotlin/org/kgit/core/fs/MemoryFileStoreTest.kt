package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemoryFileStoreTest : FileStoreContractTest() {
    override fun newStore(): FileStore = MemoryFileStore()

    @Test
    fun clockControlsModificationTimes() {
        var now = 1_000L
        val store = MemoryFileStore { now }

        store.write("a", byteArrayOf(1))
        assertEquals(1_000L, store.lastModified("a"))

        now = 2_000L
        store.write("b", byteArrayOf(2))
        assertEquals(2_000L, store.lastModified("b"))
        assertEquals(1_000L, store.lastModified("a"))

        store.setLastModified("a", 5_000L)
        assertEquals(5_000L, store.lastModified("a"))

        store.advanceTime(500L)
        store.write("c", byteArrayOf(3))
        assertEquals(2_500L, store.lastModified("c"))
    }

    @Test
    fun executableMetadataSurvivesMoves() {
        val store = MemoryFileStore()
        store.write("bin/run", "x".encodeToByteArray(), executable = true)
        assertTrue(store.isExecutable("bin/run"))
        store.move("bin/run", "bin/moved")
        assertTrue(store.isExecutable("bin/moved"))
        store.setExecutable("bin/moved", false)
        assertFalse(store.isExecutable("bin/moved"))
    }
}
