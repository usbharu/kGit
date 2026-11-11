package org.kgit.core.fs

// Node.js executes a single JavaScript thread here, so no extra locking is needed.
internal actual fun <T> withFileStoreLock(lock: Any, block: () -> T): T = block()
