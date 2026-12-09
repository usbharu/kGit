package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.storage.RawObject
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@MutationTest
class PackRegistryTest {
    @Test
    fun discoversSeveralPacksAndRefreshesWhenANewOneAppears() {
        val store = MemoryFileStore()
        val firstPayload = "first pack object\n".encodeToByteArray()
        val firstId = PackTestData.objectId(ObjectType.BLOB, firstPayload)
        packWithBlob(firstPayload).writeTo(store, "pack-a")

        val registry = PackRegistry(store)
        assertTrue(runUnderTest { registry.has(firstId) })
        assertEquals(1, runUnderTest { registry.packCount() })
        assertEquals("objects/pack/pack-a.pack", runUnderTest { registry.packPaths().single() })
        assertContentEquals(
            firstPayload,
            runUnderTest { registry.readRaw(firstId) { null }.data }
        )

        val secondPayload = "second pack object\n".encodeToByteArray()
        val secondId = PackTestData.objectId(ObjectType.BLOB, secondPayload)
        packWithBlob(secondPayload).writeTo(store, "pack-b")

        // No explicit refresh: the next operation must notice the new pack.
        assertEquals(2, runUnderTest { registry.packCount() })
        assertTrue(runUnderTest { registry.has(secondId) })
        assertContentEquals(
            secondPayload,
            runUnderTest { registry.readRaw(secondId) { null }.data }
        )
        assertContentEquals(
            firstPayload,
            runUnderTest { registry.readRaw(firstId) { null }.data }
        )

        val thirdPayload = "third pack object\n".encodeToByteArray()
        val thirdId = PackTestData.objectId(ObjectType.BLOB, thirdPayload)
        packWithBlob(thirdPayload).writeTo(store, "pack-c")
        assertContentEquals(
            thirdPayload,
            runUnderTest { registry.readRaw(thirdId) { null }.data }
        )
        assertEquals(3, runUnderTest { registry.packCount() })
    }

    @Test
    fun unionsAbbreviationsAcrossPacks() {
        val store = MemoryFileStore()
        val payloadA = "alpha\n".encodeToByteArray()
        val idA = PackTestData.objectId(ObjectType.BLOB, payloadA)
        val sharedNibble = idA.name()[0]
        val payloadB = payloadWithFirstNibble(sharedNibble, "beta")
        val idB = PackTestData.objectId(ObjectType.BLOB, payloadB)
        packWithBlob(payloadA).writeTo(store, "pack-a")
        packWithBlob(payloadB).writeTo(store, "pack-b")

        val registry = PackRegistry(store)
        val prefixA = idA.name().substring(0, 7)
        val prefixB = idB.name().substring(0, 7)
        assertEquals(listOf(idA), runUnderTest { registry.resolveAbbrev(prefixA) })
        assertEquals(listOf(idB), runUnderTest { registry.resolveAbbrev(prefixB) })
        assertEquals(
            listOf(idA, idB).sortedBy { it.name() },
            runUnderTest { registry.resolveAbbrev(sharedNibble.toString()) }
        )
        assertTrue(runUnderTest { registry.resolveAbbrev("ffff").isEmpty() })
    }

    private fun payloadWithFirstNibble(nibble: Char, label: String): ByteArray {
        var attempt = 0
        while (true) {
            val payload = "$label-$attempt\n".encodeToByteArray()
            if (PackTestData.objectId(ObjectType.BLOB, payload).name()[0] == nibble) {
                return payload
            }
            attempt++
        }
    }

    @Test
    fun resolvesRefDeltaBasesThroughTheLooseResolver() {
        val store = MemoryFileStore()
        val loosePayload = "loose base\n".encodeToByteArray()
        val looseId = PackTestData.objectId(ObjectType.BLOB, loosePayload)
        val resultPayload = "packed delta result\n".encodeToByteArray()
        val resultId = PackTestData.objectId(ObjectType.BLOB, resultPayload)
        PackBuilder().apply {
            addRefDeltaById(looseId, ObjectType.BLOB, loosePayload.size, resultPayload)
        }.build().writeTo(store)

        val registry = PackRegistry(store)
        assertTrue(runUnderTest { registry.has(resultId) })
        val resolved = runUnderTest {
            registry.readRaw(resultId) { id ->
                if (id == looseId) RawObject(looseId, ObjectType.BLOB, loosePayload) else null
            }
        }
        assertContentEquals(resultPayload, resolved.data)
        assertEquals(ObjectType.BLOB, resolved.type)
    }

