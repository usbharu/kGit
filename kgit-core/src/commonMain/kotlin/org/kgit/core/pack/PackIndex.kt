package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.UnsupportedPackException
import org.kgit.core.util.Hex
import org.kgit.core.util.Sha1

/**
 * Common view of an object entry supplied to [PackIndexWriter].
 *
 * [PackIndexEntry] (produced by the reader) and [PackIndexWriteEntry] both
 * implement this, so callers can feed parsed entries back into the writer
 * without a separate conversion step.
 */
interface PackIndexEntryLike {
    val id: ObjectId
    val offset: Long
    val crc32: Int
    /** Optional object type metadata; not stored in the index. */
    val type: ObjectType? get() = null
    /** Optional uncompressed size metadata; not stored in the index. */
    val size: Long? get() = null
}

/**
 * One entry of a pack index, keyed by object id.
 *
 * @property id the object id.
 * @property offset byte offset of the object inside the matching `.pack` file.
 * @property crc32 CRC-32 of the complete packed representation of the object
 * (header, base reference and compressed payload).
 * @property type optional object type metadata when this object was produced by
 * a writer or caller; reading an index leaves it `null`.
 * @property size optional uncompressed size metadata; reading an index leaves it
 * `null`.
 */
data class PackIndexEntry(
    override val id: ObjectId,
    override val offset: Long,
    override val crc32: Int,
    override val type: ObjectType? = null,
    override val size: Long? = null
) : PackIndexEntryLike

/**
 * An immutable, validated Git pack index (`.idx`).
 *
 * Both version 2 (the modern format with CRC-32 and 64-bit offsets) and the
 * legacy version 1 format are read. kGit writes v2 in Stage 4B; the parsed
 * representation keeps the CRC and offset arrays in the order of [entries] so a
 * writer can reuse them directly.
 *
 * Parsing is strict: the index checksum, fanout table, sorted unique object ids,
 * 32-bit offset bounds, 64-bit large-offset references and the absence of
 * trailing bytes are all verified before an instance is returned. A malformed
 * index raises [CorruptPackException]; an unsupported version raises
 * [UnsupportedPackException].
 */
