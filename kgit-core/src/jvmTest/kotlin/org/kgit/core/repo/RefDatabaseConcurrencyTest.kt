package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.NioFileStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RefDatabaseConcurrencyTest {
    private fun id(value: Int): ObjectId =
        ObjectId.fromString(value.toString(16).padStart(40, '0'))

    @Test
    fun exactlyOneConcurrentExpectedOldUpdateWins() {
        withTempDirectory { directory ->
            val store = NioFileStore(directory)
            val database = RefDatabase(store)
            val initial = id(1)
            database.update("refs/heads/main", initial)

            val threads = 16
            val start = CountDownLatch(1)
            val finished = CountDownLatch(threads)
            val successes = AtomicInteger()
            val mismatches = AtomicInteger()
            val unexpected = AtomicInteger()
            val candidates = (0 until threads).map { id(100 + it) }

            for (candidate in candidates) {
                thread(name = "ref-update-${candidate.name().take(6)}") {
                    try {
                        start.await()
                        database.update("refs/heads/main", candidate, expectedOld = initial)
                        successes.incrementAndGet()
                    } catch (_: RefUpdateException) {
                        mismatches.incrementAndGet()
                    } catch (_: Exception) {
                        unexpected.incrementAndGet()
                    } finally {
                        finished.countDown()
                    }
                }
            }

            start.countDown()
            assertTrue(finished.await(30, TimeUnit.SECONDS), "concurrent updates did not finish")
            assertEquals(0, unexpected.get(), "unexpected exceptions")
            assertEquals(1, successes.get(), "exactly one compare-and-swap must succeed")
            assertEquals(threads - 1, mismatches.get())
            assertTrue(database.resolve("refs/heads/main") in candidates)
            assertFalse(Files.exists(directory.resolve("refs/heads/main.lock")))
        }
    }

    @Test
    fun exactlyOneConcurrentCreateIfAbsentWins() {
        withTempDirectory { directory ->
            val store = NioFileStore(directory)
            val database = RefDatabase(store)
            val threads = 12
            val start = CountDownLatch(1)
            val finished = CountDownLatch(threads)
            val successes = AtomicInteger()
            val mismatches = AtomicInteger()
            val candidates = (0 until threads).map { id(200 + it) }

            for (candidate in candidates) {
                thread {
                    try {
                        start.await()
                        database.update("refs/heads/created", candidate, expectedOld = ObjectId.ZERO)
                        successes.incrementAndGet()
                    } catch (_: RefUpdateException) {
                        mismatches.incrementAndGet()
                    } finally {
                        finished.countDown()
                    }
                }
            }

            start.countDown()
            assertTrue(finished.await(30, TimeUnit.SECONDS), "concurrent creates did not finish")
            assertEquals(1, successes.get())
            assertEquals(threads - 1, mismatches.get())
            assertTrue(database.resolve("refs/heads/created") in candidates)
            assertFalse(Files.exists(directory.resolve("refs/heads/created.lock")))
        }
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-ref-concurrency-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }
}
