package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Crc32
import org.kgit.core.util.Sha1

/**
 * One entry supplied to [PackIndexWriter].
 *
 * @property id the object id.
 * @property crc32 CRC-32 of the complete packed representation of the object
 * (entry header, optional base reference, and compressed payload).
 * @property offset byte offset of the object inside the matching `.pack` file.
 * @property type optional object type metadata. It is not stored in the index;
 * it lets callers that already know the type describe the entry without reading
 * the pack again.
 * @property size optional uncompressed object size metadata, with the same
 * caveat as [type].
 */
data class PackIndexWriteEntry(
    override val id: ObjectId,
    override val crc32: Int,
    override val offset: Long,
    override val type: ObjectType? = null,
    override val size: Long? = null
) : PackIndexEntryLike

/**
 * Writes Git pack index version 2 files.
 *
 * The on-disk layout is:
 *
 * 1. `\xfftOc` magic and 32-bit version 2;
 * 2. a 256-entry fanout table of cumulative first-byte counts;
 * 3. the sorted object ids;
 * 4. one CRC-32 per object in the same order;
 * 5. one 32-bit offset per object, where values with the high bit set index
 *    into a trailing 64-bit large-offset table;
 * 6. the SHA-1 checksum of the matching pack file;
 * 7. the SHA-1 checksum of every preceding byte of the index.
 *
 * [encode] and [write] validate that object ids and offsets are unique, that
 * offsets are representable and do not point before the pack header, and that
 * the encoded file fits in a Kotlin byte array. When the complete pack bytes are
 * supplied, the writer additionally verifies that the entries exactly partition
 * the pack's object region and that every supplied CRC-32 covers its entry. This
 * makes a mismatched CRC or a gap between entries fail before a corrupt index is
 * published.
 *
 * Writes go through [FileStore.write], which is atomic on platforms that provide
 * atomic replacement anywhere in the store.
 */
object PackIndexWriter {
    private const val MAGIC: Int = 0xFF744F63.toInt()
    private const val VERSION: Int = 2
    private const val FANOUT_ENTRIES: Int = 256
    private const val FANOUT_BYTES: Int = FANOUT_ENTRIES * 4
    private const val CHECKSUM_BYTES: Int = 20
    private const val PACK_HEADER_BYTES: Long = 12
    private const val PACK_TRAILER_BYTES: Long = 20
    private const val LARGE_OFFSET_FLAG: Long = 0x80000000L
    private const val MAX_OBJECT_COUNT: Int = 0x7FFFFFFF

    /**
     * Encodes a complete v2 index.
     *
     * @param entries entries in any order; the output is sorted by object id.
     * @param packChecksum SHA-1 of the matching pack file's contents preceding
     * its trailer (the trailer itself repeats this checksum).
     * @param packData when non-null, the complete `.pack` bytes. The writer
     * verifies the pack trailer, the object count, the offset partition and each
     * entry's CRC-32 against this data.
     * @throws IllegalArgumentException when the entries or pack data are
     * inconsistent or the encoded index cannot fit in memory.
     */
    fun encode(
        entries: Collection<PackIndexEntryLike>,
        packChecksum: ObjectId,
        packData: ByteArray? = null
    ): ByteArray {
        val sorted = entries.sortedWith(ID_ORDER)
        validateEntries(sorted)
        if (packData != null) validatePackData(sorted, packChecksum, packData)

        val count = sorted.size
        val largeOffsets = ArrayList<Long>()
        val offsetWords = IntArray(count)
        for (index in sorted.indices) {
            val offset = sorted[index].offset
            if (offset >= LARGE_OFFSET_FLAG) {
                require(largeOffsets.size < MAX_LARGE_OFFSETS) {
                    "pack index has more than $MAX_LARGE_OFFSETS large offsets"
                }
                offsetWords[index] = (LARGE_OFFSET_FLAG or largeOffsets.size.toLong()).toInt()
                largeOffsets.add(offset)
            } else {
                offsetWords[index] = offset.toInt()
            }
        }

        val byteCount = 8L + FANOUT_BYTES.toLong() +
            count.toLong() * (ObjectId.RAW_BYTES + 4L + 4L) +
            largeOffsets.size.toLong() * 8L +
            2L * CHECKSUM_BYTES
        require(byteCount <= Int.MAX_VALUE.toLong()) {
            "pack index would contain $byteCount bytes, exceeding the supported maximum"
        }

        val output = ByteArrayBuilder(byteCount.toInt())
        output.writeInt32Be(MAGIC)
        output.writeInt32Be(VERSION)
        writeFanout(output, sorted)
        for (entry in sorted) output.write(entry.id.toByteArray())
        for (entry in sorted) output.writeInt32Be(entry.crc32)
        for (word in offsetWords) output.writeInt32Be(word)
        for (offset in largeOffsets) {
            output.writeInt32Be((offset ushr 32).toInt())
            output.writeInt32Be(offset.toInt())
        }
        output.write(packChecksum.toByteArray())

        val body = output.toByteArray()
        return body + Sha1.digest(body)
    }

