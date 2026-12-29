@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)
@file:Suppress("DEPRECATION")

package org.kgit.core.fs

import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.native.concurrent.Worker
import kotlin.native.ref.WeakReference

private const val UNOWNED = -1

/**
 * Reentrancy state for a single lock object.
 *
 * `owner` holds the [Worker.id] of the current owner, or [UNOWNED]. Both
 * fields are only mutated by the owner while `owner` names it, except for the
 * initial `owner.compareAndSet(UNOWNED, self)`, so a single atomic owner swap
 * is enough to publish ownership.
 */
private class LockState {
    val owner = AtomicInt(UNOWNED)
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

private fun lockStateFor(lock: Any): LockState {
    while (true) {
        val current = entries.value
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
    val self = Worker.current.id
    if (state.owner.value == self) {
        state.depth.value += 1
    } else {
        while (!state.owner.compareAndSet(UNOWNED, self)) {
            // Only wait for the same lock object. Parking yields the thread
            // instead of burning CPU while the owner is doing filesystem I/O.
            Worker.current.park(1L)
        }
        state.depth.value = 1
    }
    try {
        return block()
    } finally {
        val remaining = state.depth.value - 1
        state.depth.value = remaining
        if (remaining == 0) {
            state.owner.value = UNOWNED
        }
    }
}
