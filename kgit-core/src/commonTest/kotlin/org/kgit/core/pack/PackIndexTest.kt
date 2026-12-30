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
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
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
        val absentId = id("80")
        val index = runUnderTest { PackIndex.parse(data) }

        assertEquals(2, runUnderTest { index.version })
        assertEquals(3, runUnderTest { index.objectCount })
        assertEquals(entries.map { it.id }, runUnderTest { index.entries.map { it.id } })
        assertEquals(entries.map { it.offset }, runUnderTest { index.entries.map { it.offset } })
        assertEquals(entries.map { it.crc32 }, runUnderTest { index.entries.map { it.crc32 } })
        assertEquals(entries[0].id, runUnderTest { index.objectIdAt(0) })
        assertEquals(entries[1].offset, runUnderTest { index.offsetAt(1) })
        assertEquals(entries[2].crc32, runUnderTest { index.crcAt(2) })
        assertContentEquals(packChecksum(), runUnderTest { index.packChecksum.toByteArray() })
        assertEquals(
            ObjectId(data.copyOfRange(data.size - 20, data.size)),
            runUnderTest { index.indexChecksum }
        )

        assertEquals(1, runUnderTest { index.find(entries[1].id) })
        assertEquals(entries[1].offset, runUnderTest { index.offsetOf(entries[1].id) })
        assertEquals(-1, runUnderTest { index.find(absentId) })
        assertTrue(runUnderTest { index.contains(entries[2].id) })
        assertFalse(runUnderTest { index.contains(absentId) })

        assertEquals(listOf(entries[0].id), runUnderTest { index.findPrefix(byteArrayOf(0x00)) })
        assertEquals(listOf(entries[1].id), runUnderTest { index.findPrefix("4") })
        assertEquals(listOf(entries[2].id), runUnderTest { index.findPrefix("FF") })
        assertEquals(
            listOf(entries[0].id),
            runUnderTest { index.findPrefix(entries[0].id.name()) }
        )
        assertTrue(runUnderTest { index.findPrefix("8").isEmpty() })
    }

    @Test
    fun parsesLegacyV1Indexes() {
        val entries = listOf(
            entry("00", 12, 0x01020304),
            entry("40", 5_000, -1),
            entry("ff", 9_000, 0x7fffffff)
        )
        val checksum = packChecksum()
        val data = PackTestData.buildIndexV1(entries, checksum)
        val index = runUnderTest { PackIndex.parse(data) }

        assertEquals(1, runUnderTest { index.version })
        assertEquals(entries.map { it.id }, runUnderTest { index.entries.map { it.id } })
        assertEquals(entries.map { it.offset }, runUnderTest { index.entries.map { it.offset } })
        assertContentEquals(checksum, runUnderTest { index.packChecksum.toByteArray() })
        assertEquals(listOf(entries[1].id), runUnderTest { index.findPrefix("4") })
    }

    @Test
    fun rejectsAChangedIndexChecksum() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val corrupt = data.copyOf()
        corrupt[corrupt.size - 1] = (corrupt[corrupt.size - 1].toInt() xor 1).toByte()

        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(corrupt) }
        }
        assertTrue("checksum" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsUnsupportedVersions() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val versionThree = setU32(data, 4, 3L)
        val resealed = PackTestData.resealIndex(versionThree)
        val failure = assertFailsWith<UnsupportedPackException> {
            runUnderTest { PackIndex.parse(resealed) }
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
        val resealedUnsorted = PackTestData.resealIndex(unsorted)
        assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(resealedUnsorted) }
        }

        val duplicate = data.copyOf()
        duplicate.copyInto(duplicate, idsStart + 20, idsStart, idsStart + 20)
        val resealedDuplicate = PackTestData.resealIndex(duplicate)
        assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(resealedDuplicate) }
        }
    }

    @Test
    fun rejectsInconsistentFanout() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val bad = setU32(data, 8, 0L)
        val resealed = PackTestData.resealIndex(bad)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(resealed) }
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
        val resealed = PackTestData.resealIndex(bad)
        val failure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(resealed) }
        }
        assertTrue("large offset" in (failure.message ?: ""), failure.message)
    }

    @Test
    fun rejectsDuplicateAndUnreferencedLargeOffsetEntries() {
        // Three large offsets give a three-entry large-offset table.
        val entries = listOf(
            entry("00", 5_000_000_000L),
            entry("40", 6_000_000_000L),
            entry("ff", 7_000_000_000L)
        )
        val data = PackTestData.buildIndexV2(entries, packChecksum())
        val offsetStart = 8 + 256 * 4 + 3 * 20 + 3 * 4

        // Reference table entry 2 twice and leave entry 1 unreferenced. The old
        // highest-index check accepted this because index 2 was still reached.
        val duplicate = setU32(data, offsetStart + 4, 0x80000002L)
        val resealedDuplicate = PackTestData.resealIndex(duplicate)
        val duplicateFailure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(resealedDuplicate) }
        }
        assertTrue(
            "large offset" in (duplicateFailure.message ?: ""),
            duplicateFailure.message
        )

        // Leave the last table entry unreferenced by turning its offset into a
        // normal 32-bit offset.
        val unreferenced = setU32(data, offsetStart + 8, 9_000L)
        val resealedUnreferenced = PackTestData.resealIndex(unreferenced)
        val unreferencedFailure = assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(resealedUnreferenced) }
        }
        assertTrue(
            "large offset" in (unreferencedFailure.message ?: ""),
            unreferencedFailure.message
        )
    }

    @Test
    fun rejectsTruncatedDataAndTrailingGarbage() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val truncated = data.copyOfRange(0, data.size - 10)
        assertFailsWith<CorruptPackException> {
            runUnderTest { PackIndex.parse(truncated) }
        }
        val trailing = PackTestData.resealIndex(data + byteArrayOf(0))
        assertFailsWith<CorruptPackException> { runUnderTest { PackIndex.parse(trailing) } }
        assertFailsWith<CorruptPackException> { runUnderTest { PackIndex.parse(ByteArray(10)) } }
    }

    @Test
    fun rejectsPrefixesOutsideTheAllowedRange() {
        val data = PackTestData.buildIndexV2(basicEntries(), packChecksum())
        val index = runUnderTest { PackIndex.parse(data) }
        assertFailsWith<IllegalArgumentException> { runUnderTest { index.findPrefix("") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { index.findPrefix("gg") } }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { index.findPrefix("0".repeat(41)) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { index.findPrefix(ByteArray(0)) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { index.findPrefix(ByteArray(21)) }
        }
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
