package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.storage.RawObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PackRegistryTest {
    @Test
    fun discoversSeveralPacksAndRefreshesWhenANewOneAppears() {
        val store = MemoryFileStore()
        val firstPayload = "first pack object\n".encodeToByteArray()
        val firstId = PackTestData.objectId(ObjectType.BLOB, firstPayload)
        packWithBlob(firstPayload).writeTo(store, "pack-a")

        val registry = PackRegistry(store)
        assertTrue(registry.has(firstId))
        assertEquals(1, registry.packCount())
        assertEquals("objects/pack/pack-a.pack", registry.packPaths().single())
        assertContentEquals(firstPayload, registry.readRaw(firstId) { null }.data)

        val secondPayload = "second pack object\n".encodeToByteArray()
        val secondId = PackTestData.objectId(ObjectType.BLOB, secondPayload)
        packWithBlob(secondPayload).writeTo(store, "pack-b")

        // No explicit refresh: the next operation must notice the new pack.
        assertEquals(2, registry.packCount())
        assertTrue(registry.has(secondId))
        assertContentEquals(secondPayload, registry.readRaw(secondId) { null }.data)
        assertContentEquals(firstPayload, registry.readRaw(firstId) { null }.data)

        val thirdPayload = "third pack object\n".encodeToByteArray()
        val thirdId = PackTestData.objectId(ObjectType.BLOB, thirdPayload)
        packWithBlob(thirdPayload).writeTo(store, "pack-c")
        assertContentEquals(thirdPayload, registry.readRaw(thirdId) { null }.data)
        assertEquals(3, registry.packCount())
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
        assertEquals(listOf(idA), registry.resolveAbbrev(idA.name().substring(0, 7)))
        assertEquals(listOf(idB), registry.resolveAbbrev(idB.name().substring(0, 7)))
        assertEquals(
            listOf(idA, idB).sortedBy { it.name() },
            registry.resolveAbbrev(sharedNibble.toString())
        )
        assertTrue(registry.resolveAbbrev("ffff").isEmpty())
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
        assertTrue(registry.has(resultId))
        val resolved = registry.readRaw(resultId) { id ->
            if (id == looseId) RawObject(looseId, ObjectType.BLOB, loosePayload) else null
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
        assertEquals(2, registry.packCount())
        val resolved = registry.readRaw(resultId) { null }
        assertContentEquals(resultPayload, resolved.data)
        assertEquals(ObjectType.BLOB, resolved.type)
    }

    @Test
    fun missingObjectsAndEmptyDirectoriesAreHandled() {
        val store = MemoryFileStore()
        val registry = PackRegistry(store)
        assertFalse(registry.has(ObjectId.fromString("a".repeat(40))))
        assertEquals(0, registry.packCount())
        assertTrue(registry.resolveAbbrev("abcd").isEmpty())

        val missing = ObjectId.fromString("a".repeat(40))
        assertFailsWith<NoSuchObjectException> { registry.readRaw(missing) { null } }

        store.mkdirs("objects/pack")
        assertEquals(0, registry.packCount())
        assertTrue(registry.packPaths().isEmpty())
    }

    private fun packWithBlob(payload: ByteArray): PackFixture =
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build()
}
