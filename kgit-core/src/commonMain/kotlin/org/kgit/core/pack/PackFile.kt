package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.ObjectTooLargeException
import org.kgit.core.errors.UnsupportedPackException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.withFileStoreLock
import org.kgit.core.storage.RawObject
import org.kgit.core.util.Crc32
import org.kgit.core.util.Sha1
import org.kgit.core.util.Sha1Digest
import org.kgit.core.util.Zlib

/**
 * Metadata for one object in a pack, as needed by `verify-pack`.
 *
 * @property id object id from the index.
 * @property type resolved object type (for deltas, the base's type).
 * @property size uncompressed object payload size.
 * @property compressedSize number of bytes occupied by the complete packed
 * representation of this object, including its entry header, optional base
 * reference, and compressed body. This equals the distance to the next object
 * boundary (or the end of the pack data for the final object), matching Git's
 * `size-in-packfile` column.
 * @property offset byte offset of the entry inside the pack.
 * @property deltaDepth number of delta links between this object and a
 * non-delta base; 0 for non-delta entries.
 * @property baseId immediate delta base id, or `null` for non-delta entries.
 */
data class PackEntryInfo(
    val id: ObjectId,
    val type: ObjectType,
    val size: Long,
    val compressedSize: Long,
    val offset: Long,
    val deltaDepth: Int,
    val baseId: ObjectId?
)

/**
 * On-disk metadata for one packed object, read without inflating its payload.
 *
 * @property compressedSize number of bytes occupied by the complete packed
 * representation of the object, matching Git's `%(objectsize:disk)`.
 * @property deltaBaseId immediate delta base, or `null` for a non-delta entry.
 */
data class PackObjectStorage(
    val compressedSize: Long,
    val deltaBaseId: ObjectId?
)

/**
 * A read-only Git pack file (`.pack`) paired with its validated index (`.idx`).
 *
 * The pack header and trailer SHA-1 are verified when the file is opened. Every
 * object read verifies the zlib stream length, the declared object or delta-data
 * size, the object type, and finally the object id produced by the resolved
 * content. Ordinary reads tolerate a CRC-32 mismatch in a version 2 index when
 * the pack trailer and resolved object hash still agree, matching Git's reader;
 * [readRawStrict], [entryInfos] and `verify-pack` check the CRC-32 as well.
 * Legacy version 1 indexes carry no CRC. Delta chains (ofs-delta and ref-delta)
 * are resolved recursively with a depth limit and cycle detection.
 *
 * A bounded LRU cache keeps recently resolved delta bases in memory. Cache
 * operations are protected by [withFileStoreLock]; resolution itself runs
 * outside the lock, so the cache never blocks on I/O and the native
 * implementation's global lock is not held recursively.
 */
