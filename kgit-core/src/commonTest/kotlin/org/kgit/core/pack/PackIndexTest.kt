package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.UnsupportedPackException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PackIndexTest {
    private fun id(hex: String): ObjectId = ObjectId.fromString(hex.padEnd(40, '0'))

    private fun entry(hex: String, offset: Long, crc: Int = 0x12345678) =
        BuiltEntry(id(hex), ObjectType.BLOB, ByteArray(0), offset, crc)

    private fun packChecksum(): ByteArray = ByteArray(20) { (it + 1).toByte() }

    private fun basicEntries() = listOf(
        entry("00", 12, 0x01020304),
        entry("40", 5_000, -1),
        entry("ff", 6_000_000_000L, 0x7fffffff)
    )

    @Test
    fun parsesV2AndExposesIdsOffsetsCrcsAndChecksums() {
        val entries = basicEntries()
        val data = PackTestData.buildIndexV2(entries, packChecksum())
        val index = PackIndex.parse(data)

        assertEquals(2, index.version)
        assertEquals(3, index.objectCount)
        assertEquals(entries.map { it.id }, index.entries.map { it.id })
        assertEquals(entries.map { it.offset }, index.entries.map { it.offset })
        assertEquals(entries.map { it.crc32 }, index.entries.map { it.crc32 })
        assertEquals(entries[0].id, index.objectIdAt(0))
        assertEquals(entries[1].offset, index.offsetAt(1))
        assertEquals(entries[2].crc32, index.crcAt(2))
        assertContentEquals(packChecksum(), index.packChecksum.toByteArray())
        assertEquals(ObjectId(data.copyOfRange(data.size - 20, data.size)), index.indexChecksum)

        assertEquals(1, index.find(entries[1].id))
        assertEquals(entries[1].offset, index.offsetOf(entries[1].id))
        assertEquals(-1, index.find(id("80")))
        assertTrue(index.contains(entries[2].id))
        assertFalse(index.contains(id("80")))

        assertEquals(listOf(entries[0].id), index.findPrefix(byteArrayOf(0x00)))
        assertEquals(listOf(entries[1].id), index.findPrefix("4"))
        assertEquals(listOf(entries[2].id), index.findPrefix("FF"))
        assertEquals(listOf(entries[0].id), index.findPrefix(entries[0].id.name()))
        assertTrue(index.findPrefix("8").isEmpty())
    }

    @Test
    fun parsesLegacyV1Indexes() {
        val entries = listOf(
            entry("00", 12, 0x01020304),
            entry("40", 5_000, -1),
            entry("ff", 9_000, 0x7fffffff)
        )
        val checksum = packChecksum()
        val index = PackIndex.parse(PackTestData.buildIndexV1(entries, checksum))

        assertEquals(1, index.version)
        assertEquals(entries.map { it.id }, index.entries.map { it.id })
        assertEquals(entries.map { it.offset }, index.entries.map { it.offset })
        assertContentEquals(checksum, index.packChecksum.toByteArray())
        assertEquals(listOf(entries[1].id), index.findPrefix("4"))
    }

    @Test
    fun rejectsAChangedIndexChecksum() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val corrupt = data.copyOf()
        corrupt[corrupt.size - 1] = (corrupt[corrupt.size - 1].toInt() xor 1).toByte()

        val failure = assertFailsWith<CorruptPackException> { PackIndex.parse(corrupt) }
        assertTrue("checksum" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsUnsupportedVersions() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val versionThree = setU32(data, 4, 3L)
        val failure = assertFailsWith<UnsupportedPackException> {
            PackIndex.parse(PackTestData.resealIndex(versionThree))
        }
        assertTrue("version: 3" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsUnsortedAndDuplicateIds() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val idsStart = 8 + 256 * 4
        val unsorted = data.copyOf()
        val first = unsorted.copyOfRange(idsStart, idsStart + 20)
        val second = unsorted.copyOfRange(idsStart + 20, idsStart + 40)
        first.copyInto(unsorted, idsStart + 20)
        second.copyInto(unsorted, idsStart)
        assertFailsWith<CorruptPackException> {
            PackIndex.parse(PackTestData.resealIndex(unsorted))
        }

        val duplicate = data.copyOf()
        duplicate.copyInto(duplicate, idsStart + 20, idsStart, idsStart + 20)
        assertFailsWith<CorruptPackException> {
            PackIndex.parse(PackTestData.resealIndex(duplicate))
        }
    }

    @Test
    fun rejectsInconsistentFanout() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val bad = setU32(data, 8, 0L)
        val failure = assertFailsWith<CorruptPackException> {
            PackIndex.parse(PackTestData.resealIndex(bad))
        }
        assertTrue("fanout" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsLargeOffsetReferencesOutsideTheTable() {
        val entries = listOf(
            entry("00", 12),
            entry("40", 5_000),
            entry("ff", 9_000)
        )
        val data = PackTestData.buildIndexV2(entries, packChecksum())
        val offsetStart = 8 + 256 * 4 + 3 * 20 + 3 * 4
        val bad = setU32(data, offsetStart, 0x80000000L)
        val failure = assertFailsWith<CorruptPackException> {
            PackIndex.parse(PackTestData.resealIndex(bad))
        }
        assertTrue("large offset" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsTruncatedDataAndTrailingGarbage() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        assertFailsWith<CorruptPackException> {
            PackIndex.parse(data.copyOfRange(0, data.size - 10))
        }
        val trailing = PackTestData.resealIndex(data + byteArrayOf(0))
        assertFailsWith<CorruptPackException> { PackIndex.parse(trailing) }
        assertFailsWith<CorruptPackException> { PackIndex.parse(ByteArray(10)) }
    }

    @Test
    fun rejectsPrefixesOutsideTheAllowedRange() {
        val index = PackIndex.parse(
            PackTestData.buildIndexV2(basicEntries(), packChecksum())
        )
        assertFailsWith<IllegalArgumentException> { index.findPrefix("") }
        assertFailsWith<IllegalArgumentException> { index.findPrefix("gg") }
        assertFailsWith<IllegalArgumentException> { index.findPrefix("0".repeat(41)) }
        assertFailsWith<IllegalArgumentException> { index.findPrefix(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { index.findPrefix(ByteArray(21)) }
    }

    private fun setU32(data: ByteArray, offset: Int, value: Long): ByteArray {
        val result = data.copyOf()
        result[offset] = (value ushr 24).toByte()
        result[offset + 1] = (value ushr 16).toByte()
        result[offset + 2] = (value ushr 8).toByte()
        result[offset + 3] = value.toByte()
        return result
    }
}
