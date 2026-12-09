package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * In-memory-only behaviors that do not belong in the cross-implementation
 * contract (clock control and metadata preservation across moves).
 *
 * They are kept in a separate test class because the Kotlin/JS test adapter
 * registers at most 24 tests per class; the contract itself already has 23.
 */
@MutationTest
class MemoryFileStoreBehaviorTest {
    @Test
    fun clockControlsModificationTimes() {
        var now = 1_000L
        val store = MemoryFileStore { now }

        runUnderTest { store.write("a", byteArrayOf(1)) }
        assertEquals(1_000L, runUnderTest { store.lastModified("a") })

        now = 2_000L
        runUnderTest { store.write("b", byteArrayOf(2)) }
        assertEquals(2_000L, runUnderTest { store.lastModified("b") })
        assertEquals(1_000L, runUnderTest { store.lastModified("a") })

        runUnderTest { store.setLastModified("a", 5_000L) }
        assertEquals(5_000L, runUnderTest { store.lastModified("a") })

        runUnderTest { store.advanceTime(500L) }
        runUnderTest { store.write("c", byteArrayOf(3)) }
        assertEquals(2_500L, runUnderTest { store.lastModified("c") })
    }

    @Test
    fun executableMetadataSurvivesMoves() {
        val store = MemoryFileStore()
        runUnderTest { store.write("bin/run", "x".encodeToByteArray(), executable = true) }
        assertTrue(runUnderTest { store.isExecutable("bin/run") })
        runUnderTest { store.move("bin/run", "bin/moved") }
        assertTrue(runUnderTest { store.isExecutable("bin/moved") })
        runUnderTest { store.setExecutable("bin/moved", false) }
        assertFalse(runUnderTest { store.isExecutable("bin/moved") })
    }
}
