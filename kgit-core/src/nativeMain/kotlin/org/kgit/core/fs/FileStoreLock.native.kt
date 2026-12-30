@file:OptIn(
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    kotlin.experimental.ExperimentalNativeApi::class
)

package org.kgit.core.fs

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.plusAssign
import kotlin.native.concurrent.ThreadLocal
import kotlin.native.ref.WeakReference

/**
 * Per-thread identity token used to recognise reentrant acquisition of the
 * same lock. Each Kotlin/Native thread, including worker threads, gets its own
 * `CurrentThreadToken` instance because of `@ThreadLocal`.
 */
@ThreadLocal
private object CurrentThreadToken {
    val token: Any = Any()
}

private class LockState {
    val owner = AtomicReference<Any?>(null)
    val depth = AtomicInt(0)
}

private class LockEntry(
    lock: Any,
    val state: LockState
) {
    private val key = WeakReference(lock)

    fun matches(candidate: Any): Boolean = key.value === candidate

    fun isCollected(): Boolean = key.value == null
}

private val entries = AtomicReference<List<LockEntry>>(emptyList())

/**
 * Yields the current OS thread while waiting for a contended lock so other
 * Kotlin/Native threads and the garbage collector are not starved.
 */
internal expect fun yieldFileStoreLockWait()

private fun lockStateFor(lock: Any): LockState {
    while (true) {
        val current = entries.load()
        for (entry in current) {
            if (entry.matches(lock)) return entry.state
        }
        val live = current.filterNot { it.isCollected() }
        val state = LockState()
        if (entries.compareAndSet(current, live + LockEntry(lock, state))) {
            return state
        }
    }
}

internal actual fun <T> withFileStoreLock(lock: Any, block: () -> T): T {
    val state = lockStateFor(lock)
    val self = CurrentThreadToken.token
    if (state.owner.load() === self) {
        state.depth += 1
    } else {
        // Spin only until this specific lock object is released by its owner.
        // A single atomic owner swap publishes ownership; only the owner
        // mutates depth, and a different lock object never contends here.
        while (!state.owner.compareAndSet(null, self)) {
            // Yield on contention so the holder and GC can make progress on
            // machines with fewer CPUs than runnable Kotlin/Native threads.
            yieldFileStoreLockWait()
        }
        state.depth.store(1)
    }
    try {
        return block()
    } finally {
        if (state.depth.addAndFetch(-1) == 0) {
            state.owner.store(null)
        }
    }
}
