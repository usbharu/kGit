package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FileStoreLockNativeTest {
    @Test
    fun reentrantCallOnSameLockDoesNotDeadlock() {
        val lock = Any()
        val events = mutableListOf<String>()

        val result = withFileStoreLock(lock) {
            events.add("outer-enter")
            val nested = withFileStoreLock(lock) {
                events.add("inner")
                "nested-result"
            }
            events.add("outer-exit")
            nested
        }

        assertEquals("nested-result", result)
        assertEquals(listOf("outer-enter", "inner", "outer-exit"), events)
        // The lock must be fully released after the outermost call returns.
        assertEquals("reacquired", withFileStoreLock(lock) { "reacquired" })
    }

    @Test
    fun nestedDifferentLocksDoNotBlockEachOther() {
        val outer = Any()
        val inner = Any()

        val result = withFileStoreLock(outer) {
            withFileStoreLock(inner) {
                withFileStoreLock(outer) { "done" }
            }
        }

        assertEquals("done", result)
    }

    @Test
    fun exceptionUnwindsReentrantDepthAndReleasesLock() {
        val lock = Any()

        assertFailsWith<IllegalStateException> {
            withFileStoreLock(lock) {
                withFileStoreLock(lock) {
                    throw IllegalStateException("boom")
                }
            }
        }

        assertEquals("available", withFileStoreLock(lock) { "available" })
    }
}
