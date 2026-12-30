@file:OptIn(
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
    kotlin.native.concurrent.ObsoleteWorkersApi::class
)

package org.kgit.core.fs

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.minusAssign
import kotlin.concurrent.atomics.plusAssign
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private data class LockContentionTask(
    val lock: Any,
    val active: AtomicInt,
    val maxActive: AtomicInt,
    val errors: AtomicInt,
    val completed: AtomicInt,
    val iterations: Int
)

private data class LockHolderTask(
    val lock: Any,
    val holderEntered: AtomicInt,
    val holderInside: AtomicInt,
    val holderExiting: AtomicInt,
    val releaseHolder: AtomicInt
)

private data class LockWaiterTask(
    val lock: Any,
    val waiterStarted: AtomicInt,
    val waiterEntered: AtomicInt,
    val holderInside: AtomicInt,
    val holderExiting: AtomicInt,
    val errors: AtomicInt
)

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

    @Test
    fun concurrentWorkersObserveMutualExclusionAndReentrancy() {
        val lock = Any()
        val active = AtomicInt(0)
        val maxActive = AtomicInt(0)
        val errors = AtomicInt(0)
        val completed = AtomicInt(0)
        val iterationsPerWorker = 300
        val workerCount = 4
        val workers = List(workerCount) {
            val worker = Worker.start()
            val future = worker.execute(
                TransferMode.SAFE,
                {
                    LockContentionTask(
                        lock,
                        active,
                        maxActive,
                        errors,
                        completed,
                        iterationsPerWorker
                    )
                }
            ) { task ->
                repeat(task.iterations) {
                    withFileStoreLock(task.lock) {
                        val current = task.active.addAndFetch(1)
                        var previous = task.maxActive.load()
                        while (current > previous) {
                            if (task.maxActive.compareAndSet(previous, current)) break
                            previous = task.maxActive.load()
                        }
                        if (current != 1) task.errors += 1
                        // Reentrant acquisition on the same worker must not
                        // deadlock or make the lock visible to another worker.
                        withFileStoreLock(task.lock) {
                            if (task.active.load() != 1) task.errors += 1
                        }
                        var checks = 0
                        while (checks < 200) {
                            if (task.active.load() != 1) task.errors += 1
                            checks++
                        }
                        task.active -= 1
                    }
                    task.completed += 1
                }
            }
            worker to future
        }
        for ((worker, future) in workers) {
            future.result
            worker.requestTermination().result
        }

        assertEquals(0, errors.load())
        assertEquals(1, maxActive.load())
        assertEquals(workerCount * iterationsPerWorker, completed.load())
        assertEquals("released", withFileStoreLock(lock) { "released" })
    }

    @Test
    fun waitingWorkerDoesNotEnterUntilTheHolderReleases() {
        val lock = Any()
        val holderEntered = AtomicInt(0)
        val holderInside = AtomicInt(0)
        val holderExiting = AtomicInt(0)
        val waiterStarted = AtomicInt(0)
        val waiterEntered = AtomicInt(0)
        val releaseHolder = AtomicInt(0)
        val errors = AtomicInt(0)

        val holder = Worker.start()
        val holderFuture = holder.execute(
            TransferMode.SAFE,
            {
                LockHolderTask(
                    lock,
                    holderEntered,
                    holderInside,
                    holderExiting,
                    releaseHolder
                )
            }
        ) { task ->
            withFileStoreLock(task.lock) {
                task.holderInside.store(1)
                task.holderEntered.store(1)
                while (task.releaseHolder.load() == 0) {
                    // Keep holding the lock until the main worker verifies
                    // the waiter is blocked.
                    yieldFileStoreLockWait()
                }
                // Mark the exit inside the critical section so the waiter
                // cannot observe a stale state right after acquiring the lock.
                task.holderExiting.store(1)
                task.holderInside.store(0)
            }
        }

        while (holderEntered.load() == 0) {
            // Wait for the holder to acquire the lock before starting the
            // waiter, so the waiter cannot acquire it first.
            yieldFileStoreLockWait()
        }

        val waiter = Worker.start()
        val waiterFuture = waiter.execute(
            TransferMode.SAFE,
            {
                LockWaiterTask(
                    lock,
                    waiterStarted,
                    waiterEntered,
                    holderInside,
                    holderExiting,
                    errors
                )
            }
        ) { task ->
            task.waiterStarted.store(1)
            withFileStoreLock(task.lock) {
                task.waiterEntered.store(1)
                if (task.holderInside.load() != 0 || task.holderExiting.load() != 1) {
                    task.errors += 1
                }
            }
        }

        while (waiterStarted.load() == 0) {
            // Wait for the waiter to start attempting the lock; main holds no lock.
            yieldFileStoreLockWait()
        }
        var checks = 0
        while (checks < 1000) {
            if (waiterEntered.load() != 0) errors += 1
            yieldFileStoreLockWait()
            checks++
        }
        assertEquals(0, waiterEntered.load(), "waiter entered while holder was active")
        releaseHolder.store(1)
        holderFuture.result
        waiterFuture.result
        holder.requestTermination().result
        waiter.requestTermination().result

        assertEquals(0, errors.load())
        assertEquals(1, waiterEntered.load())
        assertEquals(1, holderExiting.load())
    }
}
