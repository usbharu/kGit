package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.UnsupportedPackException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.storage.RawObject
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@MutationTest
class PackFileTest {
    private val maxSize = 1024 * 1024

    @Test
    fun readsAPackIndexedByLegacyV1() {
        val payload = "legacy index payload\n".encodeToByteArray()
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, payload)
        }.build()
        val v1Index = PackTestData.buildIndexV1(fixture.entries, fixture.packChecksum)
        val store = MemoryFileStore()
        store.write("objects/pack/pack-v1.pack", fixture.pack)
        store.write("objects/pack/pack-v1.idx", v1Index)

        val pack = runUnderTest { PackFile.open(store, "objects/pack/pack-v1.idx", maxSize) }
        assertEquals(1, runUnderTest { pack.index.version })
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        assertContentEquals(payload, runUnderTest { pack.readRaw(id).data })
    }

    @Test
    fun readsBaseOfsDeltaAndRefDeltaObjects() {
        val builder = PackBuilder()
        val basePayload = "the quick brown fox\n".encodeToByteArray()
        val baseId = PackTestData.objectId(ObjectType.BLOB, basePayload)
        val baseOffset = builder.addBase(ObjectType.BLOB, basePayload)
        val ofsPayload = "the quick brown fox jumps\n".encodeToByteArray()
        val ofsOffset = builder.addOfsDelta(baseOffset, ofsPayload)
        val refPayload = "the lazy brown fox\n".encodeToByteArray()
        val refOffset = builder.addRefDelta(baseId, refPayload)
        val fixture = builder.build()
        val store = MemoryFileStore()
        fixture.writeTo(store)

        val missingId = ObjectId.fromString("f".repeat(40))
        val ofsId = PackTestData.objectId(ObjectType.BLOB, ofsPayload)
        val refId = PackTestData.objectId(ObjectType.BLOB, refPayload)
        val pack = runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        assertEquals(3, runUnderTest { pack.objectCount })
        assertEquals(fixture.pack.size.toLong(), runUnderTest { pack.packSize })
        assertTrue(runUnderTest { pack.has(baseId) })
        assertFalse(runUnderTest { pack.has(missingId) })

        val base = runUnderTest { pack.readRaw(baseId) }
        assertEquals(ObjectType.BLOB, base.type)
        assertEquals(baseOffset, runUnderTest { pack.index.offsetOf(baseId) })
        assertContentEquals(basePayload, base.data)

        val ofs = runUnderTest { pack.readRaw(ofsId) }
        assertEquals(ObjectType.BLOB, ofs.type)
        assertContentEquals(ofsPayload, ofs.data)
        assertEquals(ofsOffset, runUnderTest { pack.index.offsetOf(ofs.id) })

        val ref = runUnderTest { pack.readRaw(refId) }
        assertEquals(ObjectType.BLOB, ref.type)
        assertContentEquals(refPayload, ref.data)
        assertEquals(refOffset, runUnderTest { pack.index.offsetOf(ref.id) })

        assertContentEquals(basePayload, runUnderTest { pack.readRawAtOffset(baseOffset).data })
        assertFailsWith<NoSuchObjectException> {
            runUnderTest { pack.readRaw(missingId) }
        }
    }

    @Test
    fun refDeltaBaseCanComeFromAnExternalResolver() {
        val loosePayload = "loose base contents\n".encodeToByteArray()
        val looseId = PackTestData.objectId(ObjectType.BLOB, loosePayload)
        val resultPayload = "resolved from a loose base\n".encodeToByteArray()
        val builder = PackBuilder()
        val deltaOffset = builder.addRefDeltaById(
            looseId,
            ObjectType.BLOB,
            loosePayload.size,
            resultPayload
        )
        val fixture = builder.build()
        val store = MemoryFileStore()
        fixture.writeTo(store)
        val deltaId = PackTestData.objectId(ObjectType.BLOB, resultPayload)
        val pack = runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        val wrongBaseId = ObjectId.fromString("1".repeat(40))

        assertFailsWith<CorruptPackException> { runUnderTest { pack.readRaw(deltaId) } }

        val resolved = runUnderTest {
            pack.readRaw(deltaId) { id ->
                if (id == looseId) RawObject(looseId, ObjectType.BLOB, loosePayload) else null
            }
        }
        assertContentEquals(resultPayload, resolved.data)
        assertEquals(ObjectType.BLOB, resolved.type)
        assertEquals(deltaOffset, runUnderTest { pack.index.offsetOf(deltaId) })

        val wrong = assertFailsWith<CorruptPackException> {
            runUnderTest {
                pack.readRaw(deltaId) { _ ->
                    RawObject(wrongBaseId, ObjectType.BLOB, loosePayload)
                }
            }
        }
        assertTrue("expected" in (wrong.message ?: ""), wrong.message)
    }

    @Test
    fun verifiesPackTrailerAndIndexAgreement() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "payload\n".encodeToByteArray())
        }.build()
        val store = MemoryFileStore()
        val corruptPack = fixture.pack.copyOf()
        val middle = corruptPack.size / 2
        corruptPack[middle] = (corruptPack[middle].toInt() xor 1).toByte()
        store.write("objects/pack/pack-test.pack", corruptPack)
        store.write("objects/pack/pack-test.idx", fixture.index)

        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        }
        assertTrue("checksum" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsPackHeaderCountAndVersionMismatches() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "payload\n".encodeToByteArray())
        }.build()
        val store = MemoryFileStore()
        store.write("objects/pack/pack-test.idx", fixture.index)

        val wrongCount = fixture.pack.copyOf()
        setU32(wrongCount, 8, 2)
        val body = wrongCount.copyOfRange(0, wrongCount.size - 20)
        store.write("objects/pack/pack-test.pack", body + Sha1.digest(body))
        val countFailure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        }
        assertTrue("contains 2 objects" in (countFailure.message ?: ""), countFailure.message)

        val versionFour = PackBuilder(packVersion = 4).apply {
            addBase(ObjectType.BLOB, "payload\n".encodeToByteArray())
        }.build()
        versionFour.writeTo(store, "pack-v4")
        assertFailsWith<UnsupportedPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-v4.idx", maxSize) }
        }
    }

    @Test
    fun ordinaryReadsIgnoreACrcMismatchButVerificationReportsIt() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "first\n".encodeToByteArray())
            addBase(ObjectType.BLOB, "second\n".encodeToByteArray())
        }.build()
        val target = fixture.entries.sortedBy { it.id.name() }.first()
        val count = fixture.entries.size
        val crcStart = 8 + 256 * 4 + count * 20
        val crcIndex = fixture.entries.sortedBy { it.id.name() }.indexOf(target)
        val corruptedIndex = fixture.index.copyOf()
        val position = crcStart + crcIndex * 4
        corruptedIndex[position] = (corruptedIndex[position].toInt() xor 0x40).toByte()
        val resealed = PackTestData.resealIndex(corruptedIndex)

        val store = MemoryFileStore()
        store.write("objects/pack/pack-test.pack", fixture.pack)
        store.write("objects/pack/pack-test.idx", resealed)
        val pack = runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }

        // The pack trailer and object hash still agree, so Git's ordinary reader
        // returns the object even though the index CRC field is wrong.
        assertContentEquals(target.payload, runUnderTest { pack.readRaw(target.id).data })

        val strictRead = assertFailsWith<CorruptPackException> {
            runUnderTest { pack.readRawStrict(target.id) }
        }
        assertTrue("CRC-32" in (strictRead.message ?: ""), strictRead.message)
        val verification = assertFailsWith<CorruptPackException> {
            runUnderTest { pack.entryInfos() }
        }
        assertTrue("CRC-32" in (verification.message ?: ""), verification.message)
    }

    @Test
    fun rejectsOffsetsOutsideThePackData() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "payload\n".encodeToByteArray())
        }.build()
        val count = fixture.entries.size
        val offsetStart = 8 + 256 * 4 + count * 20 + count * 4
        val corrupted = fixture.index.copyOf()
        val bogus = (fixture.pack.size + 10).toLong()
        corrupted[offsetStart] = (bogus ushr 24).toByte()
        corrupted[offsetStart + 1] = (bogus ushr 16).toByte()
        corrupted[offsetStart + 2] = (bogus ushr 8).toByte()
        corrupted[offsetStart + 3] = bogus.toByte()
        val resealed = PackTestData.resealIndex(corrupted)

        val store = MemoryFileStore()
        store.write("objects/pack/pack-test.pack", fixture.pack)
        store.write("objects/pack/pack-test.idx", resealed)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        }
        assertTrue("outside the pack" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsIndexedDataBeforeTheFirstObjectAndEmptyPacksWithExtraData() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "payload\n".encodeToByteArray())
        }.build()
        val junk = ByteArray(7) { 0x5A }
        val header = fixture.pack.copyOfRange(0, 12)
        val entries = fixture.pack.copyOfRange(12, fixture.pack.size - 20)
        val body = header + junk + entries
        val checksum = Sha1.digest(body)
        val adjustedEntries = fixture.entries.map { it.copy(offset = it.offset + junk.size) }
        val pack = body + checksum
        val index = PackTestData.buildIndexV2(adjustedEntries, checksum)

        val store = MemoryFileStore()
        store.write("objects/pack/pack-junk.pack", pack)
        store.write("objects/pack/pack-junk.idx", index)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-junk.idx", maxSize) }
        }
        assertTrue("first object offset" in (failure.message ?: ""), failure.message)

        // An empty pack must be exactly header plus trailer; checksum-valid
        // padding between them is still rejected.
        val emptyBody = "PACK".encodeToByteArray() +
            byteArrayOf(0, 0, 0, 2) +
            byteArrayOf(0, 0, 0, 0) +
            junk
        val emptyChecksum = Sha1.digest(emptyBody)
        val emptyStore = MemoryFileStore()
        emptyStore.write("objects/pack/pack-empty.pack", emptyBody + emptyChecksum)
        emptyStore.write(
            "objects/pack/pack-empty.idx",
            PackTestData.buildIndexV2(emptyList(), emptyChecksum)
        )
        val emptyFailure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(emptyStore, "objects/pack/pack-empty.idx", maxSize) }
        }
        assertTrue("empty pack" in (emptyFailure.message ?: ""), emptyFailure.message)
    }

    @Test
    fun enforcesTheObjectSizeLimitForPackedObjects() {
        val payload = ByteArray(100) { it.toByte() }
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, payload)
        }.build()
        val store = MemoryFileStore()
        fixture.writeTo(store)
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        val pack = runUnderTest {
            PackFile.open(store, "objects/pack/pack-test.idx", maxObjectSizeBytes = 32)
        }
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { pack.readRaw(id) }
        }
        assertTrue("exceeding the limit" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun readsAnIncompressibleObjectWhosePackedEntryIsLargerThanTheObject() {
        var state = 1
        val payload = ByteArray(100_000) {
            state = state * 1_103_515_245 + 12_345
            (state ushr 16).toByte()
        }
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, payload)
        }.build()
        val entryBytes = fixture.pack.size - 12 - 20
        assertTrue(
            entryBytes > payload.size,
            "fixture's compressed entry ($entryBytes) should exceed the payload size"
        )
        val store = MemoryFileStore()
        fixture.writeTo(store)
        val pack = runUnderTest {
            PackFile.open(
                store,
                "objects/pack/pack-test.idx",
                maxObjectSizeBytes = payload.size
            )
        }
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        assertContentEquals(payload, runUnderTest { pack.readRaw(id).data })
    }

    @Test
    fun enforcesTheDeltaDepthLimit() {
        val builder = PackBuilder()
        val base = "base\n".encodeToByteArray()
        var offset = builder.addBase(ObjectType.BLOB, base)
        var payload = base
        repeat(4) {
            payload = (payload.decodeToString() + "more\n").encodeToByteArray()
            offset = builder.addOfsDelta(offset, payload)
        }
        val fixture = builder.build()
        val store = MemoryFileStore()
        fixture.writeTo(store)
        val deepest = PackTestData.objectId(ObjectType.BLOB, payload)
        val pack = runUnderTest {
            PackFile.open(
                store,
                "objects/pack/pack-test.idx",
                maxSize,
                maxDeltaDepth = 2
            )
        }
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { pack.readRaw(deepest) }
        }
        assertTrue("depth limit" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun appliesObjectSizeLimitToResolvedDeltaRatherThanTheDeltaStream() {
        val base = ByteArray(8) { 'a'.code.toByte() }
        val result = ByteArray(16) { 'b'.code.toByte() }
        val builder = PackBuilder()
        val baseOffset = builder.addBase(ObjectType.BLOB, base)
        builder.addOfsDelta(baseOffset, result)
        val fixture = builder.build()
        val store = MemoryFileStore()
        fixture.writeTo(store)
        val id = PackTestData.objectId(ObjectType.BLOB, result)
        assertTrue(
            PackTestData.literalDelta(base.size, result).size > result.size,
            "the fixture must have a delta stream longer than the result"
        )

        // The declared size of a delta entry is the stream length; the 16-byte
        // result is exactly at the object-size limit and must be accepted.
        val pack = runUnderTest {
            PackFile.open(
                store,
                "objects/pack/pack-test.idx",
                maxObjectSizeBytes = result.size
            )
        }
        assertContentEquals(result, runUnderTest { pack.readRaw(id).data })

        val tooSmall = runUnderTest {
            PackFile.open(
                store,
                "objects/pack/pack-test.idx",
                maxObjectSizeBytes = result.size - 1
            )
        }
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { tooSmall.readRaw(id) }
        }
        assertTrue("result size" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun appliesObjectSizeLimitToNonDeltaDeclaredSize() {
        val payload = ByteArray(17) { 'a'.code.toByte() }
        val store = MemoryFileStore()
        PackBuilder().apply { addBase(ObjectType.BLOB, payload) }.build().writeTo(store)
        val pack = runUnderTest {
            PackFile.open(
                store,
                "objects/pack/pack-test.idx",
                maxObjectSizeBytes = 16
            )
        }
        val id = PackTestData.objectId(ObjectType.BLOB, payload)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { pack.readRaw(id) }
        }
        assertTrue("declares 17 bytes" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsTruncatedIndexesAndMismatchedIndexChecksums() {
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "payload\n".encodeToByteArray())
        }.build()
        val store = MemoryFileStore()
        store.write("objects/pack/pack-test.pack", fixture.pack)
        store.write("objects/pack/pack-test.idx", fixture.index.copyOfRange(0, fixture.index.size - 8))
        assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        }

        val changed = fixture.index.copyOf()
        changed[10] = (changed[10].toInt() xor 1).toByte()
        store.write("objects/pack/pack-test.idx", changed)
        assertFailsWith<CorruptPackException> {
            runUnderTest { PackFile.open(store, "objects/pack/pack-test.idx", maxSize) }
        }
    }

    private fun setU32(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }
}