    @Test
    fun resolvesRefDeltaBasesFromAnotherPack() {
        val store = MemoryFileStore()
        val basePayload = "base stored in pack a\n".encodeToByteArray()
        val baseId = PackTestData.objectId(ObjectType.BLOB, basePayload)
        val resultPayload = "delta stored in pack b\n".encodeToByteArray()
        val resultId = PackTestData.objectId(ObjectType.BLOB, resultPayload)
        PackBuilder().apply { addBase(ObjectType.BLOB, basePayload) }
            .build()
            .writeTo(store, "pack-a")
        PackBuilder().apply {
            addRefDeltaById(baseId, ObjectType.BLOB, basePayload.size, resultPayload)
        }.build().writeTo(store, "pack-b")

        val registry = PackRegistry(store)
        assertEquals(2, runUnderTest { registry.packCount() })
        val resolved = runUnderTest { registry.readRaw(resultId) { null } }
        assertContentEquals(resultPayload, resolved.data)
        assertEquals(ObjectType.BLOB, resolved.type)
    }

    @Test
    fun missingObjectsAndEmptyDirectoriesAreHandled() {
        val store = MemoryFileStore()
        val absentId = ObjectId.fromString("a".repeat(40))
        val registry = PackRegistry(store)
        assertFalse(runUnderTest { registry.has(absentId) })
        assertEquals(0, runUnderTest { registry.packCount() })
        assertTrue(runUnderTest { registry.resolveAbbrev("abcd").isEmpty() })

        assertFailsWith<NoSuchObjectException> {
            runUnderTest { registry.readRaw(absentId) { null } }
        }

        store.mkdirs("objects/pack")
        assertEquals(0, runUnderTest { registry.packCount() })
        assertTrue(runUnderTest { registry.packPaths().isEmpty() })
    }

