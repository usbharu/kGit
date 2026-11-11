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
 * Ref-delta bases may live in a loose object or in another pack. One
 * [PackResolveContext] is created per top-level read and carried through every
 * participating pack, so the delta depth limit, cumulative inflation budget,
 * and active-id cycle detection all apply across pack boundaries.
 *
 * Refreshes are serialized: a thread that is still loading pack indexes cannot
 * publish an older directory snapshot after a newer refresh has completed.
 */
class PackRegistry(
    private val gitDir: FileStore,
    private val maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
    private val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    private val maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
    private val maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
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
        require(maxCumulativeDeltaBytes >= 0) {
            "maxCumulativeDeltaBytes must not be negative: $maxCumulativeDeltaBytes"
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
     * @throws CorruptPackException for malformed packs, checksum failures,
     * unresolvable delta bases, cycles, an exceeded depth limit, or an exceeded
     * cumulative inflation budget.
     */
    fun readRaw(id: ObjectId, looseResolver: (ObjectId) -> RawObject?): RawObject {
        refreshIfNeeded()
        val context = PackResolveContext(maxDeltaDepth, maxCumulativeDeltaBytes)
        return resolve(id, looseResolver, context)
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
        context: PackResolveContext
    ): RawObject {
        for (pack in currentPacks()) {
            if (!pack.has(id)) continue
            return pack.readRaw(id, context) { baseId ->
                resolveBase(baseId, looseResolver, context)
            }
        }
        return looseResolver(id) ?: throw NoSuchObjectException(id)
    }

    private fun resolveBase(
        id: ObjectId,
        looseResolver: (ObjectId) -> RawObject?,
        context: PackResolveContext
    ): RawObject? = try {
        resolve(id, looseResolver, context)
    } catch (_: NoSuchObjectException) {
        null
    }

    private fun refreshIfNeeded() {
        val observed = readStamps()
        if (withFileStoreLock(stateLock) { observed == snapshot }) return

        // Hold the state lock for the complete scan-and-load cycle. Two
        // concurrent refreshes can therefore never publish snapshots out of
        // order. The directory is re-listed while holding the lock so a pack
        // added by another thread between the first listing and the lock is not
        // missed. A short retry loop handles a pack that changes while loading.
        withFileStoreLock(stateLock) {
            var attempt = 0
            while (attempt < REFRESH_ATTEMPTS) {
                val stamps = readStamps()
                if (stamps == snapshot) return@withFileStoreLock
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
                                maxDeltaDepth = maxDeltaDepth,
                                maxCumulativeDeltaBytes = maxCumulativeDeltaBytes
                            )
                        )
                    } catch (exception: NoSuchFileException) {
                        // A concurrent repack removed the pair between listing
                        // and opening. Retry the listing instead of publishing a
                        // snapshot that points at missing files.
                        complete = false
                        break
                    }
                }
                if (complete) {
                    snapshot = stamps
                    packs = loaded
                    return@withFileStoreLock
                }
                attempt++
            }
            // The directory kept changing. Publish an empty snapshot so the next
            // operation rescans instead of using an unverifiable one.
            snapshot = emptyList()
            packs = emptyList()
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
        private const val REFRESH_ATTEMPTS = 3
        private const val DEFAULT_MAX_OBJECT_SIZE_BYTES = 256 * 1024 * 1024
    }
}
