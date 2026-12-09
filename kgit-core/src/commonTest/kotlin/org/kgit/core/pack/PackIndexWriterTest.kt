package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@MutationTest
class PackIndexWriterTest {
    private fun id(hex: String): ObjectId = ObjectId.fromString(hex.padEnd(40, '0'))

    private fun packChecksum(): ObjectId = ObjectId(ByteArray(20) { (it + 1).toByte() })

    private fun entries() = listOf(
        PackIndexWriteEntry(id("00"), 0x01020304, 12, ObjectType.BLOB, 1),
        PackIndexWriteEntry(id("40"), -1, 5_000, ObjectType.TREE, 2),
        PackIndexWriteEntry(id("ff"), 0x7fffffff, 6_000_000_000L, ObjectType.COMMIT, 3)
    )

    @Test
    fun writesTheExpectedV2BytesAndReaderAcceptsThem() {
        val entries = entries()
        val checksum = packChecksum()
        val bytes = runUnderTest { PackIndexWriter.encode(entries, checksum) }
        assertContentEquals(GOLDEN_INDEX, bytes)

        val index = runUnderTest { PackIndex.parse(bytes) }
        assertEquals(2, runUnderTest { index.version })
        assertEquals(3, runUnderTest { index.objectCount })
        assertEquals(
            listOf(id("00"), id("40"), id("ff")),
            runUnderTest { index.entries.map { it.id } }
        )
        assertEquals(
            listOf(12L, 5_000L, 6_000_000_000L),
            runUnderTest { index.entries.map { it.offset } }
        )
        assertEquals(0x01020304, runUnderTest { index.crcAt(0) })
        assertEquals(-1, runUnderTest { index.crcAt(1) })
        assertEquals(0x7fffffff, runUnderTest { index.crcAt(2) })
        assertEquals(packChecksum(), runUnderTest { index.packChecksum })
        assertEquals(
            ObjectId(Sha1.digest(bytes, 0, bytes.size - 20)),
            runUnderTest { index.indexChecksum }
        )
    }

    @Test
    fun writesAnEmptyIndexThatTheReaderAccepts() {
        val checksum = packChecksum()
        val bytes = runUnderTest { PackIndexWriter.encode(emptyList(), checksum) }
        val index = runUnderTest { PackIndex.parse(bytes) }
        assertEquals(0, runUnderTest { index.objectCount })
        assertEquals(packChecksum(), runUnderTest { index.packChecksum })
        assertTrue(runUnderTest { index.entries.isEmpty() })
    }

    @Test
    fun writePublishesThroughTheFileStore() {
        val store = MemoryFileStore()
        val entries = entries()
        val checksum = packChecksum()
        val index = runUnderTest {
            PackIndexWriter.write(
                store,
                "objects/pack/pack-test.idx",
                entries,
                checksum
            )
        }
        assertContentEquals(GOLDEN_INDEX, store.read("objects/pack/pack-test.idx"))
        assertEquals(3, runUnderTest { index.objectCount })
    }

    @Test
    fun rejectsDuplicateIdsOffsetsAndPreHeaderOffsets() {
        val checksum = packChecksum()
        val duplicateIds = listOf(
            PackIndexWriteEntry(id("00"), 1, 12),
            PackIndexWriteEntry(id("00"), 2, 13)
        )
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackIndexWriter.encode(duplicateIds, checksum) }
        }
        val duplicateOffsets = listOf(
            PackIndexWriteEntry(id("00"), 1, 12),
            PackIndexWriteEntry(id("01"), 2, 12)
        )
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackIndexWriter.encode(duplicateOffsets, checksum) }
        }
        val preHeader = listOf(PackIndexWriteEntry(id("00"), 1, 11))
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackIndexWriter.encode(preHeader, checksum) }
        }
    }

    @Test
    fun validatesCrcCoverageAndOffsetPartitionAgainstPackData() {
        val builder = PackBuilder()
        builder.addBase(ObjectType.BLOB, "one\n".encodeToByteArray())
        builder.addBase(ObjectType.TREE, ByteArray(0))
        val fixture = builder.build()
        val indexEntries = fixture.entries.map {
            PackIndexWriteEntry(it.id, it.crc32, it.offset, it.type, it.payload.size.toLong())
        }
        val checksum = ObjectId(fixture.packChecksum)
        assertContentEquals(
            PackTestData.buildIndexV2(fixture.entries, fixture.packChecksum),
            runUnderTest { PackIndexWriter.encode(indexEntries, checksum, fixture.pack) }
        )

        val wrongCrc = indexEntries.toMutableList()
        wrongCrc[0] = wrongCrc[0].copy(crc32 = wrongCrc[0].crc32 xor 1)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackIndexWriter.encode(wrongCrc, checksum, fixture.pack) }
        }

        val gap = indexEntries.mapIndexed { position, entry ->
            if (position == 1) entry.copy(offset = entry.offset + 1) else entry
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackIndexWriter.encode(gap, checksum, fixture.pack) }
        }

        val missingTail = indexEntries.dropLast(1)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { PackIndexWriter.encode(missingTail, checksum, fixture.pack) }
        }
    }

    @Test
    fun rejectsAChangedIndexChecksumOnRead() {
        val bytes = PackIndexWriter.encode(entries(), packChecksum())
        val corrupt = bytes.copyOf()
        corrupt[corrupt.size - 1] = (corrupt[corrupt.size - 1].toInt() xor 1).toByte()
        assertFailsWith<CorruptPackException> { runUnderTest { PackIndex.parse(corrupt) } }
    }

    private companion object {
        /**
         * Independently produced golden bytes for the three entries in
         * [entries]: a normal offset, a minus-one CRC, and a 6,000,000,000-byte
         * offset that exercises the large-offset table.
         */
        val GOLDEN_INDEX: ByteArray = """
            ff744f6300000002000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000010000000100000001000000010000000100000001
            0000000100000001000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000002000000020000000200000002000000020000000200000002
            0000000200000003000000000000000000000000000000000000000040000000
            00000000000000000000000000000000ff000000000000000000000000000000
            0000000001020304ffffffff7fffffff0000000c000013888000000000000001
            65a0bc000102030405060708090a0b0c0d0e0f10111213143ed92e7a3bf4b772
            73f0e4893ea1abc0fbf3efc1
        """.trimIndent().replace("\n", "").let(::hexToBytes)

        private fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "odd golden hex length" }
            return ByteArray(hex.length / 2) { index ->
                hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
