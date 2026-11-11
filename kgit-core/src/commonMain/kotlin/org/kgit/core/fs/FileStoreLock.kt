package org.kgit.core.fs

/**
 * Runs [block] while holding an exclusive lock identified by [lock].
 *
 * `MemoryFileStore` uses this to make its existence-check-plus-insert sequence
 * atomic. JVM maps this to `synchronized`; JavaScript targets are single-threaded;
 * Kotlin/Native uses a mutex.
 */
internal expect fun <T> withFileStoreLock(lock: Any, block: () -> T): T
