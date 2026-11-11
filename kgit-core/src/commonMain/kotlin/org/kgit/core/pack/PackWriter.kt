package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.fs.FileStore
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Crc32
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib

/**
 * The files produced by [PackWriter.write].
 *
 * @property packChecksum the pack checksum, which is also the SHA-1 trailer and
 * the `pack-<id>` file-name component.
 * @property packPath path of the `.pack` file inside the Git directory store.
 * @property indexPath path of the matching `.idx` file.
 * @property objectCount number of objects written.
 * @property packSize size of the complete `.pack` file in bytes, including the
 * header and trailer.
 * @property indexSize size of the complete `.idx` file in bytes.
 */
data class PackWriteResult(
    val packChecksum: ObjectId,
    val packPath: String,
    val indexPath: String,
    val objectCount: Int,
    val packSize: Long,
    val indexSize: Long
) {
    /** Alias used by callers that think of the checksum as the pack's id. */
    val packId: ObjectId get() = packChecksum

    /** Alias for [packPath]. */
    val path: String get() = packPath

    /** Alias for [packSize]. */
    val size: Long get() = packSize
}

/**
 * Writes non-delta Git pack version 2 files and their version 2 indexes.
 *
 * Objects are sorted by object id and stored as ordinary (non-delta) entries:
 * a Git pack object header followed by a zlib stream. This is a valid but larger
 * representation than Git's delta heuristics would produce; the resulting packs
 * are accepted by `git verify-pack` and `git fsck`, and kGit reads them through
 * the normal [PackFile] reader.
 *
 * The pack file is written first and then its index. Both writes go through
 * [FileStore.write], which publishes atomically where the platform supports it.
 * If publishing the index fails, a pack file created by this call is removed so
 * the repository is left without a half-written pack pair.
 *
 * @param objectDatabase source of object contents, whether loose or packed.
 * @param gitDir Git directory store; files are written below `objects/pack`.
 * @param maxObjectCount upper bound on the number of objects in one pack.
 * @param maxPackSizeBytes upper bound on the encoded pack size. The default
 * bounds the in-memory assembly of a single pack to 1 GiB.
 */
