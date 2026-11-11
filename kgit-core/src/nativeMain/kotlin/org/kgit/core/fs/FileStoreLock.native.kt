package org.kgit.core.fs

import kotlin.concurrent.AtomicReference

private val held = Any()
private val mutex = AtomicReference<Any?>(null)

internal actual fun <T> withFileStoreLock(lock: Any, block: () -> T): T {
    while (!mutex.compareAndSet(null, held)) {
        // Spin; this lock only guards short in-memory bookkeeping.
    }
    try {
        return block()
    } finally {
        mutex.value = null
    }
}
