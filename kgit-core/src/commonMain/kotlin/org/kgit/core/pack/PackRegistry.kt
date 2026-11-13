package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.UnsupportedPackException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.withFileStoreLock
import org.kgit.core.storage.ObjectDirectory
import org.kgit.core.storage.RawObject

/**
 * Diagnostic information for a pack/index pair that could not be opened.
 *
 * @property indexPath path of the unreadable index.
 * @property packPath path of the matching pack file.
 * @property message the failure reported by [PackFile.open].
 */
data class PackDiagnostic(
    val indexPath: String,
    val packPath: String,
    val message: String
)

/**
 * Lazy access to every pack file under `<gitDir>/objects/pack` and the `pack`
 * directories of any alternate object directories supplied by the caller.
 *
 * Any `<basename>.idx` paired with `<basename>.pack` is treated as a pack, so
 * packs copied under non-standard names are readable just as Git reads them.
 * Reverse indexes (`.rev`), `.keep` markers, bitmaps and `multi-pack-index` are
 * ignored; they do not change how objects are read.
 *
 * A damaged pack does not disable the repository. Each pack is opened and
 * verified independently during a refresh: readable packs are published in the
 * snapshot, while failures are retained as [diagnostics]. Object lookup uses the
 * readable packs and loose objects; an error is raised only when the requested
 * object is known to live in (or may live in) an unreadable pack. Callers that
 * need every pack to be valid, such as `verify-pack` or a future `fsck`, use
 * [strictPacks], which rethrows the first diagnostic.
 *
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
    /** Additional object directories whose `pack` subdirectories are readable. */
    private val alternateObjectDirectories: List<ObjectDirectory> = emptyList(),
    private val maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
    private val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    private val maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
    private val maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
) {
    private val sources: List<PackSource> = buildList {
        add(PackSource(gitDir, PACK_DIRECTORY, null))
        for (directory in alternateObjectDirectories) {
            add(
                PackSource(
                    store = directory.store,
                    directory = directory.resolve(PACK_NAME),
                    displayRoot = directory.hostPath
                )
            )
        }
    }

    private val stateLock = Any()
    private var snapshot: List<PackStamp> = emptyList()
    private var packs: List<PackFile> = emptyList()
    private var packDisplayPaths: List<String> = emptyList()
    private var brokenPacks: List<BrokenPack> = emptyList()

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

    /**
     * Returns true when any readable pack index contains [id].
     *
     * When [id] is absent from readable packs but its index is available in a
     * damaged pack, this throws [CorruptPackException] rather than incorrectly
     * reporting the object as missing. An unreadable pack index makes absence
     * unverifiable in the same way.
     */
    fun has(id: ObjectId): Boolean {
        refreshIfNeeded()
        val state = currentState()
        if (state.packs.any { it.has(id) }) return true
        if (state.broken.isEmpty()) return false
        state.broken.firstOrNull { it.contains(id) }?.let { throw it.missingObjectFailure(id) }
        state.broken.firstOrNull { it.index == null }?.let { throw it.unknownIndexFailure(id) }
        return false
    }

    /**
     * Reads [id] from a pack, resolving ref-delta bases through [looseResolver]
     * (loose objects) or another pack when necessary.
     *
     * Readable packs and loose objects are consulted first. A damaged pack is
     * only reported when [id] cannot be obtained from them.
     *
     * @throws NoSuchObjectException when neither a readable pack nor
     * [looseResolver] can provide the object and no damaged pack could contain
     * it.
     * @throws CorruptPackException when [id] is known to live in a damaged pack,
     * when a pack index is unreadable, or for malformed packs, checksum failures,
     * unresolvable delta bases, cycles, an exceeded depth limit, or an exceeded
     * cumulative inflation budget.
     */
    fun readRaw(id: ObjectId, looseResolver: (ObjectId) -> RawObject?): RawObject {
        refreshIfNeeded()
        val context = PackResolveContext(maxDeltaDepth, maxCumulativeDeltaBytes)
        return resolve(id, looseResolver, context)
    }

    /**
     * Returns every object id in any readable pack whose hexadecimal name starts
     * with [prefix], sorted across packs and without duplicates.
     *
     * Ids from indexes that could be parsed even though the matching pack failed
     * verification are included, so abbreviation does not hide a damaged pack
     * that owns an object.
     */
    fun resolveAbbrev(prefix: String): List<ObjectId> {
        require(prefix.length in 1..ObjectId.HEX_CHARS) {
            "prefix must be 1..${ObjectId.HEX_CHARS} characters, was ${prefix.length}"
        }
        require(prefix.all { isHexChar(it) }) { "invalid object id prefix: $prefix" }
        refreshIfNeeded()
        val state = currentState()
        val matches = linkedSetOf<String>()
        for (pack in state.packs) {
            for (id in pack.index.findPrefix(prefix)) {
                matches.add(id.name())
            }
        }
        for (broken in state.broken) {
            val index = broken.index ?: continue
            for (id in index.findPrefix(prefix)) {
                matches.add(id.name())
            }
        }
        return matches.map { ObjectId.fromString(it) }.sortedBy { it.name() }
    }

    /**
     * Returns every object id stored in a readable pack index, sorted and
     * without duplicates.
     *
     * Damaged packs are omitted, matching ordinary reads, which also cannot
     * serve their objects. The index order is already sorted within each pack;
     * this method merges the packs and sorts the combined result.
     */
    fun allObjectIds(): List<ObjectId> {
        refreshIfNeeded()
        val state = currentState()
        val ids = LinkedHashSet<ObjectId>()
        for (pack in state.packs) {
            for (position in 0 until pack.index.objectCount) {
                ids.add(pack.index.objectIdAt(position))
            }
        }
        return ids.sortedBy { it.name() }
    }

    /**
     * Returns on-disk metadata for [id] from the first readable pack containing
     * it, or `null` when no readable pack has the object.
     *
     * Only the pack entry header is read; the payload is not inflated.
     */
    fun objectStorage(id: ObjectId): PackObjectStorage? {
        refreshIfNeeded()
        for (pack in currentState().packs) {
            if (!pack.has(id)) continue
            return pack.objectStorage(id)
        }
        return null
    }

    /**
     * Returns the number of readable packs, refreshing first.
     *
     * Damaged packs are not counted; [diagnostics] reports them separately.
     * Callers that require every pack to be readable use [strictPacks].
     */
    fun packCount(): Int {
        refreshIfNeeded()
        return currentState().packs.size
    }

    /** Returns the readable pack file paths currently discovered, sorted by name. */
    fun packPaths(): List<String> {
        refreshIfNeeded()
        return currentState().packPaths
    }

    /** Returns diagnostics for every pack that failed to open during the last refresh. */
    fun diagnostics(): List<PackDiagnostic> {
        refreshIfNeeded()
        return currentState().broken.map {
            PackDiagnostic(
                indexPath = it.indexPath,
                packPath = it.packPath,
                message = it.message
            )
        }
    }

    /**
     * Returns every readable pack, or throws if any discovered pack is damaged.
     *
     * This is the strict counterpart to ordinary tolerant reads. `verify-pack`,
     * `gc` integrity checks, and a future `fsck` can use it when a repository is
     * expected to contain only valid packs.
     */
    fun strictPacks(): List<PackFile> {
        refreshIfNeeded()
        val state = currentState()
        state.broken.firstOrNull()?.let { failure ->
            when (val cause = failure.cause) {
                is CorruptPackException -> throw cause
                is UnsupportedPackException -> throw cause
                else -> throw CorruptPackException(
                    "pack ${failure.indexPath} failed verification: ${failure.message}",
                    cause
                )
            }
        }
        return state.packs
    }

    private fun resolve(
        id: ObjectId,
        looseResolver: (ObjectId) -> RawObject?,
        context: PackResolveContext
    ): RawObject {
        val state = currentState()
        for (pack in state.packs) {
            if (!pack.has(id)) continue
            return pack.readRaw(id, context) { baseId ->
                resolveBase(baseId, looseResolver, context)
            }
        }
        looseResolver(id)?.let { return it }
        state.broken.firstOrNull { it.contains(id) }?.let { throw it.missingObjectFailure(id) }
        state.broken.firstOrNull { it.index == null }?.let { throw it.unknownIndexFailure(id) }
        throw NoSuchObjectException(id)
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
                val loadedPaths = ArrayList<String>(stamps.size)
                val failed = ArrayList<BrokenPack>()
                var complete = true
                for (stamp in stamps) {
                    try {
                        loaded.add(
                            PackFile.open(
                                store = stamp.source.store,
                                indexPath = stamp.relativeIndexPath,
                                maxObjectSizeBytes = maxObjectSizeBytes,
                                maxIndexSizeBytes = maxIndexSizeBytes,
                                maxDeltaDepth = maxDeltaDepth,
                                maxCumulativeDeltaBytes = maxCumulativeDeltaBytes
                            )
                        )
                        loadedPaths.add(stamp.packPath)
                    } catch (exception: NoSuchFileException) {
                        // A concurrent repack removed the pair between listing
                        // and opening. Retry the listing instead of publishing a
                        // snapshot that points at missing files.
                        complete = false
                        break
                    } catch (exception: Exception) {
                        // A single damaged pack must not make every object in
                        // the repository unreadable. Keep it as a diagnostic
                        // and continue with the packs that did open.
                        failed.add(
                            BrokenPack(
                                indexPath = stamp.indexPath,
                                packPath = stamp.packPath,
                                index = parseIndexForDiagnostics(
                                    stamp.source.store,
                                    stamp.relativeIndexPath
                                ),
                                message = exception.message
                                    ?: "pack verification failed: $exception",
                                cause = exception
                            )
                        )
                    }
                }
                if (complete) {
                    snapshot = stamps
                    packs = loaded
                    packDisplayPaths = loadedPaths
                    brokenPacks = failed
                    return@withFileStoreLock
                }
                attempt++
            }
            // The directory kept changing. Publish an empty snapshot so the next
            // operation rescans instead of using an unverifiable one.
            snapshot = emptyList()
            packs = emptyList()
            packDisplayPaths = emptyList()
            brokenPacks = emptyList()
        }
    }

    /**
     * Tries to retain the object-id table of a damaged pack so object lookup can
     * tell "not in this pack" from "this pack owns the object but cannot serve
     * it". Index parsing failures leave the table unavailable.
     */
    private fun parseIndexForDiagnostics(store: FileStore, indexPath: String): PackIndex? = try {
        PackIndex.parse(store.readLimited(indexPath, maxIndexSizeBytes))
    } catch (_: Exception) {
        null
    }

    private fun readStamps(): List<PackStamp> {
        val stamps = ArrayList<PackStamp>()
        for (source in sources) {
            val directory = source.directory
            if (!source.store.isDirectory(directory)) continue
            val entries = try {
                source.store.list(directory)
            } catch (_: NoSuchFileException) {
                continue
            }
            val byName = entries.associateBy { it.name }
            for (entry in entries) {
                if (entry.isDirectory) continue
                val name = entry.name
                if (!name.endsWith(".idx")) continue
                val base = name.removeSuffix(".idx")
                if (base.isEmpty()) continue
                val packName = "$base.pack"
                val pack = byName[packName] ?: continue
                if (pack.isDirectory) continue
                val relativeIndex = "$directory/$name"
                val relativePack = "$directory/$packName"
                stamps.add(
                    PackStamp(
                        source = source,
                        relativeIndexPath = relativeIndex,
                        indexPath = source.display(relativeIndex),
                        indexSize = entry.size,
                        indexModified = entry.lastModified,
                        packPath = source.display(relativePack),
                        packSize = pack.size,
                        packModified = pack.lastModified
                    )
                )
            }
        }
        stamps.sortBy { it.indexPath }
        return stamps
    }

    private fun currentState(): RegistryState =
        withFileStoreLock(stateLock) {
            RegistryState(packs, packDisplayPaths, brokenPacks)
        }

    private class RegistryState(
        val packs: List<PackFile>,
        val packPaths: List<String>,
        val broken: List<BrokenPack>
    )

    private class PackSource(
        val store: FileStore,
        val directory: String,
        val displayRoot: String?
    ) {
        fun display(relative: String): String {
            val root = displayRoot ?: return relative
            if (relative.isEmpty()) return root
            val separator = if (root.endsWith('/') || root.endsWith('\\')) "" else "/"
            return root + separator + relative
        }
    }

    private data class PackStamp(
        val source: PackSource,
        val relativeIndexPath: String,
        val indexPath: String,
        val indexSize: Long,
        val indexModified: Long,
        val packPath: String,
        val packSize: Long,
        val packModified: Long
    )

    private class BrokenPack(
        val indexPath: String,
        val packPath: String,
        val index: PackIndex?,
        val message: String,
        val cause: Exception?
    ) {
        fun contains(id: ObjectId): Boolean = index?.contains(id) == true

        fun missingObjectFailure(id: ObjectId): CorruptPackException =
            CorruptPackException(
                "object ${id.name()} is only present in damaged pack $indexPath: $message",
                cause
            )

        fun unknownIndexFailure(id: ObjectId): CorruptPackException =
            CorruptPackException(
                "cannot resolve object ${id.name()}: the index of damaged pack " +
                    "$indexPath is unreadable: $message",
                cause
            )
    }

    private fun isHexChar(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    companion object {
        private const val PACK_DIRECTORY = "objects/pack"
        private const val PACK_NAME = "pack"
        private const val REFRESH_ATTEMPTS = 3
        private const val DEFAULT_MAX_OBJECT_SIZE_BYTES = 256 * 1024 * 1024
    }
}