class PackFile private constructor(
    private val store: FileStore,
    /** Path of the `.pack` file inside [store]. */
    val packPath: String,
    /** Path of the `.idx` file inside [store]. */
    val indexPath: String,
    /** The parsed index belonging to [packPath]. */
    val index: PackIndex,
    /** Total pack size in bytes, including the header and trailer. */
    val packSize: Long,
    private val maxObjectSizeBytes: Int,
    private val maxEntryBytes: Long,
    private val maxDeltaDepth: Int,
    private val maxCumulativeDeltaBytes: Long
) {
    /** Number of objects; always equal to the pack header count. */
    val objectCount: Int get() = index.objectCount

    private val packEnd: Long = packSize - TRAILER_BYTES
    private val offsetToIndex: Map<Long, Int>
    private val sortedOffsets: LongArray
    private val cache = ResolvedCache(CACHE_MAX_ENTRIES, CACHE_MAX_BYTES)

    init {
        val mapping = HashMap<Long, Int>(index.objectCount * 2)
        val offsets = LongArray(index.objectCount)
        var position = 0
        while (position < index.objectCount) {
            val offset = index.offsetAt(position)
            if (offset < PACK_HEADER_BYTES || offset >= packEnd) {
                throw CorruptPackException(
                    "$indexPath entry ${index.objectIdAt(position).name()} has offset " +
                        "$offset outside the pack data range [$PACK_HEADER_BYTES, $packEnd)"
                )
            }
            val previous = mapping.put(offset, position)
            if (previous != null) {
                throw CorruptPackException(
                    "$indexPath maps two objects to pack offset $offset"
                )
            }
            offsets[position] = offset
            position++
        }
        sortedOffsets = offsets
        sortedOffsets.sort()
        offsetToIndex = mapping

        // A pack has no unindexed data before the first object. Git starts the
        // first entry immediately after the 12-byte header, and an empty pack is
        // exactly its header plus SHA-1 trailer. Refuse otherwise even when the
        // trailer checksum is internally consistent.
        if (index.objectCount == 0) {
            val expected = PACK_HEADER_BYTES + TRAILER_BYTES
            if (packSize != expected.toLong()) {
                throw CorruptPackException(
                    "empty pack $packPath must be exactly $expected bytes " +
                        "(header plus trailer), but is $packSize bytes"
                )
            }
        } else if (sortedOffsets[0] != PACK_HEADER_BYTES.toLong()) {
            throw CorruptPackException(
                "$indexPath first object offset is ${sortedOffsets[0]}; expected " +
                    "$PACK_HEADER_BYTES immediately after the pack header"
            )
        }
    }

    /** Returns true when [id] is present in this pack's index. */
    fun has(id: ObjectId): Boolean = index.find(id) >= 0

    /**
     * Reads and returns [id].
     *
     * @param externalBaseResolver resolves a ref-delta base that is not stored in
     * this pack, for example a loose object or an object in another pack. It
     * returns `null` when the base is unavailable.
     * @throws NoSuchObjectException when [id] is absent from this pack's index.
     * @throws CorruptPackException when the entry is malformed or fails a check.
     */
    fun readRaw(
        id: ObjectId,
        externalBaseResolver: ((ObjectId) -> RawObject?)? = null
    ): RawObject = readRaw(
        id = id,
        context = newResolveContext(),
        externalBaseResolver = externalBaseResolver
    )

    /**
     * Reads [id] using the shared [context].
     *
     * The context carries the delta depth, cumulative inflation budget and
     * active-id set across packs. Callers that resolve cross-pack bases must pass
     * the same context to every participating [PackFile].
     */
    fun readRaw(
        id: ObjectId,
        context: PackResolveContext,
        externalBaseResolver: ((ObjectId) -> RawObject?)? = null
    ): RawObject = readRaw(id, context, externalBaseResolver, verifyCrc = false)

    /**
     * Reads [id] and verifies the index CRC-32 in addition to the checks done by
     * [readRaw].
     *
     * Git's ordinary object reader verifies the pack trailer and the object hash
     * but not the per-entry CRC-32, so a resealed index with only a damaged CRC
     * field still describes readable objects. Verification paths such as
     * `verify-pack` use this method (or [entryInfos]) to report that damage.
     */
    fun readRawStrict(
        id: ObjectId,
        externalBaseResolver: ((ObjectId) -> RawObject?)? = null
    ): RawObject = readRawStrict(
        id = id,
        context = newResolveContext(),
        externalBaseResolver = externalBaseResolver
    )

    /** Strict counterpart to [readRaw] that shares [context] across packs. */
    fun readRawStrict(
        id: ObjectId,
        context: PackResolveContext,
        externalBaseResolver: ((ObjectId) -> RawObject?)? = null
    ): RawObject = readRaw(id, context, externalBaseResolver, verifyCrc = true)

    private fun readRaw(
        id: ObjectId,
        context: PackResolveContext,
        externalBaseResolver: ((ObjectId) -> RawObject?)?,
        verifyCrc: Boolean
    ): RawObject {
        val index = index.find(id)
        if (index < 0) throw NoSuchObjectException(id)
        return resolveAt(
            offset = this.index.offsetAt(index),
            expectedId = id,
            externalBaseResolver = externalBaseResolver,
            context = context,
            verifyCrc = verifyCrc
        )
    }

    /** Reads the object stored at [offset]. */
    fun readRawAtOffset(
        offset: Long,
        externalBaseResolver: ((ObjectId) -> RawObject?)? = null
    ): RawObject = readRawAtOffset(
        offset = offset,
        context = newResolveContext(),
        externalBaseResolver = externalBaseResolver
    )

    /** Reads the object stored at [offset] using the shared [context]. */
    fun readRawAtOffset(
        offset: Long,
        context: PackResolveContext,
        externalBaseResolver: ((ObjectId) -> RawObject?)? = null
    ): RawObject {
        val index = offsetToIndex[offset]
            ?: throw CorruptPackException(
                "$packPath offset $offset is not an object boundary in $indexPath"
            )
        return resolveAt(
            offset = offset,
            expectedId = this.index.objectIdAt(index),
            externalBaseResolver = externalBaseResolver,
            context = context,
            verifyCrc = false
        )
    }

    /**
     * Returns metadata for every entry in this pack, in pack-offset order.
     *
     * The complete entry bytes are verified (length, zlib stream, CRC-32, and
     * object hash) and delta chains are resolved. Unlike [readRaw], ref-delta
     * bases must be present in this pack: `verify-pack` validates a pack as a
     * self-contained object store, not as a thin pack.
     *
     * @throws CorruptPackException for any invalid entry or unresolved base.
     */
    fun entryInfos(): List<PackEntryInfo> {
        val result = ArrayList<PackEntryInfo>(objectCount)
        for (offset in sortedOffsets) {
            result.add(entryInfoAtOffset(offset))
        }
        return result
    }

    /**
     * Returns metadata for the entry at [offset].
     *
     * @throws CorruptPackException when [offset] is not an object boundary or
     * the entry/base chain is invalid.
     */
    fun entryInfoAtOffset(offset: Long): PackEntryInfo =
        resolveInfoAt(
            offset = offset,
            context = newResolveContext()
        ).info

    /**
     * Returns on-disk metadata for [id] without inflating its payload.
     *
     * [PackObjectStorage.compressedSize] is the number of bytes the entry
     * occupies in the pack, including its header and any base reference. This is
     * the value Git reports for `%(objectsize:disk)`.
     *
     * [PackObjectStorage.deltaBaseId] is the immediate base of a delta entry, or
     * `null` when the entry stores the object directly. Only the entry header is
     * read; the body and delta chain are not verified.
     *
     * @return `null` when [id] is absent from this pack.
     * @throws CorruptPackException when the entry header is truncated or malformed.
     */
    fun objectStorage(id: ObjectId): PackObjectStorage? {
        val indexPosition = index.find(id)
        if (indexPosition < 0) return null
        val offset = index.offsetAt(indexPosition)
        val span = nextOffset(offset) - offset
        if (span <= 0L) {
            throw CorruptPackException("$packPath offset $offset has non-positive length $span")
        }
        val headerLength = minOf(span, MAX_STORAGE_HEADER_BYTES.toLong()).toInt()
        val bytes = try {
            store.readRange(packPath, offset, headerLength)
        } catch (exception: NoSuchFileException) {
            throw CorruptPackException("$packPath disappeared while reading $id", exception)
        }

        var cursor = 0
        if (bytes.isEmpty()) {
            throw CorruptPackException("$packPath offset $offset has an empty entry")
        }
        var byte = bytes[cursor++].toInt() and 0xFF
        val typeCode = (byte ushr 4) and 0x07
        if (typeCode == 0 || typeCode == 5 || typeCode > TYPE_REF_DELTA) {
            throw CorruptPackException(
                "$packPath entry ${id.name()} at offset $offset has unsupported object type $typeCode"
            )
        }
        while (byte and 0x80 != 0) {
            if (cursor >= bytes.size) {
                throw CorruptPackException(
                    "$packPath entry ${id.name()} at offset $offset has a truncated object header"
                )
            }
            byte = bytes[cursor++].toInt() and 0xFF
        }

        var baseId: ObjectId? = null
        when (typeCode) {
            TYPE_OFS_DELTA -> {
                if (cursor >= bytes.size) {
                    throw CorruptPackException(
                        "$packPath ofs-delta ${id.name()} at offset $offset is missing its base offset"
                    )
                }
                byte = bytes[cursor++].toInt() and 0xFF
                var distance = (byte and 0x7F).toLong()
                while (byte and 0x80 != 0) {
                    if (cursor >= bytes.size) {
                        throw CorruptPackException(
                            "$packPath ofs-delta ${id.name()} at offset $offset has a " +
                                "truncated base offset"
                        )
                    }
                    byte = bytes[cursor++].toInt() and 0xFF
                    if (distance > (Long.MAX_VALUE ushr 7) - 1L) {
                        throw CorruptPackException(
                            "$packPath ofs-delta ${id.name()} at offset $offset has a " +
                                "base offset that overflows 64 bits"
                        )
                    }
                    distance = ((distance + 1L) shl 7) or (byte and 0x7F).toLong()
                }
                if (distance <= 0L || distance > offset - PACK_HEADER_BYTES) {
                    throw CorruptPackException(
                        "$packPath ofs-delta ${id.name()} at offset $offset has an invalid " +
                            "base distance $distance"
                    )
                }
                val baseOffset = offset - distance
                val basePosition = offsetToIndex[baseOffset]
                    ?: throw CorruptPackException(
                        "$packPath ofs-delta ${id.name()} at offset $offset points to " +
                            "$baseOffset, which is not an object boundary"
                    )
                baseId = index.objectIdAt(basePosition)
            }
            TYPE_REF_DELTA -> {
                if (cursor + ObjectId.RAW_BYTES > bytes.size) {
                    throw CorruptPackException(
                        "$packPath ref-delta ${id.name()} at offset $offset has a truncated base id"
                    )
                }
                baseId = ObjectId(bytes.copyOfRange(cursor, cursor + ObjectId.RAW_BYTES))
            }
            else -> Unit
        }

        return PackObjectStorage(compressedSize = span, deltaBaseId = baseId)
    }

    private fun resolveInfoAt(
        offset: Long,
        context: PackResolveContext
    ): InfoResolution {
        val indexPosition = offsetToIndex[offset]
            ?: throw CorruptPackException(
                "$packPath offset $offset is not an object boundary in $indexPath"
            )
        val id = this.index.objectIdAt(indexPosition)
        context.enter(id)
        try {
            val entry = readEntry(offset, id, context, verifyCrc = true)
            val span = nextOffset(offset) - offset
            return when (entry.typeCode) {
                TYPE_COMMIT, TYPE_TREE, TYPE_BLOB, TYPE_TAG -> {
                    val type = ObjectType.fromCode(entry.typeCode)
                    verifyObjectHash(id, type, entry.payload, offset)
                    InfoResolution(
                        PackEntryInfo(
                            id = id,
                            type = type,
                            size = entry.payload.size.toLong(),
                            compressedSize = span,
                            offset = offset,
                            deltaDepth = 0,
                            baseId = null
                        ),
                        entry.payload
                    )
                }
                TYPE_OFS_DELTA -> {
                    val baseOffset = entry.baseOffset
                        ?: throw CorruptPackException(
                            "$packPath ofs-delta ${id.name()} has no base offset"
                        )
                    val base = descendDelta(context) {
                        resolveInfoAt(baseOffset, context)
                    }
                    deltaInfo(entry, id, base, span, context)
                }
                TYPE_REF_DELTA -> {
                    val baseId = entry.baseId
                        ?: throw CorruptPackException(
                            "$packPath ref-delta ${id.name()} has no base id"
                        )
                    val baseIndex = this.index.find(baseId)
                    if (baseIndex < 0) {
                        throw CorruptPackException(
                            "$packPath ref-delta base ${baseId.name()} is not present " +
                                "in the same pack"
                        )
                    }
                    val base = descendDelta(context) {
                        resolveInfoAt(this.index.offsetAt(baseIndex), context)
                    }
                    deltaInfo(entry, id, base, span, context)
                }
                else -> throw CorruptPackException(
                    "$packPath offset $offset has unsupported object type ${entry.typeCode}"
                )
            }
        } finally {
            context.exit(id)
        }
    }

    private fun deltaInfo(
        entry: ParsedEntry,
        expectedId: ObjectId,
        base: InfoResolution,
        entrySpan: Long,
        context: PackResolveContext
    ): InfoResolution {
        val resolved = applyDelta(
            entry,
            CachedObject(base.info.id, base.info.type, base.payload),
            expectedId,
            context
        )
        return InfoResolution(
            PackEntryInfo(
                id = expectedId,
                type = resolved.type,
                size = resolved.data.size.toLong(),
                compressedSize = entrySpan,
                offset = entry.offset,
                deltaDepth = base.info.deltaDepth + 1,
                baseId = base.info.id
            ),
            resolved.data
        )
    }

    private fun resolveAt(
        offset: Long,
        expectedId: ObjectId,
        externalBaseResolver: ((ObjectId) -> RawObject?)?,
        context: PackResolveContext,
        verifyCrc: Boolean
    ): RawObject {
        return resolveInternal(
            offset = offset,
            expectedId = expectedId,
            externalBaseResolver = externalBaseResolver,
            context = context,
            verifyCrc = verifyCrc
        ).value.toRawObject()
    }

    private fun resolveInternal(
        offset: Long,
        expectedId: ObjectId,
        externalBaseResolver: ((ObjectId) -> RawObject?)?,
        context: PackResolveContext,
        verifyCrc: Boolean
    ): Resolution {
        context.enter(expectedId)
        try {
            // A cached object may have been read without checking the index CRC,
            // so strict reads must bypass the cache and re-read the entry.
            if (!verifyCrc) {
                cache.get(offset)?.let { cached ->
                    if (cached.id != expectedId) {
                        throw CorruptPackException(
                            "$packPath offset $offset is cached as ${cached.id.name()}, " +
                                "but the index expects ${expectedId.name()}"
                        )
                    }
                    return Resolution(cached, cacheable = true)
                }
            }
            val entry = readEntry(offset, expectedId, context, verifyCrc)
            val resolution = when (entry.typeCode) {
                TYPE_COMMIT, TYPE_TREE, TYPE_BLOB, TYPE_TAG -> {
                    val type = ObjectType.fromCode(entry.typeCode)
                    verifyObjectHash(expectedId, type, entry.payload, offset)
                    Resolution(CachedObject(expectedId, type, entry.payload), cacheable = true)
                }
                TYPE_OFS_DELTA -> {
                    val base = descendDelta(context) {
                        resolveInternal(
                            offset = entry.baseOffset!!,
                            expectedId = entry.baseId!!,
                            externalBaseResolver = externalBaseResolver,
                            context = context,
                            verifyCrc = verifyCrc
                        )
                    }
                    Resolution(
                        applyDelta(entry, base.value, expectedId, context),
                        cacheable = base.cacheable
                    )
                }
                TYPE_REF_DELTA -> {
                    val baseId = entry.baseId!!
                    val base = resolveRefBase(
                        baseId = baseId,
                        externalBaseResolver = externalBaseResolver,
                        context = context,
                        verifyCrc = verifyCrc
                    )
                    Resolution(
                        applyDelta(entry, base.value, expectedId, context),
                        cacheable = base.cacheable
                    )
                }
                else -> throw CorruptPackException(
                    "$packPath offset $offset has unsupported object type ${entry.typeCode}"
                )
            }
            if (resolution.cacheable && !verifyCrc) cache.put(offset, resolution.value)
            return resolution
        } finally {
            context.exit(expectedId)
        }
    }

    private fun resolveRefBase(
        baseId: ObjectId,
        externalBaseResolver: ((ObjectId) -> RawObject?)?,
        context: PackResolveContext,
        verifyCrc: Boolean
    ): Resolution {
        val localIndex = index.find(baseId)
        if (localIndex >= 0) {
            return descendDelta(context) {
                resolveInternal(
                    offset = index.offsetAt(localIndex),
                    expectedId = baseId,
                    externalBaseResolver = externalBaseResolver,
                    context = context,
                    verifyCrc = verifyCrc
                )
            }
        }
        val external = try {
            descendDelta(context) {
                externalBaseResolver?.invoke(baseId)
            }
        } catch (_: NoSuchObjectException) {
            null
        }
        if (external == null) {
            throw CorruptPackException(
                "$packPath ref-delta base ${baseId.name()} is not present in this pack " +
                    "and could not be resolved externally"
            )
        }
        if (external.id != baseId) {
            throw CorruptPackException(
                "external ref-delta base returned ${external.id.name()}, " +
                    "expected ${baseId.name()}"
            )
        }
        // Results that depend on an external resolver are not cached: a later
        // caller may supply different loose/pack contents for the same base id.
        return Resolution(
            CachedObject(external.id, external.type, external.data),
            cacheable = false
        )
    }

    private fun applyDelta(
        entry: ParsedEntry,
        base: CachedObject,
        expectedId: ObjectId,
        context: PackResolveContext
    ): CachedObject {
        val payload = try {
            Delta.apply(base.data, entry.payload, maxObjectSizeBytes)
        } catch (exception: IllegalArgumentException) {
            throw CorruptPackException(
                "$packPath offset ${entry.offset} has an invalid delta against base " +
                    "${base.id.name()}: ${exception.message}",
                exception
            )
        }
        context.accountInflated(payload.size.toLong())
        verifyObjectHash(expectedId, base.type, payload, entry.offset)
        return CachedObject(expectedId, base.type, payload)
    }

    private fun verifyObjectHash(
        expectedId: ObjectId,
        type: ObjectType,
        payload: ByteArray,
        offset: Long
    ) {
        val header = "${type.label} ${payload.size}\u0000".encodeToByteArray()
        val actual = ObjectId(Sha1.digest(header, payload))
        if (actual != expectedId) {
            throw CorruptPackException(
                "$packPath offset $offset contains an object that hashes to " +
                    "${actual.name()}, but the index says ${expectedId.name()}"
            )
        }
    }

    private fun readEntry(
        offset: Long,
        expectedId: ObjectId,
        context: PackResolveContext,
        verifyCrc: Boolean
    ): ParsedEntry {
        val indexPosition = offsetToIndex[offset]
            ?: throw CorruptPackException(
                "$packPath offset $offset is not an object boundary in $indexPath"
            )
        val end = nextOffset(offset)
        val entryLength = end - offset
        if (entryLength <= 0L) {
            throw CorruptPackException(
                "$packPath offset $offset has non-positive length $entryLength"
            )
        }
        if (entryLength > maxEntryBytes) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset is $entryLength " +
                    "bytes, exceeding the limit of $maxEntryBytes bytes"
            )
        }
        val bytes = try {
            store.readRange(packPath, offset, entryLength.toInt())
        } catch (exception: NoSuchFileException) {
            throw CorruptPackException("$packPath disappeared while reading $expectedId", exception)
        } catch (exception: Exception) {
            throw CorruptPackException(
                "$packPath could not read entry for ${expectedId.name()} at offset $offset: " +
                    "${exception.message}",
                exception
            )
        }
        if (verifyCrc && index.version >= 2) {
            val crc = Crc32.crc32(bytes)
            val expectedCrc = index.crcAt(indexPosition)
            if (crc != expectedCrc) {
                throw CorruptPackException(
                    "$packPath entry ${expectedId.name()} at offset $offset has CRC-32 " +
                        "0x${crc.toUInt().toString(16)}, but $indexPath says " +
                        "0x${expectedCrc.toUInt().toString(16)}"
                )
            }
        }
        return parseEntry(offset, expectedId, bytes).also { entry ->
            context.accountInflated(entry.payload.size.toLong())
        }
    }

    private fun parseEntry(offset: Long, expectedId: ObjectId, bytes: ByteArray): ParsedEntry {
        if (bytes.isEmpty()) {
            throw CorruptPackException("$packPath offset $offset has an empty entry")
        }
        var cursor = 0
        var byte = bytes[cursor++].toInt() and 0xFF
        val typeCode = (byte ushr 4) and 0x07
        if (typeCode == 0 || typeCode == 5 || typeCode > TYPE_REF_DELTA) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset has " +
                    "unsupported object type $typeCode"
            )
        }
        var declaredSize = (byte and 0x0F).toLong()
        var shift = 4
        while (byte and 0x80 != 0) {
            if (cursor >= bytes.size) {
                throw CorruptPackException(
                    "$packPath entry ${expectedId.name()} at offset $offset has a " +
                        "truncated object header"
                )
            }
            byte = bytes[cursor++].toInt() and 0xFF
            val chunk = (byte and 0x7F).toLong()
            if (shift >= 63) {
                if (chunk != 0L) {
                    throw CorruptPackException(
                        "$packPath entry ${expectedId.name()} at offset $offset has an " +
                            "object size that overflows 64 bits"
                    )
                }
            } else {
                if (chunk > (Long.MAX_VALUE ushr shift)) {
                    throw CorruptPackException(
                        "$packPath entry ${expectedId.name()} at offset $offset has an " +
                            "object size that overflows 64 bits"
                    )
                }
                declaredSize = declaredSize or (chunk shl shift)
            }
            shift += 7
            if (shift > 70) {
                throw CorruptPackException(
                    "$packPath entry ${expectedId.name()} at offset $offset has an " +
                        "overlong object header"
                )
            }
        }
        // For a delta entry the header's size is the length of the delta
        // instruction stream, not the size of the resolved object. Git accepts
        // streams that are slightly larger than the result because of insert
        // opcode framing, so the object-size limit applies to the result after
        // Delta.apply instead. The stream itself is bounded by maxEntryBytes.
        val isDelta = typeCode == TYPE_OFS_DELTA || typeCode == TYPE_REF_DELTA
        if (!isDelta && declaredSize > maxObjectSizeBytes.toLong()) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset declares " +
                    "$declaredSize bytes, exceeding the limit of $maxObjectSizeBytes"
            )
        }
        if (isDelta && declaredSize > maxEntryBytes) {
            throw CorruptPackException(
                "$packPath ${if (typeCode == TYPE_OFS_DELTA) "ofs-delta" else "ref-delta"} " +
                    "${expectedId.name()} at offset $offset declares a $declaredSize-byte " +
                    "delta stream, exceeding the limit of $maxEntryBytes bytes"
            )
        }

        var baseOffset: Long? = null
        var baseId: ObjectId? = null
        when (typeCode) {
            TYPE_OFS_DELTA -> {
                if (cursor >= bytes.size) {
                    throw CorruptPackException(
                        "$packPath ofs-delta ${expectedId.name()} at offset $offset is missing " +
                            "its base offset"
                    )
                }
                byte = bytes[cursor++].toInt() and 0xFF
                var distance = (byte and 0x7F).toLong()
                var distanceShift = 7
                while (byte and 0x80 != 0) {
                    if (cursor >= bytes.size) {
                        throw CorruptPackException(
                            "$packPath ofs-delta ${expectedId.name()} at offset $offset has a " +
                                "truncated base offset"
                        )
                    }
                    byte = bytes[cursor++].toInt() and 0xFF
                    val chunk = (byte and 0x7F).toLong()
                    if (distanceShift >= 63) {
                        throw CorruptPackException(
                            "$packPath ofs-delta ${expectedId.name()} at offset $offset has a " +
                                "base offset that overflows 64 bits"
                        )
                    }
                    if (distance > (Long.MAX_VALUE ushr 7) - 1L) {
                        throw CorruptPackException(
                            "$packPath ofs-delta ${expectedId.name()} at offset $offset has a " +
                                "base offset that overflows 64 bits"
                        )
                    }
                    distance = ((distance + 1L) shl 7) or chunk
                    distanceShift += 7
                }
                if (distance <= 0L) {
                    throw CorruptPackException(
                        "$packPath ofs-delta ${expectedId.name()} at offset $offset has a " +
                            "non-positive base distance"
                    )
                }
                if (distance > offset - PACK_HEADER_BYTES) {
                    throw CorruptPackException(
                        "$packPath ofs-delta ${expectedId.name()} at offset $offset points " +
                            "$distance bytes backwards, before the pack data"
                    )
                }
                val resolvedBase = offset - distance
                val baseIndex = offsetToIndex[resolvedBase]
                    ?: throw CorruptPackException(
                        "$packPath ofs-delta ${expectedId.name()} at offset $offset points to " +
                            "$resolvedBase, which is not an object boundary"
                    )
                baseOffset = resolvedBase
                baseId = index.objectIdAt(baseIndex)
            }
            TYPE_REF_DELTA -> {
                if (cursor + ObjectId.RAW_BYTES > bytes.size) {
                    throw CorruptPackException(
                        "$packPath ref-delta ${expectedId.name()} at offset $offset has a " +
                            "truncated base id"
                    )
                }
                baseId = ObjectId(bytes.copyOfRange(cursor, cursor + ObjectId.RAW_BYTES))
                cursor += ObjectId.RAW_BYTES
            }
        }

        if (cursor >= bytes.size) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset has no zlib body"
            )
        }
        val bodyLength = bytes.size - cursor
        val inflateLimit = if (isDelta) maxEntryBytes.toInt() else maxObjectSizeBytes
        val inflated = try {
            Zlib.inflate(bytes, cursor, bodyLength, inflateLimit)
        } catch (exception: ObjectTooLargeException) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset inflates beyond " +
                    "the limit of $inflateLimit bytes",
                exception
            )
        } catch (exception: Exception) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset has an invalid " +
                    "zlib body: ${exception.message}",
                exception
            )
        }
        if (inflated.bytesConsumed != bodyLength) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset has " +
                    "${bodyLength - inflated.bytesConsumed} trailing byte(s) after its zlib stream"
            )
        }
        if (inflated.data.size.toLong() != declaredSize) {
            throw CorruptPackException(
                "$packPath entry ${expectedId.name()} at offset $offset declares " +
                    "$declaredSize bytes but inflates to ${inflated.data.size}"
            )
        }
        return ParsedEntry(
            offset = offset,
            typeCode = typeCode,
            declaredSize = declaredSize,
            payload = inflated.data,
            baseOffset = baseOffset,
            baseId = baseId
        )
    }

    private fun nextOffset(offset: Long): Long {
        var low = 0
        var high = sortedOffsets.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (sortedOffsets[middle] <= offset) low = middle + 1 else high = middle
        }
        return if (low >= sortedOffsets.size) packEnd else sortedOffsets[low]
    }

    private fun newResolveContext(): PackResolveContext =
        PackResolveContext(maxDeltaDepth, maxCumulativeDeltaBytes)

    private inline fun <T> descendDelta(
        context: PackResolveContext,
        block: () -> T
    ): T {
        context.descendDelta()
        try {
            return block()
        } finally {
            context.ascendDelta()
        }
    }

    private class ParsedEntry(
        val offset: Long,
        val typeCode: Int,
        val declaredSize: Long,
        val payload: ByteArray,
        val baseOffset: Long?,
        val baseId: ObjectId?
    )

    private class CachedObject(
        val id: ObjectId,
        val type: ObjectType,
        val data: ByteArray
    ) {
        fun toRawObject(): RawObject = RawObject(id, type, data)
    }

    /** Resolved metadata plus the payload needed to resolve dependent deltas. */
    private class InfoResolution(
        val info: PackEntryInfo,
        val payload: ByteArray
    )

    private class Resolution(
        val value: CachedObject,
        /** True when every delta base was resolved from this pack and may be cached. */
        val cacheable: Boolean
    )

    private class ResolvedCache(
        private val maxEntries: Int,
        private val maxBytes: Long
    ) {
        private val lock = Any()
        private val entries = LinkedHashMap<Long, CachedObject>()
        private var bytes = 0L

        fun get(offset: Long): CachedObject? = withFileStoreLock(lock) {
            val value = entries.remove(offset) ?: return@withFileStoreLock null
            entries[offset] = value
            value
        }

        fun put(offset: Long, value: CachedObject) {
            if (value.data.size.toLong() > maxBytes) return
            withFileStoreLock(lock) {
                entries.remove(offset)?.let { bytes -= it.data.size }
                entries[offset] = value
                bytes += value.data.size
                while (entries.size > maxEntries || bytes > maxBytes) {
                    val eldest = entries.keys.firstOrNull() ?: break
                    val removed = entries.remove(eldest) ?: break
                    bytes -= removed.data.size
                }
            }
        }
    }

    companion object {
        private const val PACK_HEADER_BYTES: Int = 12
        private const val TRAILER_BYTES: Int = 20
        private const val TYPE_COMMIT = 1
        private const val TYPE_TREE = 2
        private const val TYPE_BLOB = 3
        private const val TYPE_TAG = 4
        private const val TYPE_OFS_DELTA = 6
        private const val TYPE_REF_DELTA = 7
        private const val CACHE_MAX_ENTRIES = 64
        private const val CACHE_MAX_BYTES = 32L * 1024 * 1024
        private const val CHECKSUM_CHUNK_BYTES = 64 * 1024
        private const val MAX_STORAGE_HEADER_BYTES = 64

        /**
         * Default upper bound for delta-chain depth, including cross-pack bases.
         *
         * Git can produce chains up to its own limit of 4095, so the reader
         * accepts that whole range by default. The cumulative inflation budget
         * still bounds the work performed for one resolution.
         */
        const val DEFAULT_MAX_DELTA_DEPTH: Int = 4095

        /** Default cumulative inflation budget for one object resolution (1 GiB). */
        const val DEFAULT_MAX_CUMULATIVE_DELTA_BYTES: Long = 1L shl 30

        /** Default upper bound for reading an `.idx` file (1 GiB). */
        const val DEFAULT_MAX_INDEX_SIZE_BYTES: Long = 1L shl 30

        /**
         * Opens the pack index at [indexPath] and its matching `.pack`.
         *
         * The pack header count and version are checked against the index, and
         * the complete pack is hashed in bounded chunks to verify the trailer.
         *
         * @throws CorruptPackException for malformed or inconsistent files.
         * @throws UnsupportedPackException for unsupported pack or index versions.
         */
        fun open(
            store: FileStore,
            indexPath: String,
            maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
            maxIndexSizeBytes: Long = DEFAULT_MAX_INDEX_SIZE_BYTES,
            maxDeltaDepth: Int = DEFAULT_MAX_DELTA_DEPTH,
            maxCumulativeDeltaBytes: Long = DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
        ): PackFile {
            require(maxObjectSizeBytes > 0) {
                "maxObjectSizeBytes must be positive, was $maxObjectSizeBytes"
            }
            require(maxIndexSizeBytes >= 0) {
                "maxIndexSizeBytes must not be negative: $maxIndexSizeBytes"
            }
            require(maxDeltaDepth >= 0) {
                "maxDeltaDepth must not be negative: $maxDeltaDepth"
            }
            require(maxCumulativeDeltaBytes >= 0) {
                "maxCumulativeDeltaBytes must not be negative: $maxCumulativeDeltaBytes"
            }
            require(indexPath.endsWith(".idx")) { "pack index path must end with .idx: $indexPath" }
            val packPath = indexPath.removeSuffix(".idx") + ".pack"
            if (!store.isFile(indexPath)) {
                throw NoSuchFileException(indexPath)
            }
            if (!store.isFile(packPath)) {
                throw NoSuchFileException(packPath)
            }
            val indexBytes = try {
                store.readLimited(indexPath, maxIndexSizeBytes)
            } catch (exception: NoSuchFileException) {
                throw exception
            } catch (exception: Exception) {
                throw CorruptPackException(
                    "cannot read pack index $indexPath: ${exception.message}",
                    exception
                )
            }
            val index = PackIndex.parse(indexBytes)
            val packSize = store.size(packPath)
            if (packSize < PACK_HEADER_BYTES + TRAILER_BYTES) {
                throw CorruptPackException(
                    "pack file $packPath is truncated: $packSize bytes"
                )
            }
            val header = store.readRange(packPath, 0, PACK_HEADER_BYTES)
            if (header[0] != 'P'.code.toByte() ||
                header[1] != 'A'.code.toByte() ||
                header[2] != 'C'.code.toByte() ||
                header[3] != 'K'.code.toByte()
            ) {
                throw CorruptPackException("pack file $packPath does not start with PACK")
            }
            val version = readU32(header, 4, packPath)
            if (version != 2L && version != 3L) {
                throw UnsupportedPackException(
                    "unsupported pack version $version in $packPath (only 2 and 3 are supported)"
                )
            }
            val headerCount = readU32(header, 8, packPath)
            if (headerCount != index.objectCount.toLong()) {
                throw CorruptPackException(
                    "pack file $packPath contains $headerCount objects, but $indexPath " +
                        "indexes ${index.objectCount}"
                )
            }
            verifyPackChecksum(store, packPath, packSize, index.packChecksum)

            // Bound the compressed entry size. zlib's worst fixed-Huffman
            // expansion is about 12.5% for incompressible data, and delta
            // instruction streams add a little framing on top of their result.
            // A 25% margin keeps legitimate entries readable without allowing an
            // unbounded allocation. The read API takes an Int length, so the
            // bound must stay within that range.
            val maxEntryBytes = minOf(
                Int.MAX_VALUE.toLong(),
                maxObjectSizeBytes.toLong() +
                    maxOf(64L * 1024, maxObjectSizeBytes.toLong() / 4)
            )
            return PackFile(
                store = store,
                packPath = packPath,
                indexPath = indexPath,
                index = index,
                packSize = packSize,
                maxObjectSizeBytes = maxObjectSizeBytes,
                maxEntryBytes = maxEntryBytes,
                maxDeltaDepth = maxDeltaDepth,
                maxCumulativeDeltaBytes = maxCumulativeDeltaBytes
            )
        }

        private fun verifyPackChecksum(
            store: FileStore,
            packPath: String,
            packSize: Long,
            expected: ObjectId
        ) {
            val dataEnd = packSize - TRAILER_BYTES
            val digest = Sha1Digest()
            val buffer = ByteArray(CHECKSUM_CHUNK_BYTES)
            var position = 0L
            while (position < dataEnd) {
                val length = minOf(buffer.size.toLong(), dataEnd - position).toInt()
                val chunk = try {
                    store.readRange(packPath, position, length)
                } catch (exception: NoSuchFileException) {
                    throw CorruptPackException(
                        "$packPath disappeared while verifying its checksum",
                        exception
                    )
                }
                digest.update(chunk)
                position += length
            }
            val computed = ObjectId(digest.digest())
            val trailer = try {
                store.readRange(packPath, dataEnd, TRAILER_BYTES)
            } catch (exception: NoSuchFileException) {
                throw CorruptPackException(
                    "$packPath disappeared while reading its trailer",
                    exception
                )
            } catch (exception: Exception) {
                throw CorruptPackException(
                    "$packPath has an unreadable trailer: ${exception.message}",
                    exception
                )
            }
            val stored = ObjectId(trailer)
            if (stored != computed) {
                throw CorruptPackException(
                    "pack file $packPath trailer checksum mismatch: trailer " +
                        "${stored.name()}, computed ${computed.name()}"
                )
            }
            if (stored != expected) {
                throw CorruptPackException(
                    "pack file $packPath checksum ${stored.name()} does not match " +
                        "the index pack checksum ${expected.name()}"
                )
            }
        }

        private fun readU32(data: ByteArray, offset: Int, path: String): Long {
            if (offset < 0 || offset + 4 > data.size) {
                throw CorruptPackException("pack file $path is truncated at byte $offset")
            }
            return ((data[offset].toLong() and 0xFF) shl 24) or
                ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or
                (data[offset + 3].toLong() and 0xFF)
        }

        private const val DEFAULT_MAX_OBJECT_SIZE_BYTES = 256 * 1024 * 1024
    }
}