    @Test
    fun detectsCrossPackDeltaCycles() {
        val store = MemoryFileStore()
        val payloadA = "object a\n".encodeToByteArray()
        val payloadB = "object b\n".encodeToByteArray()
        val idA = PackTestData.objectId(ObjectType.BLOB, payloadA)
        val idB = PackTestData.objectId(ObjectType.BLOB, payloadB)
        PackBuilder().apply {
            addRefDeltaById(idB, ObjectType.BLOB, payloadB.size, payloadA)
        }.build().writeTo(store, "pack-a")
        PackBuilder().apply {
            addRefDeltaById(idA, ObjectType.BLOB, payloadA.size, payloadB)
        }.build().writeTo(store, "pack-b")

        val registry = PackRegistry(store)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { registry.readRaw(idA) { null } }
        }
        assertTrue("cycle" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun readsDeltaChainsDeeperThanFiftyByDefault() {
        val store = MemoryFileStore()
        val (deepest, expected) = writeDeltaChain(store, links = 60)

        val registry = PackRegistry(store)
        assertContentEquals(expected, runUnderTest { registry.readRaw(deepest) { null }.data })
    }

    @Test
    fun enforcesAnExplicitDeltaDepthLimitAcrossPacks() {
        val store = MemoryFileStore()
        val (deepest, _) = writeDeltaChain(store, links = 52)

        val registry = PackRegistry(store, maxDeltaDepth = 50)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { registry.readRaw(deepest) { null } }
        }
        assertTrue("depth limit" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun toleratesADamagedPackWhileReadablePacksContinueToWork() {
        val store = MemoryFileStore()
        val goodPayload = "good pack object\n".encodeToByteArray()
        val goodId = PackTestData.objectId(ObjectType.BLOB, goodPayload)
        packWithBlob(goodPayload).writeTo(store, "pack-good")

        val damagedPayload = "only in the damaged pack\n".encodeToByteArray()
        val damagedId = PackTestData.objectId(ObjectType.BLOB, damagedPayload)
        val damaged = packWithBlob(damagedPayload)
        val badPack = damaged.pack.copyOf()
        badPack[badPack.size - 1] = (badPack[badPack.size - 1].toInt() xor 1).toByte()
        store.write("objects/pack/pack-damaged.pack", badPack)
        store.write("objects/pack/pack-damaged.idx", damaged.index)

        val registry = PackRegistry(store)
        assertTrue(runUnderTest { registry.has(goodId) })
        assertContentEquals(goodPayload, runUnderTest { registry.readRaw(goodId) { null }.data })
        assertEquals(1, runUnderTest { registry.packCount() })
        assertEquals(
            listOf("objects/pack/pack-good.pack"),
            runUnderTest { registry.packPaths() }
        )

        val diagnostic = runUnderTest { registry.diagnostics() }.single()
        assertEquals("objects/pack/pack-damaged.idx", diagnostic.indexPath)
        assertTrue("checksum" in diagnostic.message, diagnostic.message)
        assertEquals(listOf(damagedId), runUnderTest { registry.resolveAbbrev(damagedId.name()) })

        val missing = assertFailsWith<CorruptPackException> {
            runUnderTest { registry.readRaw(damagedId) { null } }
        }
        assertTrue("damaged pack" in (missing.message ?: ""), missing.message)
        assertFailsWith<CorruptPackException> { runUnderTest { registry.has(damagedId) } }
        assertFailsWith<CorruptPackException> { runUnderTest { registry.strictPacks() } }
    }

    @Test
    fun toleratesADamagedPackIndexWhileReadablePacksContinueToWork() {
        val store = MemoryFileStore()
        val goodPayload = "good pack with damaged index neighbour\n".encodeToByteArray()
        val goodId = PackTestData.objectId(ObjectType.BLOB, goodPayload)
        packWithBlob(goodPayload).writeTo(store, "pack-good")

        val damaged = packWithBlob("damaged index\n".encodeToByteArray())
        store.write("objects/pack/pack-damaged.pack", damaged.pack)
        store.write(
            "objects/pack/pack-damaged.idx",
            damaged.index.copyOfRange(0, damaged.index.size - 8)
        )

        val registry = PackRegistry(store)
        assertTrue(runUnderTest { registry.has(goodId) })
        assertContentEquals(goodPayload, runUnderTest { registry.readRaw(goodId) { null }.data })
        assertEquals(1, runUnderTest { registry.packCount() })
        assertEquals(1, runUnderTest { registry.diagnostics().size })
        assertFailsWith<CorruptPackException> { runUnderTest { registry.strictPacks() } }
    }

    @Test
    fun readsPacksWithArbitraryBaseNamesAndIgnoresUnpairedFiles() {
        val store = MemoryFileStore()
        val payload = "custom pack name\n".encodeToByteArray()
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        packWithBlob(payload).writeTo(store, "custom")
        store.write("objects/pack/multi-pack-index", ByteArray(4))
        store.write("objects/pack/orphan.idx", ByteArray(4))
        store.write("objects/pack/custom.keep", ByteArray(0))
        store.write("objects/pack/custom.rev", ByteArray(4))
        store.write("objects/pack/custom.bitmap", ByteArray(4))
        store.write("objects/pack/custom.mtimes", ByteArray(4))

        val registry = PackRegistry(store)
        assertTrue(runUnderTest { registry.has(id) })
        assertContentEquals(payload, runUnderTest { registry.readRaw(id) { null }.data })
        assertEquals(listOf("objects/pack/custom.pack"), runUnderTest { registry.packPaths() })
    }

    @Test
    fun enforcesTheCumulativeInflationBudgetAcrossPacks() {
        val store = MemoryFileStore()
        val (deepest, _) = writeDeltaChain(store, links = 4, baseSize = 64)
        val registry = PackRegistry(
            store,
            maxDeltaDepth = 50,
            maxCumulativeDeltaBytes = 100
        )
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { registry.readRaw(deepest) { null } }
        }
        assertTrue("cumulative limit" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun enforcesTheConfiguredIndexSizeLimit() {
        val store = MemoryFileStore()
        packWithBlob("index limit\n".encodeToByteArray()).writeTo(store)
        val registry = PackRegistry(store, maxIndexSizeBytes = 64)
        assertEquals(0, runUnderTest { registry.packCount() })
        assertEquals(1, runUnderTest { registry.diagnostics().size })
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { registry.strictPacks() }
        }
        assertTrue("cannot read pack index" in (failure.message ?: ""), failure.message)
    }

    private fun writeDeltaChain(
        store: MemoryFileStore,
        links: Int,
        baseSize: Int = 8
    ): Pair<ObjectId, ByteArray> {
        var payload = ByteArray(baseSize) { 'a'.code.toByte() }
        var id = PackTestData.objectId(ObjectType.BLOB, payload)
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }
            .build()
            .writeTo(store, "pack-${0.toString().padStart(3, '0')}")
        for (link in 1..links) {
            val next = payload + byteArrayOf(('a'.code + (link % 26)).toByte())
            val nextId = PackTestData.objectId(ObjectType.BLOB, next)
            PackBuilder().apply {
                addRefDeltaById(id, ObjectType.BLOB, payload.size, next)
            }.build().writeTo(store, "pack-${link.toString().padStart(3, '0')}")
            payload = next
            id = nextId
        }
        return id to payload
    }

    private fun packWithBlob(payload: ByteArray): PackFixture =
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build()
}
