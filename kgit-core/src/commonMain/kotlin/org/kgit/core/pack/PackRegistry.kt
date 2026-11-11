package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.withFileStoreLock
import org.kgit.core.storage.RawObject

/**
 * Lazy access to every pack file under `<gitDir>/objects/pack`.
 *
 * Packs are discovered by pairing `pack-*.idx` files with the `.pack` file of
 * the same basename. Reverse indexes (`.rev`), `.keep` markers and
 * `multi-pack-index` are ignored; they do not change how objects are read.
 * The directory is re-listed on every operation and indexes are reopened only
 * when a file's size or modification time changes, so a pack created after the
 * repository was opened is picked up on the next read.
 *
 * Ref-delta bases may live in a loose object or in another pack. Resolutions
 * carry an active-id set across packs so a malformed cross-pack delta cycle is
 * reported instead of recursing forever.
 */
class PackRegistry(
    private val gitDir: FileStore,
    private val maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
    private val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    private val maxDeltaDepth: Int = 50
) {
    private val stateLock = Any()
    private var snapshot: List<PackStamp> = emptyList()
    private var packs: List<PackFile> = emptyList()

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
    }

    /** Returns true when any loaded pack index contains [id]. */
    fun has(id: ObjectId): Boolean {
        refreshIfNeeded()
        return currentPacks().any { it.has(id) }
    }

    /**
     * Reads [id] from a pack, resolving ref-delta bases through [looseResolver]
     * (loose objects) or another pack when necessary.
     *
     * @throws NoSuchObjectException when neither a pack nor [looseResolver] can
     * provide the object.
     * @throws CorruptPackException for malformed packs, checksum failures or
     * unresolvable delta bases.
     */
    fun readRaw(id: ObjectId, looseResolver: (ObjectId) -> RawObject?): RawObject {
        refreshIfNeeded()
        return resolve(id, looseResolver, mutableSetOf())
    }

    /**
     * Returns every object id in any pack whose hexadecimal name starts with
     * [prefix], sorted across packs and without duplicates.
     */
    fun resolveAbbrev(prefix: String): List<ObjectId> {
        require(prefix.length in 1..ObjectId.HEX_CHARS) {
            "prefix must be 1..${ObjectId.HEX_CHARS} characters, was ${prefix.length}"
        }
        require(prefix.all { isHexChar(it) }) { "invalid object id prefix: $prefix" }
        refreshIfNeeded()
        val matches = linkedSetOf<String>()
        for (pack in currentPacks()) {
            for (id in pack.index.findPrefix(prefix)) {
                matches.add(id.name())
            }
        }
        return matches.map { ObjectId.fromString(it) }.sortedBy { it.name() }
    }

    /** Returns the number of currently discovered packs, refreshing first. */
    fun packCount(): Int {
        refreshIfNeeded()
        return currentPacks().size
    }

    /** Returns the pack file paths currently discovered, sorted by name. */
    fun packPaths(): List<String> {
        refreshIfNeeded()
        return currentPacks().map { it.packPath }
    }

    private fun resolve(
        id: ObjectId,
        looseResolver: (ObjectId) -> RawObject?,
        activeIds: MutableSet<ObjectId>
    ): RawObject {
        if (!activeIds.add(id)) {
            throw CorruptPackException(
                "cross-pack delta cycle detected while resolving ${id.name()}"
            )
        }
        try {
            for (pack in currentPacks()) {
                if (!pack.has(id)) continue
                return pack.readRaw(id) { baseId ->
                    resolveBase(baseId, looseResolver, activeIds)
                }
            }
            return looseResolver(id) ?: throw NoSuchObjectException(id)
        } finally {
            activeIds.remove(id)
        }
    }

    private fun resolveBase(
        id: ObjectId,
        looseResolver: (ObjectId) -> RawObject?,
        activeIds: MutableSet<ObjectId>
    ): RawObject? = try {
        resolve(id, looseResolver, activeIds)
    } catch (_: NoSuchObjectException) {
        null
    }

    private fun refreshIfNeeded() {
        val stamps = readStamps()
        if (withFileStoreLock(stateLock) { stamps == snapshot }) return

        val loaded = ArrayList<PackFile>(stamps.size)
        var complete = true
        for (stamp in stamps) {
            try {
                loaded.add(
                    PackFile.open(
                        store = gitDir,
                        indexPath = stamp.indexPath,
                        maxObjectSizeBytes = maxObjectSizeBytes,
                        maxIndexSizeBytes = maxIndexSizeBytes,
                        maxDeltaDepth = maxDeltaDepth
                    )
                )
            } catch (exception: NoSuchFileException) {
                // A concurrent repack removed the pair between listing and
                // opening. Leave it out and force a re-list on the next call.
                complete = false
            }
        }
        withFileStoreLock(stateLock) {
            snapshot = if (complete) stamps else emptyList()
            packs = loaded
        }
    }

    private fun readStamps(): List<PackStamp> {
        val directory = PACK_DIRECTORY
        if (!gitDir.isDirectory(directory)) return emptyList()
        val entries = try {
            gitDir.list(directory)
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        val byName = entries.associateBy { it.name }
        val stamps = ArrayList<PackStamp>()
        for (entry in entries) {
            if (entry.isDirectory) continue
            val name = entry.name
            if (!name.startsWith("pack-") || !name.endsWith(".idx")) continue
            if (name.endsWith(".rev") || name.endsWith(".keep")) continue
            val packName = name.removeSuffix(".idx") + ".pack"
            val pack = byName[packName] ?: continue
            if (pack.isDirectory) continue
            stamps.add(
                PackStamp(
                    indexPath = "$directory/$name",
                    indexSize = entry.size,
                    indexModified = entry.lastModified,
                    packName = packName,
                    packSize = pack.size,
                    packModified = pack.lastModified
                )
            )
        }
        stamps.sortBy { it.indexPath }
        return stamps
    }

    private fun currentPacks(): List<PackFile> =
        withFileStoreLock(stateLock) { packs }

    private data class PackStamp(
        val indexPath: String,
        val indexSize: Long,
        val indexModified: Long,
        val packName: String,
        val packSize: Long,
        val packModified: Long
    )

    private fun isHexChar(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    companion object {
        private const val PACK_DIRECTORY = "objects/pack"
        private const val DEFAULT_MAX_OBJECT_SIZE_BYTES = 256 * 1024 * 1024
    }
}
