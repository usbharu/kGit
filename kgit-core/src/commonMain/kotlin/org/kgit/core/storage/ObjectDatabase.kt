package org.kgit.core.storage

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.ObjectTooLargeException
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.GitObject
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.pack.PackFile
import org.kgit.core.pack.PackRegistry
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib

/**
 * A Git object database backed by loose objects under
 * `<gitDir>/objects/xx/yyyy...` and pack files under `<gitDir>/objects/pack`.
 *
 * Reads verify the zlib stream, the header type and size, and re-hash the exact
 * stored bytes, so corruption is reported rather than silently accepted. Loose
 * objects take precedence; packed objects are read through [packRegistry].
 * Writes are always loose, compressed with the pure-Kotlin zlib implementation
 * and delegated to [FileStore.write], which is atomic where the platform
 * supports it.
 */
class ObjectDatabase(
    private val gitDir: FileStore,
    /** Largest object payload this database is willing to decompress. */
    val maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
    /** Largest pack index file this database is willing to read. */
    val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    /** Maximum delta links, including bases in another pack. */
    val maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
    /** Cumulative inflated-byte budget for one cross-pack object resolution. */
    val maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
) : ObjectReader, ObjectInserter {
    init {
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
    }

    /** Reader for `.pack`/`.idx` pairs under `<gitDir>/objects/pack`. */
    val packRegistry: PackRegistry = PackRegistry(
        gitDir = gitDir,
        maxObjectSizeBytes = maxObjectSizeBytes,
        maxIndexSizeBytes = maxIndexSizeBytes,
        maxDeltaDepth = maxDeltaDepth,
        maxCumulativeDeltaBytes = maxCumulativeDeltaBytes
    )

    // A zlib stream can exceed its payload even with the stored-block fallback:
    // every 64 KiB block costs a five-byte header, plus the two-byte zlib header
    // and four-byte Adler-32 trailer. Keep the historical 64 KiB slack as well so
    // streams produced by other zlib implementations remain readable.
    private val maxCompressedSizeBytes: Long = maxOf(
        maxObjectSizeBytes.toLong() +
            maxOf(64L * 1024, maxObjectSizeBytes.toLong() / 1000),
        Zlib.maxDeflatedSize(maxObjectSizeBytes.toLong() + MAX_HEADER_BYTES)
    )

    override fun has(id: ObjectId): Boolean =
        gitDir.isFile(pathOf(id)) || packRegistry.has(id)

    override fun readRaw(id: ObjectId): RawObject {
        readLooseRawOrNull(id)?.let { return it }
        return packRegistry.readRaw(id) { baseId -> readLooseRawOrNull(baseId) }
    }

    /**
     * Returns the loose object [id], or `null` when no loose file exists.
     *
     * This is also the loose-object resolver for ref-delta bases in packs. It
     * deliberately does not consult packs so the pack registry remains the only
     * place that coordinates cross-pack resolution and cycle detection.
     */
    private fun readLooseRawOrNull(id: ObjectId): RawObject? {
        if (!gitDir.isFile(pathOf(id))) return null
        return readLooseRaw(id)
    }

    private fun readLooseRaw(id: ObjectId): RawObject {
        val path = pathOf(id)
        if (!gitDir.isFile(path)) throw NoSuchObjectException(id)

        // readLimited opens the file once and stops at the bound, so a file that
        // grows between a stat and a read cannot force a larger allocation.
        val compressed = try {
            gitDir.readLimited(path, maxCompressedSizeBytes)
        } catch (exception: NoSuchFileException) {
            throw NoSuchObjectException(id)
        } catch (exception: FileTooLargeException) {
            throw CorruptObjectException(
                "object ${id.name()} is too large: ${exception.size} compressed bytes " +
                    "(limit $maxCompressedSizeBytes)",
                exception
            )
        }

        val maxInflatedSize = if (maxObjectSizeBytes > Int.MAX_VALUE - MAX_HEADER_BYTES) {
            Int.MAX_VALUE
        } else {
            maxObjectSizeBytes + MAX_HEADER_BYTES
        }
        val inflated = try {
            Zlib.inflate(compressed, 0, compressed.size, maxInflatedSize)
        } catch (exception: Exception) {
            throw CorruptObjectException(
                "object ${id.name()} has an invalid or oversized zlib stream: ${exception.message}",
                exception
            )
        }
        if (inflated.bytesConsumed != compressed.size) {
            throw CorruptObjectException(
                "object ${id.name()} has ${compressed.size - inflated.bytesConsumed} " +
                    "trailing byte(s) after its zlib stream"
            )
        }
        val data = inflated.data

        // The header is `<type> <size>\0`; bound the scan so a declaration like
        // a multi-gigabyte size cannot make us allocate based on its text.
        val headerScanLimit = minOf(data.size, MAX_HEADER_BYTES)
        var nul = -1
        var index = 0
        while (index < headerScanLimit) {
            if (data[index].toInt() == 0) {
                nul = index
                break
            }
            index++
        }
        if (nul <= 0) {
            throw CorruptObjectException(
                "object ${id.name()} has no valid header terminator within $MAX_HEADER_BYTES bytes"
            )
        }
        val headerBytes = data.copyOfRange(0, nul)
        val header = try {
            headerBytes.decodeToString(throwOnInvalidSequence = true)
        } catch (exception: Exception) {
            throw CorruptObjectException("object ${id.name()} has a non-UTF-8 header", exception)
        }

        val space = header.indexOf(' ')
        if (space <= 0 || header.indexOf(' ', space + 1) >= 0) {
            throw CorruptObjectException("object ${id.name()} has a malformed header: $header")
        }
        val typeText = header.substring(0, space)
        val sizeText = header.substring(space + 1)
        val type = try {
            ObjectType.fromString(typeText)
        } catch (exception: IllegalArgumentException) {
            throw CorruptObjectException(
                "object ${id.name()} has unknown type '$typeText'",
                exception
            )
        }
        if (sizeText.isEmpty() || sizeText.any { it !in '0'..'9' }) {
            throw CorruptObjectException("object ${id.name()} has an invalid size: '$sizeText'")
        }
        if (sizeText.length > 1 && sizeText[0] == '0') {
            throw CorruptObjectException("object ${id.name()} has a non-canonical size: '$sizeText'")
        }
        val declaredSize = sizeText.toLongOrNull()
            ?: throw CorruptObjectException("object ${id.name()} has an invalid size: '$sizeText'")
        if (declaredSize > maxObjectSizeBytes) {
            throw CorruptObjectException(
                "object ${id.name()} declares $declaredSize bytes, exceeding the limit of " +
                    "$maxObjectSizeBytes"
            )
        }

        val payload = data.copyOfRange(nul + 1, data.size)
        if (declaredSize != payload.size.toLong()) {
            throw CorruptObjectException(
                "object ${id.name()} declares $declaredSize bytes but contains ${payload.size}"
            )
        }

        val actualId = ObjectId(Sha1.digest(data.copyOfRange(0, nul + 1), payload))
        if (actualId != id) {
            throw CorruptObjectException(
                "object ${id.name()} hashes to ${actualId.name()} (corrupt object)"
            )
        }
        return RawObject(id, type, payload)
    }

    override fun read(id: ObjectId): GitObject {
        val raw = readRaw(id)
        return try {
            GitObjectCodec.decode(raw.type, raw.data)
        } catch (exception: IllegalArgumentException) {
            throw CorruptObjectException(
                "object ${id.name()} has a malformed ${raw.type.label} payload: ${exception.message}",
                exception
            )
        }
    }

    override fun insert(obj: GitObject): ObjectId = insert(obj.type, obj.encode())

    override fun insert(type: ObjectType, data: ByteArray): ObjectId {
        if (data.size > maxObjectSizeBytes) {
            throw ObjectTooLargeException(
                maxObjectSizeBytes,
                "object size ${data.size} bytes exceeds the maximum of " +
                    "$maxObjectSizeBytes bytes"
            )
        }
        val header = "${type.label} ${data.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, data))
        // A damaged pack must not block writes. If the object cannot be found
        // in readable storage, writing a loose copy is always safe: Git permits
        // the same object in several storage locations.
        val alreadyStored = try {
            has(id)
        } catch (_: CorruptPackException) {
            false
        }
        if (!alreadyStored) {
            val compressed = Zlib.deflate(header + data)
            gitDir.write(pathOf(id), compressed)
        }
        return id
    }

    override fun flush() {
        // Loose objects are written synchronously by insert().
    }

    override fun resolveAbbrev(prefix: String): List<ObjectId> {
        require(prefix.length in 4..ObjectId.HEX_CHARS) {
            "object id prefix must be 4..${ObjectId.HEX_CHARS} characters, was ${prefix.length}"
        }
        require(prefix.all { isHexChar(it) }) { "invalid object id prefix: $prefix" }

        val lower = prefix.lowercase()
        if (lower.length == ObjectId.HEX_CHARS) {
            val id = ObjectId.fromString(lower)
            return if (gitDir.isFile(pathOf(id)) || packRegistry.has(id)) {
                listOf(id)
            } else {
                emptyList()
            }
        }

        val matches = linkedSetOf<String>()
        val directory = "objects/${lower.substring(0, 2)}"
        if (gitDir.isDirectory(directory)) {
            val rest = lower.substring(2)
            for (info in gitDir.list(directory)) {
                if (info.isDirectory) continue
                val name = info.name
                if (name.length != ObjectId.HEX_CHARS - 2) continue
                if (!name.all { isHexChar(it) }) continue
                if (!name.lowercase().startsWith(rest)) continue
                matches.add(lower.substring(0, 2) + name.lowercase())
            }
        }
        for (id in packRegistry.resolveAbbrev(lower)) {
            matches.add(id.name())
        }
        return matches.map { ObjectId.fromString(it) }.sortedBy { it.name() }
    }

    private fun pathOf(id: ObjectId): String {
        val name = id.name()
        return "objects/${name.substring(0, 2)}/${name.substring(2)}"
    }

    private fun isHexChar(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    companion object {
        /** 256 MiB: large enough for ordinary history, small enough to bound memory. */
        const val DEFAULT_MAX_OBJECT_SIZE_BYTES: Int = 256 * 1024 * 1024

        private const val MAX_HEADER_BYTES: Int = 64
    }
}
