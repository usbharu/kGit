package org.kgit.core.fs

// WasmJs currently runs on one JavaScript thread, so no extra locking is needed.
internal actual fun <T> withFileStoreLock(lock: Any, block: () -> T): T = block()
