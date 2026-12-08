package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileInfo
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Repeatedly adds packs while several threads refresh and read the registry.
 * A stale snapshot published after a newer one would make the observed pack
 * count go backwards or hide an already-published object.
 */
class PackRegistryConcurrencyTest {
    @Test
    fun concurrentRefreshesNeverPublishStaleSnapshotsOrMissNewPacks() {
        val store = SynchronizedStore()
        val registry = PackRegistry(store)
        val published = CopyOnWriteArrayList<ObjectId>()
        val payloads = ConcurrentHashMap<ObjectId, ByteArray>()
        val failures = ConcurrentLinkedQueue<Throwable>()
        val stop = AtomicBoolean(false)
        val highestCount = AtomicInteger(0)

        val readers = (1..4).map {
            Thread {
                while (!stop.get()) {
                    try {
                        // Read the global maximum before the call, not after:
                        // another reader may advance it with a count observed
                        // after this call started, and comparing our older
                        // count against that newer maximum is a false positive.
                        val before = highestCount.get()
                        val count = registry.packCount()
                        if (count < before) {
                            throw AssertionError(
                                "pack count went backwards: saw $count after $before"
                            )
                        }
                        highestCount.accumulateAndGet(count) { current, observed ->
                            maxOf(current, observed)
                        }
                        for (id in published) {
                            if (!registry.has(id)) {
                                throw AssertionError("registry missed packed object ${id.name()}")
                            }
                            val raw = registry.readRaw(id) { null }
                            if (raw.id != id) {
                                throw AssertionError(
                                    "registry returned ${raw.id.name()} for ${id.name()}"
                                )
                            }
                            assertContentEquals(payloads.getValue(id), raw.data)
                        }
                    } catch (failure: Throwable) {
                        failures.add(failure)
                        stop.set(true)
                    }
                }
            }.apply { start() }
        }

        try {
            for (round in 0 until 40) {
                val payload = "concurrent pack $round\n".encodeToByteArray()
                val id = PackTestData.objectId(ObjectType.BLOB, payload)
                PackBuilder().apply { addBase(ObjectType.BLOB, payload) }
                    .build()
                    .writeTo(store, "pack-${round.toString().padStart(3, '0')}")
                payloads[id] = payload
                published.add(id)
                Thread.yield()
            }
        } finally {
            stop.set(true)
            readers.forEach { it.join(10_000) }
        }

        assertTrue(readers.none { it.isAlive }, "reader threads did not finish")
        assertTrue(failures.isEmpty(), failures.firstOrNull()?.stackTraceToString() ?: "")
        assertEquals(40, registry.packCount())
        for (round in 0 until 40) {
            val payload = "concurrent pack $round\n".encodeToByteArray()
            val id = PackTestData.objectId(ObjectType.BLOB, payload)
            assertTrue(registry.has(id))
            assertContentEquals(payload, registry.readRaw(id) { null }.data)
        }
    }

    /** Serializes individual store operations without serializing whole refreshes. */
    private class SynchronizedStore : FileStore {
        private val delegate = MemoryFileStore()
        private val lock = Any()

        override fun exists(path: String) = synchronized(lock) { delegate.exists(path) }
        override fun isDirectory(path: String) = synchronized(lock) { delegate.isDirectory(path) }
        override fun isFile(path: String) = synchronized(lock) { delegate.isFile(path) }
        override fun isSymbolicLink(path: String) = synchronized(lock) {
            delegate.isSymbolicLink(path)
        }
        override fun readSymbolicLink(path: String) = synchronized(lock) {
            delegate.readSymbolicLink(path)
        }
        override fun writeSymbolicLink(path: String, target: String) = synchronized(lock) {
            delegate.writeSymbolicLink(path, target)
        }
        override fun isExecutable(path: String) = synchronized(lock) {
            delegate.isExecutable(path)
        }
        override fun read(path: String) = synchronized(lock) { delegate.read(path) }
        override fun readLimited(path: String, maxBytes: Long) = synchronized(lock) {
            delegate.readLimited(path, maxBytes)
        }
        override fun readRange(path: String, offset: Long, length: Int) = synchronized(lock) {
            delegate.readRange(path, offset, length)
        }
        override fun write(path: String, data: ByteArray, executable: Boolean) = synchronized(lock) {
            delegate.write(path, data, executable)
        }
        override fun createNew(path: String, data: ByteArray, executable: Boolean) =
            synchronized(lock) { delegate.createNew(path, data, executable) }
        override fun mkdirs(path: String) = synchronized(lock) { delegate.mkdirs(path) }
        override fun list(path: String): List<FileInfo> = synchronized(lock) { delegate.list(path) }
        override fun delete(path: String) = synchronized(lock) { delegate.delete(path) }
        override fun deleteRecursively(path: String) = synchronized(lock) {
            delegate.deleteRecursively(path)
        }
        override fun move(from: String, to: String) = synchronized(lock) {
            delegate.move(from, to)
        }
        override fun size(path: String) = synchronized(lock) { delegate.size(path) }
        override fun lastModified(path: String) = synchronized(lock) { delegate.lastModified(path) }
        override fun setExecutable(path: String, executable: Boolean) = synchronized(lock) {
            delegate.setExecutable(path, executable)
        }
    }
}