class PackWriter(
    private val objectDatabase: ObjectDatabase,
    private val gitDir: FileStore,
    private val maxObjectCount: Int = DEFAULT_MAX_OBJECT_COUNT,
    private val maxPackSizeBytes: Long = DEFAULT_MAX_PACK_SIZE_BYTES,
    private val maxObjectSizeBytes: Int = objectDatabase.maxObjectSizeBytes
) {
    init {
        require(maxObjectCount >= 0) {
            "maxObjectCount must not be negative: $maxObjectCount"
        }
        require(maxPackSizeBytes >= EMPTY_PACK_SIZE) {
            "maxPackSizeBytes must be at least $EMPTY_PACK_SIZE: $maxPackSizeBytes"
        }
        require(maxObjectSizeBytes > 0) {
            "maxObjectSizeBytes must be positive: $maxObjectSizeBytes"
        }
    }

    /**
     * Writes the objects named by [objectIds] into a new pack.
     *
     * Duplicate ids are collapsed. Every object is read before anything is
     * written; a missing or corrupt object rejects the whole operation without
     * leaving a partial pack or index behind.
     *
     * @param compressionLevel zlib level 0..9; 0 stores uncompressed payloads.
     * @throws IllegalArgumentException for invalid arguments, too many objects,
     * an oversized pack, or an id that is not a valid source object.
     * @throws org.kgit.core.errors.NoSuchObjectException when an id is missing.
     * @throws org.kgit.core.errors.CorruptPackException or
     * [CorruptObjectException] when a source object fails verification.
     */
    fun write(
        objectIds: Collection<ObjectId>,
        compressionLevel: Int = 6
    ): PackWriteResult {
        require(compressionLevel in 0..9) {
            "compression level must be in 0..9, was $compressionLevel"
        }
        val sorted = objectIds.distinct().sortedBy { it.name() }
        require(sorted.size <= maxObjectCount) {
            "refusing to write ${sorted.size} objects: the limit is $maxObjectCount"
        }

        val body = ByteArrayBuilder(estimatedBodySize(sorted.size))
        body.writeAscii("PACK")
        body.writeInt32Be(PACK_VERSION)
        body.writeInt32Be(sorted.size)

        val indexEntries = ArrayList<PackIndexWriteEntry>(sorted.size)
        for (id in sorted) {
            val raw = objectDatabase.readRaw(id)
            if (raw.id != id) {
                throw CorruptObjectException(
                    "object database returned ${raw.id.name()} for requested object ${id.name()}"
                )
            }
            require(raw.data.size <= maxObjectSizeBytes) {
                "object ${id.name()} is ${raw.data.size} bytes, exceeding the limit of " +
                    "$maxObjectSizeBytes bytes"
            }
            val offset = body.size.toLong()
            val header = encodeEntryHeader(raw.type.code, raw.data.size.toLong())
            val compressed = Zlib.deflate(raw.data, compressionLevel)
            val entrySize = header.size.toLong() + compressed.size.toLong()
            val projected = body.size.toLong() + entrySize + PACK_TRAILER_BYTES
            require(projected <= maxPackSizeBytes) {
                "pack would contain $projected bytes, exceeding the limit of " +
                    "$maxPackSizeBytes bytes"
            }
            var crc = Crc32.update(0, header, 0, header.size)
            crc = Crc32.update(crc, compressed, 0, compressed.size)
            body.write(header)
            body.write(compressed)
            indexEntries.add(
                PackIndexWriteEntry(
                    id = id,
                    crc32 = crc,
                    offset = offset,
                    type = raw.type,
                    size = raw.data.size.toLong()
                )
            )
        }

        val packBody = body.toByteArray()
        if (packBody.size.toLong() + PACK_TRAILER_BYTES > maxPackSizeBytes) {
            throw IllegalArgumentException(
                "pack would contain ${packBody.size + PACK_TRAILER_BYTES} bytes, " +
                    "exceeding the limit of $maxPackSizeBytes bytes"
            )
        }
        val checksumBytes = Sha1.digest(packBody)
        val packChecksum = ObjectId(checksumBytes)
        val packBytes = packBody + checksumBytes
        val indexBytes = PackIndexWriter.encode(indexEntries, packChecksum, packBytes)

        val name = "pack-${packChecksum.name()}"
        val packPath = "$PACK_DIRECTORY/$name.pack"
        val indexPath = "$PACK_DIRECTORY/$name.idx"
        publish(packPath, packBytes, indexPath, indexBytes)

        // Parse our own index with the strict reader before reporting success.
        val parsed = PackIndex.parse(indexBytes)
        check(parsed.objectCount == sorted.size) {
            "written index contains ${parsed.objectCount} objects, expected ${sorted.size}"
        }
        check(parsed.packChecksum == packChecksum) {
            "written index has pack checksum ${parsed.packChecksum.name()}, " +
                "expected ${packChecksum.name()}"
        }
        return PackWriteResult(
            packChecksum = packChecksum,
            packPath = packPath,
            indexPath = indexPath,
            objectCount = sorted.size,
            packSize = packBytes.size.toLong(),
            indexSize = indexBytes.size.toLong()
        )
    }

    private fun publish(
        packPath: String,
        packBytes: ByteArray,
        indexPath: String,
        indexBytes: ByteArray
    ) {
        val packExisted = gitDir.isFile(packPath)
        val indexExisted = gitDir.isFile(indexPath)
        gitDir.write(packPath, packBytes)
        try {
            gitDir.write(indexPath, indexBytes)
        } catch (failure: Throwable) {
            if (!packExisted) {
                try {
                    if (gitDir.isFile(packPath)) gitDir.delete(packPath)
                } catch (_: Throwable) {
                    // Preserve the original index publication failure. The pack
                    // is valid on its own; it just has no index yet.
                }
            }
            if (!indexExisted) {
                try {
                    if (gitDir.isFile(indexPath)) gitDir.delete(indexPath)
                } catch (_: Throwable) {
                    // Best effort: FileStore.write itself is atomic and should
                    // not leave a partial index.
                }
            }
            throw failure
        }
    }

    private fun encodeEntryHeader(typeCode: Int, size: Long): ByteArray {
        require(typeCode in 1..4) { "unsupported pack object type code: $typeCode" }
        require(size >= 0) { "object size must not be negative: $size" }
        val output = ByteArrayBuilder(10)
        var remaining = size
        var first = ((typeCode and 0x07) shl 4) or (remaining and 0x0F).toInt()
        remaining = remaining ushr 4
        if (remaining != 0L) first = first or 0x80
        output.writeByte(first)
        while (remaining != 0L) {
            var value = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining != 0L) value = value or 0x80
            output.writeByte(value)
        }
        return output.toByteArray()
    }

    private fun estimatedBodySize(objectCount: Int): Int {
        val estimate = PACK_HEADER_BYTES.toLong() + objectCount.toLong() * 64L
        return minOf(estimate, MAX_INITIAL_BUFFER_BYTES).toInt()
    }

    companion object {
        private const val PACK_DIRECTORY = "objects/pack"
        private const val PACK_VERSION = 2
        private const val PACK_HEADER_BYTES = 12
        private const val PACK_TRAILER_BYTES = 20
        private const val MAX_INITIAL_BUFFER_BYTES = 64L * 1024

        /** Empty pack size: 12-byte header plus 20-byte SHA-1 trailer. */
        const val EMPTY_PACK_SIZE: Long = PACK_HEADER_BYTES.toLong() + PACK_TRAILER_BYTES

        /**
         * 2^31-1 objects, which is the largest count the v2 index offset and
         * fanout tables can represent without overflowing their 32-bit fields.
         */
        const val DEFAULT_MAX_OBJECT_COUNT: Int = 0x7FFFFFFF

        /** Default maximum assembled pack size (1 GiB). */
        const val DEFAULT_MAX_PACK_SIZE_BYTES: Long = 1L shl 30
    }
}
