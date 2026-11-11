package org.kgit.core.fs

internal actual fun <T> withFileStoreLock(lock: Any, block: () -> T): T =
    synchronized(lock) { block() }