class PackIndex private constructor(
    /** Version number read from the index (1 or 2). */
    val version: Int,
    private val ids: List<ObjectId>,
    private val offsets: LongArray,
    private val crcs: IntArray,
    /** SHA-1 of the pack file contents preceding the pack trailer. */
    val packChecksum: ObjectId,
    /** SHA-1 of every byte of the `.idx` file preceding this checksum. */
    val indexChecksum: ObjectId
) {
    /** Number of objects in the index. */
    val objectCount: Int get() = ids.size

    /** All entries in ascending object-id order. */
    val entries: List<PackIndexEntry>
        get() = ids.mapIndexed { index, id ->
            PackIndexEntry(id, offsets[index], crcs[index])
        }

    /** Returns the object id at index [index]. */
    fun objectIdAt(index: Int): ObjectId {
        checkIndex(index)
        return ids[index]
    }

    /** Returns the pack offset at index [index]. */
    fun offsetAt(index: Int): Long {
        checkIndex(index)
        return offsets[index]
    }

    /** Returns the CRC-32 at index [index]. */
    fun crcAt(index: Int): Int {
        checkIndex(index)
        return crcs[index]
    }

    /**
     * Returns the position of [id] in this index, or `-1` when it is absent.
     * Uses a binary search over the sorted id table.
     */
    fun find(id: ObjectId): Int {
        var low = 0
        var high = ids.size
        while (low < high) {
            val middle = (low + high) ushr 1
            val comparison = compareIds(ids[middle], id)
            when {
                comparison < 0 -> low = middle + 1
                comparison > 0 -> high = middle
                else -> return middle
            }
        }
        return -1
    }

    /** Returns the pack offset of [id], or `null` when the index does not contain it. */
    fun offsetOf(id: ObjectId): Long? {
        val index = find(id)
        return if (index < 0) null else offsets[index]
    }

    /**
     * Returns every object id whose raw bytes start with [prefixBytes], sorted.
     *
     * @throws IllegalArgumentException if the prefix is empty or longer than 20 bytes.
     */
    fun findPrefix(prefixBytes: ByteArray): List<ObjectId> {
        require(prefixBytes.size in 1..ObjectId.RAW_BYTES) {
            "prefix must be 1..${ObjectId.RAW_BYTES} bytes, was ${prefixBytes.size}"
        }
        val start = lowerBoundPrefix(prefixBytes)
        if (start >= ids.size) return emptyList()
        val result = ArrayList<ObjectId>()
        var index = start
        while (index < ids.size && startsWith(ids[index], prefixBytes)) {
            result.add(ids[index])
            index++
        }
        return result
    }

    /**
     * Returns every object id whose hexadecimal name starts with [prefixHex],
     * sorted. Odd-length prefixes are supported.
     *
     * @throws IllegalArgumentException if the prefix is empty, longer than 40
     * characters, or contains a non-hexadecimal character.
     */
    fun findPrefix(prefixHex: String): List<ObjectId> {
        require(prefixHex.length in 1..ObjectId.HEX_CHARS) {
            "prefix must be 1..${ObjectId.HEX_CHARS} characters, was ${prefixHex.length}"
        }
        val digits = IntArray(prefixHex.length)
        for (index in prefixHex.indices) {
            digits[index] = hexDigit(prefixHex[index])
            require(digits[index] >= 0) { "invalid object id prefix: $prefixHex" }
        }
        val start = lowerBoundHexPrefix(digits)
        if (start >= ids.size) return emptyList()
        val result = ArrayList<ObjectId>()
        var index = start
        while (index < ids.size && startsWithHex(ids[index], digits)) {
            result.add(ids[index])
            index++
        }
        return result
    }

    /** Returns true when this index contains [id]. */
    fun contains(id: ObjectId): Boolean = find(id) >= 0

    private fun checkIndex(index: Int) {
        require(index in ids.indices) { "index out of bounds: $index (count ${ids.size})" }
    }

    private fun lowerBoundPrefix(prefix: ByteArray): Int {
        var low = 0
        var high = ids.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (compareIdToPrefix(ids[middle], prefix) < 0) low = middle + 1 else high = middle
        }
        return low
    }

    private fun lowerBoundHexPrefix(prefix: IntArray): Int {
        var low = 0
        var high = ids.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (compareIdToHexPrefix(ids[middle], prefix) < 0) low = middle + 1 else high = middle
        }
        return low
    }

    private fun startsWith(id: ObjectId, prefix: ByteArray): Boolean {
        for (index in prefix.indices) {
            if (id.byteAt(index) != (prefix[index].toInt() and 0xFF)) return false
        }
        return true
    }

    private fun startsWithHex(id: ObjectId, digits: IntArray): Boolean {
        for (index in digits.indices) {
            val value = id.byteAt(index / 2)
            val nibble = if (index % 2 == 0) value ushr 4 else value and 0x0F
            if (nibble != digits[index]) return false
        }
        return true
    }

    /** Compares an id with a byte prefix; a completed prefix compares equal. */
    private fun compareIdToPrefix(id: ObjectId, prefix: ByteArray): Int {
        for (index in prefix.indices) {
            val difference = id.byteAt(index) - (prefix[index].toInt() and 0xFF)
            if (difference != 0) return difference
        }
        return 0
    }

    private fun compareIdToHexPrefix(id: ObjectId, digits: IntArray): Int {
        for (index in digits.indices) {
            val value = id.byteAt(index / 2)
            val nibble = if (index % 2 == 0) value ushr 4 else value and 0x0F
            val difference = nibble - digits[index]
            if (difference != 0) return difference
        }
        return 0
    }

    companion object {
        private const val MAGIC: Int = 0xFF744F63.toInt()
        private const val FANOUT_ENTRIES: Int = 256
        private const val FANOUT_BYTES: Int = FANOUT_ENTRIES * 4
        private const val CHECKSUM_BYTES: Int = 20

        /**
         * Parses and validates a complete `.idx` file.
         *
         * @throws CorruptPackException for malformed data or a checksum mismatch.
         * @throws UnsupportedPackException for an index version other than 1 or 2.
         */
        fun parse(data: ByteArray): PackIndex {
            if (data.size < FANOUT_BYTES + 2 * CHECKSUM_BYTES) {
                throw CorruptPackException(
                    "pack index is truncated: ${data.size} bytes"
                )
            }
            verifyIndexChecksum(data)

            val magic = readU32(data, 0)
            return if (magic == (MAGIC.toLong() and 0xFFFFFFFFL)) {
                parseV2(data)
            } else {
                parseV1(data)
            }
        }

        private fun parseV2(data: ByteArray): PackIndex {
            val version = readU32(data, 4)
            if (version != 2L) {
                throw UnsupportedPackException("unsupported pack index version: $version")
            }
            val trailerStart = data.size - 2 * CHECKSUM_BYTES
            val fanout = readFanout(data, 8)
            val countLong = fanout[FANOUT_ENTRIES - 1]
            if (countLong > Int.MAX_VALUE) {
                throw UnsupportedPackException(
                    "pack index contains too many objects: $countLong"
                )
            }
            if (countLong > data.size / 20L) {
                throw CorruptPackException(
                    "pack index fanout count $countLong exceeds the file size ${data.size}"
                )
            }
            val count = countLong.toInt()
            val idsStart = 8L + FANOUT_BYTES
            val crcStart = idsStart + countLong * 20L
            val offsetStart = crcStart + countLong * 4L
            val largeStart = offsetStart + countLong * 4L
            if (largeStart > trailerStart) {
                throw CorruptPackException(
                    "pack index is truncated: needs at least $largeStart bytes, has ${data.size}"
                )
            }
            val largeBytes = trailerStart - largeStart
            if (largeBytes % 8 != 0L) {
                throw CorruptPackException(
                    "pack index large-offset table has a partial entry: $largeBytes bytes"
                )
            }
            val largeCountLong = largeBytes / 8
            if (largeCountLong > Int.MAX_VALUE) {
                throw UnsupportedPackException(
                    "pack index has too many large offsets: $largeCountLong"
                )
            }
            val largeCount = largeCountLong.toInt()

            val ids = ArrayList<ObjectId>(count)
            val offsets = LongArray(count)
            val crcs = IntArray(count)
            val seenLarge = BooleanArray(largeCount)
            var referencedLargeCount = 0
            var index = 0
            while (index < count) {
                val idOffset = (idsStart + index * 20L).toInt()
                ids.add(ObjectId(data.copyOfRange(idOffset, idOffset + 20)))
                crcs[index] = readU32(data, (crcStart + index * 4L).toInt()).toInt()
                val rawOffset = readU32(data, (offsetStart + index * 4L).toInt())
                if (rawOffset and 0x80000000L != 0L) {
                    val largeIndex = (rawOffset and 0x7FFFFFFFL).toInt()
                    if (largeIndex >= largeCount) {
                        throw CorruptPackException(
                            "pack index offset entry $index references large offset " +
                                "$largeIndex, but the table has $largeCount entries"
                        )
                    }
                    if (seenLarge[largeIndex]) {
                        throw CorruptPackException(
                            "pack index large offset table entry $largeIndex is " +
                                "referenced by more than one offset entry"
                        )
                    }
                    seenLarge[largeIndex] = true
                    referencedLargeCount++
                    val value = readU64(data, (largeStart + largeIndex * 8L).toInt())
                    if (value < 0) {
                        throw CorruptPackException(
                            "pack index large offset $largeIndex does not fit in a signed 64-bit value"
                        )
                    }
                    offsets[index] = value
                } else {
                    offsets[index] = rawOffset
                }
                index++
            }
            if (referencedLargeCount != largeCount) {
                throw CorruptPackException(
                    "pack index has ${largeCount - referencedLargeCount} " +
                        "unreferenced large offset(s)"
                )
            }
            validateIdsAndFanout(ids, fanout)
            val packChecksum = ObjectId(
                data.copyOfRange(trailerStart, trailerStart + CHECKSUM_BYTES)
            )
            val indexChecksum = ObjectId(
                data.copyOfRange(trailerStart + CHECKSUM_BYTES, data.size)
            )
            return PackIndex(2, ids, offsets, crcs, packChecksum, indexChecksum)
        }

        private fun parseV1(data: ByteArray): PackIndex {
            val trailerStart = data.size - 2 * CHECKSUM_BYTES
            if (trailerStart < FANOUT_BYTES) {
                throw CorruptPackException("pack index v1 is truncated: ${data.size} bytes")
            }
            val fanout = readFanout(data, 0)
            val countLong = fanout[FANOUT_ENTRIES - 1]
            if (countLong > Int.MAX_VALUE) {
                throw UnsupportedPackException(
                    "pack index contains too many objects: $countLong"
                )
            }
            val expectedLong = FANOUT_BYTES.toLong() + countLong * 24L + 2L * CHECKSUM_BYTES
            if (expectedLong != data.size.toLong()) {
                throw CorruptPackException(
                    "pack index v1 length mismatch: expected $expectedLong bytes for " +
                        "$countLong objects, was ${data.size}"
                )
            }
            val count = countLong.toInt()
            val ids = ArrayList<ObjectId>(count)
            val offsets = LongArray(count)
            val crcs = IntArray(count) { 0 }
            var index = 0
            while (index < count) {
                val entry = (FANOUT_BYTES.toLong() + index * 24L).toInt()
                offsets[index] = readU32(data, entry)
                ids.add(ObjectId(data.copyOfRange(entry + 4, entry + 24)))
                index++
            }
            validateIdsAndFanout(ids, fanout)
            val packChecksum = ObjectId(
                data.copyOfRange(trailerStart, trailerStart + CHECKSUM_BYTES)
            )
            val indexChecksum = ObjectId(
                data.copyOfRange(trailerStart + CHECKSUM_BYTES, data.size)
            )
            return PackIndex(1, ids, offsets, crcs, packChecksum, indexChecksum)
        }

        private fun verifyIndexChecksum(data: ByteArray) {
            if (data.size < CHECKSUM_BYTES) {
                throw CorruptPackException("pack index is truncated: ${data.size} bytes")
            }
            val computed = Sha1.digest(data, 0, data.size - CHECKSUM_BYTES)
            val stored = data.copyOfRange(data.size - CHECKSUM_BYTES, data.size)
            if (!computed.contentEquals(stored)) {
                throw CorruptPackException(
                    "pack index checksum mismatch: expected ${Hex.encode(stored)}, " +
                        "computed ${Hex.encode(computed)}"
                )
            }
        }

        private fun readFanout(data: ByteArray, offset: Int): LongArray {
            val fanout = LongArray(FANOUT_ENTRIES)
            var index = 0
            var previous = 0L
            while (index < FANOUT_ENTRIES) {
                val value = readU32(data, offset + index * 4)
                if (value < previous) {
                    throw CorruptPackException(
                        "pack index fanout is not monotonic at entry $index: " +
                            "$value follows $previous"
                    )
                }
                fanout[index] = value
                previous = value
                index++
            }
            return fanout
        }

        private fun validateIdsAndFanout(ids: List<ObjectId>, fanout: LongArray) {
            val counts = LongArray(FANOUT_ENTRIES)
            var index = 0
            while (index < ids.size) {
                if (index > 0 && compareIds(ids[index - 1], ids[index]) >= 0) {
                    throw CorruptPackException(
                        "pack index object ids are not strictly sorted at entry $index " +
                            "(${ids[index - 1].name()} then ${ids[index].name()})"
                    )
                }
                counts[ids[index].byteAt(0)]++
                index++
            }
            var cumulative = 0L
            index = 0
            while (index < FANOUT_ENTRIES) {
                cumulative += counts[index]
                if (fanout[index] != cumulative) {
                    throw CorruptPackException(
                        "pack index fanout entry $index is ${fanout[index]}, " +
                            "but $cumulative object ids have a first byte <= $index"
                    )
                }
                index++
            }
        }

        private fun compareIds(left: ObjectId, right: ObjectId): Int {
            var index = 0
            while (index < ObjectId.RAW_BYTES) {
                val difference = left.byteAt(index) - right.byteAt(index)
                if (difference != 0) return difference
                index++
            }
            return 0
        }

        private fun readU32(data: ByteArray, offset: Int): Long {
            if (offset < 0 || offset + 4 > data.size) {
                throw CorruptPackException("pack index is truncated at byte $offset")
            }
            return ((data[offset].toLong() and 0xFF) shl 24) or
                ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or
                (data[offset + 3].toLong() and 0xFF)
        }

        private fun readU64(data: ByteArray, offset: Int): Long {
            if (offset < 0 || offset + 8 > data.size) {
                throw CorruptPackException("pack index is truncated at byte $offset")
            }
            var value = 0L
            var index = 0
            while (index < 8) {
                value = (value shl 8) or (data[offset + index].toLong() and 0xFF)
                index++
            }
            return value
        }

        private fun hexDigit(character: Char): Int = when (character) {
            in '0'..'9' -> character - '0'
            in 'a'..'f' -> character - 'a' + 10
            in 'A'..'F' -> character - 'A' + 10
            else -> -1
        }
    }
}
