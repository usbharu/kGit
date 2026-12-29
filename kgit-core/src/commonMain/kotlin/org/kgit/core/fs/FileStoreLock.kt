package org.kgit.core.fs

/**
 * Runs [block] while holding an exclusive lock identified by [lock].
 *
 * `MemoryFileStore` uses this to make its existence-check-plus-insert sequence
 * atomic. Locks are per [lock] object and reentrant for the same thread or
 * worker, so a nested call with the same lock succeeds and holding one lock
 * never blocks callers that use a different lock. JVM maps this to
 * `synchronized(lock)`; JavaScript targets are single-threaded; Kotlin/Native
 * tracks ownership per lock object and parks only contenders for that object.
 */
internal expect fun <T> withFileStoreLock(lock: Any, block: () -> T): T
