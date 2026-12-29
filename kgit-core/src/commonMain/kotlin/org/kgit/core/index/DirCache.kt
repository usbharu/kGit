package org.kgit.core.index

import org.kgit.core.ObjectId
import org.kgit.core.fs.FileStore
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Sha1

/**
 * An in-memory Git index (dircache), version 2, 3 or 4.
 *
 * Entries are sorted by raw path bytes and then by stage, exactly like the
 * on-disk format. The constructor copies and validates its inputs, so a
 * [DirCache] instance is immutable and can be shared freely.
 *
 * Version 4 stores each path as a varint prefix-strip count plus a suffix,
 * sharing the common prefix with the previous entry. It has no 8-byte entry
 * padding.
 */
class DirCache(
    entries: List<DirCacheEntry>,
    val version: Int = 2,
    extensions: List<IndexExtension> = emptyList()
) {
    init {
        require(version == 2 || version == 3 || version == 4) {
            "index version must be 2, 3 or 4, was $version"
        }
    }

    /** Entries in canonical index order: raw path bytes, then stage. */
    val entries: List<DirCacheEntry> = entries.sortedWith(ENTRY_ORDER)

    /** Optional trailing extensions, in file order. */
    val extensions: List<IndexExtension> = extensions.toList()

    init {
        validateEntries(this.entries)
    }

    /** Number of entries (including stages 1..3). */
    val size: Int get() = entries.size

    /** Returns the entry for [path] at [stage], or `null`. */
    fun getEntry(path: String, stage: Int = 0): DirCacheEntry? {
        require(stage in 0..3) { "index stage must be in 0..3, was $stage" }
        val bytes = path.encodeToByteArray()
        return entries.firstOrNull { it.stage == stage && it.rawPathBytes().contentEquals(bytes) }
    }

    /** Returns all stages for [path], ordered by stage. */
    fun getEntries(path: String): List<DirCacheEntry> {
        val bytes = path.encodeToByteArray()
        return entries.filter { it.rawPathBytes().contentEquals(bytes) }.sortedBy { it.stage }
    }

    /**
     * Returns entries matching [pathspec]. Empty and `.` mean the whole index;
     * otherwise a path matches itself and every path below it.
     */
    fun entries(pathspec: String): List<DirCacheEntry> {
        if (pathspec.isEmpty() || pathspec == ".") return entries
        var normalized = pathspec.replace('\\', '/')
        while (normalized.endsWith("/")) normalized = normalized.dropLast(1)
        if (normalized.isEmpty()) return entries
        val spec = normalized.encodeToByteArray()
        return entries.filter { matchesPathPrefix(it.rawPathBytes(), spec) }
    }

    /** Serializes this index, including its trailing SHA-1 checksum. */
    fun encode(): ByteArray {
        val writer = ByteArrayBuilder(12 + entries.size * 72 + 20)
        writer.writeAscii(MAGIC)
        writer.writeInt32Be(version)
        writer.writeInt32Be(entries.size)

        var previousPath = ByteArray(0)
        for (entry in entries) {
            encodeEntry(writer, entry, previousPath)
            previousPath = entry.rawPathBytes()
        }

        for (extension in extensions) {
            if (extension.signature in DROPPED_EXTENSIONS) continue
            if (extension.signature == SPLIT_INDEX_EXTENSION) {
                throw IllegalArgumentException("split index extension is not supported")
            }
            writer.writeAscii(extension.signature)
            writer.writeInt32Be(extension.length)
            writer.write(extension.dataUnsafe())
        }

        val payload = writer.toByteArray()
        return payload + Sha1.digest(payload)
    }

    /** Writes this index through [store], without taking `index.lock`. */
    fun write(store: FileStore, path: String = "index") {
        store.write(path, encode())
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is DirCache &&
                version == other.version &&
                entries == other.entries &&
                extensions == other.extensions)

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + entries.hashCode()
        result = 31 * result + extensions.hashCode()
        return result
    }

    override fun toString(): String = "DirCache(v$version, $size entries)"

    private fun encodeEntry(
        writer: ByteArrayBuilder,
        entry: DirCacheEntry,
        previousPath: ByteArray
    ) {
        val extended = entry.skipWorktree || entry.intentToAdd
        if (extended && version < 3) {
            throw IllegalArgumentException(
                "index version $version cannot represent skip-worktree or intent-to-add " +
                    "flags; use index version 3"
            )
        }

        writer.writeInt32Be(entry.ctimeSeconds)
        writer.writeInt32Be(entry.ctimeNanos)
        writer.writeInt32Be(entry.mtimeSeconds)
        writer.writeInt32Be(entry.mtimeNanos)
        writer.writeInt32Be(entry.dev)
        writer.writeInt32Be(entry.ino)
        writer.writeInt32Be(entry.mode.bits)
        writer.writeInt32Be(entry.uid)
        writer.writeInt32Be(entry.gid)
        writer.writeInt32Be(entry.size.toInt())
        writer.write(entry.objectId.toByteArray())

        val nameLength = entry.rawPathBytes().size
        var flags = entry.stage shl 12
        if (entry.assumeValid) flags = flags or FLAG_ASSUME_VALID
        if (extended) flags = flags or FLAG_EXTENDED
        flags = flags or minOf(nameLength, NAME_LENGTH_MASK)
        writeUInt16(writer, flags)

        if (extended) {
            var extendedFlags = 0
            if (entry.intentToAdd) extendedFlags = extendedFlags or EXTENDED_INTENT_TO_ADD
            if (entry.skipWorktree) extendedFlags = extendedFlags or EXTENDED_SKIP_WORKTREE
            writeUInt16(writer, extendedFlags)
        }

        val pathBytes = entry.rawPathBytes()
        if (version == 4) {
            val common = commonPrefixLength(previousPath, pathBytes)
            writeVarint(writer, previousPath.size - common)
            writer.write(pathBytes, common, pathBytes.size - common)
            writer.writeByte(0)
            return
        }
        val baseLength = if (extended) EXTENDED_ENTRY_HEADER_BYTES else ENTRY_HEADER_BYTES
        writer.write(pathBytes)
        val total = (baseLength + pathBytes.size + 8) and 0x7FFFFFF8
        val padding = total - baseLength - pathBytes.size
        repeat(padding) { writer.writeByte(0) }
    }

    private fun commonPrefixLength(left: ByteArray, right: ByteArray): Int {
        val limit = minOf(left.size, right.size)
        var index = 0
        while (index < limit && left[index] == right[index]) index++
        return index
    }

    /**
     * Writes Git's `encode_varint` representation. Git stores the most
     * significant 7-bit group first and subtracts one from every group that is
     * followed by another group. For example 200 encodes as `80 48`, not as
     * LEB128's `C8 01`.
     */
    private fun writeVarint(writer: ByteArrayBuilder, input: Int) {
        require(input >= 0) { "varint value must be non-negative, was $input" }
        if (input < 0x80) {
            writer.writeByte(input)
            return
        }
        val encoded = IntArray(VARINT_MAX_BYTES)
        var position = encoded.size - 1
        var value = input
        encoded[position] = value and 0x7F
        value = value ushr 7
        while (value != 0) { // mutflow:ignore mutating this bound can make varint encoding loop forever
            value -= 1
            encoded[--position] = 0x80 or (value and 0x7F)
            value = value ushr 7
        }
        for (index in position until encoded.size) {
            writer.writeByte(encoded[index])
        }
    }

    private fun writeUInt16(writer: ByteArrayBuilder, value: Int) {
        writer.writeByte((value ushr 8) and 0xFF)
        writer.writeByte(value and 0xFF)
    }

    companion object {
        private const val MAGIC = "DIRC"
        private const val ENTRY_HEADER_BYTES = 62
        private const val EXTENDED_ENTRY_HEADER_BYTES = 64
        private const val CHECKSUM_BYTES = 20

        private const val FLAG_ASSUME_VALID = 0x8000
        private const val FLAG_EXTENDED = 0x4000
        private const val NAME_LENGTH_MASK = 0x0FFF
        private const val EXTENDED_INTENT_TO_ADD = 0x2000
        private const val EXTENDED_SKIP_WORKTREE = 0x4000
        private const val EXTENDED_RESERVED_MASK = 0x9FFF

        /** Maximum encoded length of an [Int] in Git's varint (5 groups). */
        private const val VARINT_MAX_BYTES = 8
        private const val VARINT_OVERFLOW_MASK = 0xFE00_0000_0000_0000uL

        private const val SPLIT_INDEX_EXTENSION = "link"

        /** Extensions that Git regenerates and that must not survive an edit. */
        private val DROPPED_EXTENSIONS = setOf("TREE", "EOIE", "IEOT", "UNTR", "FSMN")

        /**
         * Git's extension contract: signatures starting with A-Z are optional
         * (a reader may ignore them, so unknown upper-case extensions are kept
         * byte-for-byte), while lower-case signatures are mandatory. kGit has
         * no supported mandatory extension besides rejecting `link`, so the
         * set is empty.
         */
        private val KNOWN_MANDATORY_EXTENSIONS = emptySet<String>()

        private val ENTRY_ORDER = Comparator<DirCacheEntry> { left, right ->
            val byPath = compareUnsigned(left.rawPathBytes(), right.rawPathBytes())
            if (byPath != 0) byPath else left.stage.compareTo(right.stage)
        }

        /** Reads an index from its complete on-disk representation. */
        fun read(bytes: ByteArray): DirCache {
            if (bytes.size < 12 + CHECKSUM_BYTES) {
                throw CorruptIndexException(
                    "index is too short: ${bytes.size} bytes (minimum ${12 + CHECKSUM_BYTES})"
                )
            }
            val checksumOffset = bytes.size - CHECKSUM_BYTES
            val expected = bytes.copyOfRange(checksumOffset, bytes.size)
            val actual = Sha1.digest(bytes, 0, checksumOffset)
            if (!expected.contentEquals(actual)) {
                throw CorruptIndexException(
                    "index checksum mismatch: stored ${hex(expected)}, computed ${hex(actual)}"
                )
            }

            if (bytes[0] != 'D'.code.toByte() ||
                bytes[1] != 'I'.code.toByte() ||
                bytes[2] != 'R'.code.toByte() ||
                bytes[3] != 'C'.code.toByte()
            ) {
                throw CorruptIndexException("index header is not DIRC")
            }

            val version = readInt32(bytes, 4)
            when (version) {
                2, 3, 4 -> Unit
                else -> throw CorruptIndexException("unsupported index version: $version")
            }

            val count = readInt32(bytes, 8)
            if (count < 0) throw CorruptIndexException("invalid index entry count: $count")
            val maximumEntries = (checksumOffset - 12) / 64
            if (count > maximumEntries) {
                throw CorruptIndexException(
                    "index entry count $count exceeds the remaining ${checksumOffset - 12} bytes"
                )
            }

            val entries = ArrayList<DirCacheEntry>(count)
            var offset = 12
            var entryIndex = 0
            var previousPath = ByteArray(0)
            while (entryIndex < count) {
                val entry = readEntry(bytes, offset, checksumOffset, version, previousPath)
                entries.add(entry.entry)
                previousPath = entry.pathBytes
                offset = entry.nextOffset
                entryIndex++
            }
            // A serialized index must already be in canonical (raw path, stage)
            // order. Sorting here would silently repair a corrupt or hostile
            // file and hide the inconsistency from the caller.
            for (index in 1 until entries.size) {
                if (ENTRY_ORDER.compare(entries[index - 1], entries[index]) >= 0) {
                    throw CorruptIndexException(
                        "index entries are not in canonical order at entry $index " +
                            "('${entries[index].path}')"
                    )
                }
            }

            val extensions = ArrayList<IndexExtension>()
            while (offset < checksumOffset) {
                if (checksumOffset - offset < 8) {
                    throw CorruptIndexException(
                        "truncated index extension at offset $offset"
                    )
                }
                val signature = try {
                    bytes.copyOfRange(offset, offset + 4).decodeToString(throwOnInvalidSequence = true)
                } catch (exception: Exception) {
                    throw CorruptIndexException(
                        "index extension signature is not valid text at offset $offset",
                        exception
                    )
                }
                val length = readInt32(bytes, offset + 4)
                if (length < 0) {
                    throw CorruptIndexException(
                        "index extension '$signature' has a negative length: $length"
                    )
                }
                if (length > checksumOffset - offset - 8) {
                    throw CorruptIndexException(
                        "index extension '$signature' declares $length bytes but only " +
                            "${checksumOffset - offset - 8} remain"
                    )
                }
                val data = bytes.copyOfRange(offset + 8, offset + 8 + length)
                validateExtensionSignature(signature)
                extensions.add(
                    try {
                        IndexExtension(signature, data)
                    } catch (exception: IllegalArgumentException) {
                        throw CorruptIndexException(
                            "invalid index extension at offset $offset: ${exception.message}",
                            exception
                        )
                    }
                )
                offset += 8 + length
            }
            if (offset != checksumOffset) {
                throw CorruptIndexException(
                    "index has trailing garbage after its extensions at offset $offset"
                )
            }

            return try {
                DirCache(entries, version, extensions)
            } catch (exception: IllegalArgumentException) {
                throw CorruptIndexException(exception.message ?: "invalid index", exception)
            }
        }

        /** Reads `<path>` from [store]. A missing file is an empty index. */
        fun read(store: FileStore, path: String = "index"): DirCache {
            if (!store.exists(path)) return DirCache(emptyList())
            return read(store.read(path))
        }

        private fun readEntry(
            bytes: ByteArray,
            offset: Int,
            checksumOffset: Int,
            version: Int,
            previousPath: ByteArray
        ): ParsedEntry {
            if (checksumOffset - offset < ENTRY_HEADER_BYTES) {
                throw CorruptIndexException(
                    "truncated index entry at offset $offset: only ${checksumOffset - offset} bytes remain"
                )
            }
            val ctimeSeconds = readInt32(bytes, offset)
            val ctimeNanos = readInt32(bytes, offset + 4)
            val mtimeSeconds = readInt32(bytes, offset + 8)
            val mtimeNanos = readInt32(bytes, offset + 12)
            val dev = readInt32(bytes, offset + 16)
            val ino = readInt32(bytes, offset + 20)
            val modeBits = readInt32(bytes, offset + 24)
            val uid = readInt32(bytes, offset + 28)
            val gid = readInt32(bytes, offset + 32)
            val size = readInt32(bytes, offset + 36).toLong() and 0xFFFF_FFFFL
            val objectId = ObjectId(bytes.copyOfRange(offset + 40, offset + 60))
            val flags = readUInt16(bytes, offset + 60)

            val stage = (flags ushr 12) and 0x3
            val assumeValid = flags and FLAG_ASSUME_VALID != 0
            val extended = flags and FLAG_EXTENDED != 0
            if (extended && version < 3) {
                throw CorruptIndexException(
                    "index entry at offset $offset has the extended flag in version 2"
                )
            }

            val baseLength = if (extended) EXTENDED_ENTRY_HEADER_BYTES else ENTRY_HEADER_BYTES
            if (checksumOffset - offset < baseLength) {
                throw CorruptIndexException(
                    "truncated index entry at offset $offset: extended header is incomplete"
                )
            }
            var intentToAdd = false
            var skipWorktree = false
            if (extended) {
                val extendedFlags = readUInt16(bytes, offset + 62)
                if (extendedFlags and EXTENDED_RESERVED_MASK != 0) {
                    throw CorruptIndexException(
                        "index entry at offset $offset has unknown extended flags " +
                            "0x${extendedFlags.toString(16)}"
                    )
                }
                intentToAdd = extendedFlags and EXTENDED_INTENT_TO_ADD != 0
                skipWorktree = extendedFlags and EXTENDED_SKIP_WORKTREE != 0
            }

            val nameStart = offset + baseLength
            val pathBytes: ByteArray
            val entryEnd: Int
            if (version == 4) {
                var cursor = nameStart
                if (cursor >= checksumOffset) {
                    throw CorruptIndexException(
                        "truncated version-4 index path at offset $offset"
                    )
                }
                var byte = bytes[cursor++].toInt() and 0xFF
                var removeValue = (byte and 0x7F).toULong()
                // Git's decode_varint: each continuation byte adds one to the
                // accumulated value before shifting it left by seven bits.
                while (byte and 0x80 != 0) { // mutflow:ignore mutating this test can make varint decoding loop forever
                    removeValue += 1uL
                    if (removeValue == 0uL ||
                        (removeValue and VARINT_OVERFLOW_MASK) != 0uL
                    ) {
                        throw CorruptIndexException(
                            "version-4 index path prefix at offset $offset is too large"
                        )
                    }
                    if (cursor >= checksumOffset) {
                        throw CorruptIndexException(
                            "truncated version-4 index path at offset $offset"
                        )
                    }
                    byte = bytes[cursor++].toInt() and 0xFF
                    removeValue = (removeValue shl 7) + (byte and 0x7F).toULong()
                }
                if (removeValue > previousPath.size.toULong()) {
                    throw CorruptIndexException(
                        "version-4 index entry at offset $offset removes $removeValue bytes " +
                            "from a ${previousPath.size}-byte previous path"
                    )
                }
                val remove = removeValue.toInt()
                var nul = cursor
                while (nul < checksumOffset && bytes[nul] != 0.toByte()) nul++
                if (nul >= checksumOffset) {
                    throw CorruptIndexException(
                        "version-4 index entry path at offset $offset is not NUL-terminated"
                    )
                }
                val suffix = bytes.copyOfRange(cursor, nul)
                pathBytes = previousPath.copyOf(previousPath.size - remove) + suffix
                entryEnd = nul + 1
            } else {
                val nameLengthField = flags and NAME_LENGTH_MASK
                val nameLength: Int
                if (nameLengthField < NAME_LENGTH_MASK) {
                    nameLength = nameLengthField
                    if (nameStart + nameLength >= checksumOffset) {
                        throw CorruptIndexException(
                            "index entry path at offset $offset is not followed by a NUL terminator"
                        )
                    }
                    if (bytes[nameStart + nameLength] != 0.toByte()) {
                        throw CorruptIndexException(
                            "index entry path at offset $offset is not NUL-terminated"
                        )
                    }
                } else {
                    var nul = nameStart
                    while (nul < checksumOffset && bytes[nul] != 0.toByte()) nul++
                    if (nul >= checksumOffset) {
                        throw CorruptIndexException(
                            "index entry path at offset $offset is not NUL-terminated"
                        )
                    }
                    nameLength = nul - nameStart
                    if (nameLength < NAME_LENGTH_MASK) {
                        throw CorruptIndexException(
                            "index entry at offset $offset stores the long-name marker for a " +
                                "$nameLength-byte path"
                        )
                    }
                }

                val totalLong = (baseLength.toLong() + nameLength + 8L) and 0x7FFFFFF8L
                if (totalLong > checksumOffset - offset) {
                    throw CorruptIndexException(
                        "index entry at offset $offset declares $nameLength path bytes but is truncated"
                    )
                }
                val total = totalLong.toInt()
                var padding = nameStart + nameLength + 1
                entryEnd = offset + total
                while (padding < entryEnd) {
                    if (bytes[padding] != 0.toByte()) {
                        throw CorruptIndexException(
                            "index entry at offset $offset has non-zero padding at offset $padding"
                        )
                    }
                    padding++
                }
                pathBytes = bytes.copyOfRange(nameStart, nameStart + nameLength)
            }
            val mode = try {
                org.kgit.core.objects.FileMode.fromBits(modeBits)
            } catch (exception: IllegalArgumentException) {
                throw CorruptIndexException(
                    "index entry at offset $offset has unknown mode ${modeBits.toString(8)}",
                    exception
                )
            }
            if (mode.isTree) {
                throw CorruptIndexException(
                    "index entry at offset $offset has tree mode ${mode.bits.toString(8)}"
                )
            }

            val entry = try {
                DirCacheEntry(
                    pathBytes = pathBytes,
                    objectId = objectId,
                    mode = mode,
                    stage = stage,
                    ctimeSeconds = ctimeSeconds,
                    ctimeNanos = ctimeNanos,
                    mtimeSeconds = mtimeSeconds,
                    mtimeNanos = mtimeNanos,
                    dev = dev,
                    ino = ino,
                    uid = uid,
                    gid = gid,
                    size = size,
                    assumeValid = assumeValid,
                    skipWorktree = skipWorktree,
                    intentToAdd = intentToAdd
                )
            } catch (exception: IllegalArgumentException) {
                throw CorruptIndexException(
                    "invalid index entry at offset $offset: ${exception.message}",
                    exception
                )
            }
            return ParsedEntry(entry, entryEnd, pathBytes)
        }

        private fun validateExtensionSignature(signature: String) {
            if (signature == SPLIT_INDEX_EXTENSION) {
                throw CorruptIndexException(
                    "split index extension '$SPLIT_INDEX_EXTENSION' is not supported"
                )
            }
            val first = signature.firstOrNull() ?: return
            // Git: optional extensions start with A-Z; mandatory extensions
            // start with a-z. Unknown mandatory data changes index semantics,
            // so it cannot be ignored or preserved safely.
            if (first in 'a'..'z' && signature !in KNOWN_MANDATORY_EXTENSIONS) {
                throw CorruptIndexException(
                    "unknown mandatory index extension '$signature'"
                )
            }
        }

        private fun validateEntries(entries: List<DirCacheEntry>) {
            var previous: DirCacheEntry? = null
            for (entry in entries) {
                val prior = previous
                if (prior != null &&
                    prior.stage == entry.stage &&
                    prior.rawPathBytes().contentEquals(entry.rawPathBytes())
                ) {
                    throw IllegalArgumentException(
                        "duplicate index entry for '${entry.path}' at stage ${entry.stage}"
                    )
                }
                previous = entry
            }

            val stageZero = entries.filter { it.stage == 0 }
                .map { PathKey(it.rawPathBytes()) }
                .toHashSet()
            for (entry in entries) {
                if (entry.stage != 0 && PathKey(entry.rawPathBytes()) in stageZero) {
                    throw IllegalArgumentException(
                        "index path '${entry.path}' has both stage 0 and conflict stages"
                    )
                }
            }
            for (key in stageZero) {
                val path = key.bytes
                var slash = path.indexOf('/'.code.toByte())
                while (slash >= 0) {
                    val prefix = path.copyOfRange(0, slash)
                    if (PathKey(prefix) in stageZero) {
                        throw IllegalArgumentException(
                            "index contains both '${prefix.decodeToString()}' and a path below it"
                        )
                    }
                    slash = indexOfByte(path, '/'.code.toByte(), slash + 1) // mutflow:ignore mutation can create an invalid search start
                }
            }
        }

        private fun indexOfByte(bytes: ByteArray, value: Byte, from: Int): Int {
            var index = from
            while (index < bytes.size) {
                if (bytes[index] == value) return index
                index++
            }
            return -1
        }

        private fun matchesPathPrefix(path: ByteArray, spec: ByteArray): Boolean {
            if (path.size < spec.size) return false
            for (index in spec.indices) {
                if (path[index] != spec[index]) return false
            }
            return path.size == spec.size || path[spec.size] == '/'.code.toByte()
        }

        private fun compareUnsigned(left: ByteArray, right: ByteArray): Int {
            val common = minOf(left.size, right.size)
            var index = 0
            while (index < common) {
                val a = left[index].toInt() and 0xFF
                val b = right[index].toInt() and 0xFF
                if (a != b) return a - b
                index++
            }
            return left.size - right.size
        }

        private fun readInt32(bytes: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 4 > bytes.size) {
                throw CorruptIndexException("index read past end at offset $offset")
            }
            return ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
        }

        private fun readUInt16(bytes: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 2 > bytes.size) {
                throw CorruptIndexException("index read past end at offset $offset")
            }
            return ((bytes[offset].toInt() and 0xFF) shl 8) or
                (bytes[offset + 1].toInt() and 0xFF)
        }

        private fun hex(bytes: ByteArray): String {
            val digits = "0123456789abcdef"
            val result = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val value = byte.toInt() and 0xFF
                result.append(digits[value ushr 4])
                result.append(digits[value and 0x0F])
            }
            return result.toString()
        }
    }

    private class ParsedEntry(
        val entry: DirCacheEntry,
        val nextOffset: Int,
        val pathBytes: ByteArray
    )

    /**
     * Wrapper that gives [ByteArray] content equality for the stage-0
     * file/directory conflict check.
     */
    private class PathKey(val bytes: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is PathKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }
}