    /**
     * Encodes and atomically writes a v2 index to [path] inside [store].
     *
     * @return the parsed index, so callers can verify the published bytes with
     * the same strict reader used by normal pack discovery.
     */
    fun write(
        store: FileStore,
        path: String,
        entries: Collection<PackIndexEntryLike>,
        packChecksum: ObjectId,
        packData: ByteArray? = null
    ): PackIndex {
        require(path.isNotEmpty()) { "pack index path must not be empty" }
        val bytes = encode(entries, packChecksum, packData)
        store.write(path, bytes)
        if (store.size(path) != bytes.size.toLong()) {
            throw IllegalStateException(
                "pack index $path was written with ${store.size(path)} bytes, expected ${bytes.size}"
            )
        }
        return PackIndex.parse(bytes)
    }

    private fun validateEntries(sorted: List<PackIndexEntryLike>) {
        require(sorted.size <= MAX_OBJECT_COUNT) {
            "pack index object count ${sorted.size} exceeds $MAX_OBJECT_COUNT"
        }
        val ids = HashSet<ObjectId>(sorted.size * 2)
        val offsets = HashSet<Long>(sorted.size * 2)
        for (entry in sorted) {
            require(ids.add(entry.id)) {
                "duplicate object id in pack index: ${entry.id.name()}"
            }
            require(entry.offset >= PACK_HEADER_BYTES) {
                "pack index offset ${entry.offset} for ${entry.id.name()} points " +
                    "before the pack data at byte $PACK_HEADER_BYTES"
            }
            require(entry.offset >= 0) {
                "pack index offset for ${entry.id.name()} must not be negative"
            }
            require(offsets.add(entry.offset)) {
                "two pack index entries share offset ${entry.offset}"
            }
            entry.size?.let { size ->
                require(size >= 0L) {
                    "pack index metadata size for ${entry.id.name()} must not be negative"
                }
            }
        }
    }

    private fun validatePackData(
        sorted: List<PackIndexEntryLike>,
        packChecksum: ObjectId,
        packData: ByteArray
    ) {
        require(packData.size >= PACK_HEADER_BYTES + PACK_TRAILER_BYTES) {
            "pack data is truncated: ${packData.size} bytes"
        }
        require(
            packData[0] == 'P'.code.toByte() &&
                packData[1] == 'A'.code.toByte() &&
                packData[2] == 'C'.code.toByte() &&
                packData[3] == 'K'.code.toByte()
        ) { "pack data does not start with PACK" }
        val version = readU32(packData, 4)
        require(version == 2L || version == 3L) {
            "unsupported pack version $version for index writing"
        }
        val declaredCount = readU32(packData, 8)
        require(declaredCount == sorted.size.toLong()) {
            "pack contains $declaredCount objects, but the index has ${sorted.size} entries"
        }

        val dataEnd = packData.size.toLong() - PACK_TRAILER_BYTES
        val trailer = ObjectId(packData.copyOfRange(dataEnd.toInt(), packData.size))
        require(trailer == packChecksum) {
            "pack trailer ${trailer.name()} does not match the supplied checksum " +
                packChecksum.name()
        }
        val computed = ObjectId(Sha1.digest(packData, 0, dataEnd.toInt()))
        require(computed == packChecksum) {
            "pack checksum ${computed.name()} does not match the supplied checksum " +
                packChecksum.name()
        }

        val byOffset = sorted.sortedBy { it.offset }
        var expectedOffset = PACK_HEADER_BYTES
        for ((index, entry) in byOffset.withIndex()) {
            require(entry.offset == expectedOffset) {
                "pack index entries do not cover the pack object region: " +
                    "expected offset $expectedOffset, found ${entry.offset}"
            }
            val end = if (index + 1 < byOffset.size) {
                byOffset[index + 1].offset
            } else {
                dataEnd
            }
            require(end > entry.offset && end <= dataEnd) {
                "pack index offset ${entry.offset} for ${entry.id.name()} has an " +
                    "invalid entry end $end"
            }
            val length = (end - entry.offset).toInt()
            val crc = Crc32.crc32(packData, entry.offset.toInt(), length)
            require(crc == entry.crc32) {
                "pack index CRC-32 for ${entry.id.name()} at offset ${entry.offset} is " +
                    "0x${entry.crc32.toUInt().toString(16)}, but the pack entry hashes to " +
                    "0x${crc.toUInt().toString(16)}"
            }
            expectedOffset = end
        }
        require(expectedOffset == dataEnd) {
            "pack index entries leave $dataEnd-$expectedOffset bytes of the pack " +
                "object region uncovered"
        }
    }

    private fun writeFanout(output: ByteArrayBuilder, sorted: List<PackIndexEntryLike>) {
        val counts = IntArray(FANOUT_ENTRIES)
        for (entry in sorted) counts[entry.id.byteAt(0)]++
        var cumulative = 0
        for (count in counts) {
            cumulative += count
            output.writeInt32Be(cumulative)
        }
    }

    private fun readU32(data: ByteArray, offset: Int): Long {
        require(offset >= 0 && offset + 4 <= data.size) {
            "pack data is truncated at byte $offset"
        }
        return ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)
    }

    private const val MAX_LARGE_OFFSETS: Int = 0x7FFFFFFF

    /** Git's object-id order: unsigned byte-wise comparison. */
    private val ID_ORDER = Comparator<PackIndexEntryLike> { left, right ->
        var index = 0
        while (index < ObjectId.RAW_BYTES) {
            val difference = left.id.byteAt(index) - right.id.byteAt(index)
            if (difference != 0) return@Comparator difference
            index++
        }
        0
    }
}
