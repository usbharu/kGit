package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.pack.PackFile

/**
 * Summary of one [GcService.gc] run.
 *
 * @property reachableObjects number of objects reachable from refs, HEAD, the
 * index, reflogs, and in-progress operation state.
 * @property packedObjects number of objects newly written to a pack (0 when
 * every reachable object was already packed or nothing was reachable).
 * @property removedLoose number of reachable loose object files removed after
 * their new pack was verified.
 * @property looseBefore loose-object files observed before packing.
 * @property looseAfter loose-object files observed after removal.
 * @property packPath path of the newly written pack, or `null` for a no-op.
 * @property warnings non-fatal safety notices.
 */
data class GcResult(
    val reachableObjects: Int,
    val packedObjects: Int,
    val removedLoose: Int,
    val looseBefore: Int,
    val looseAfter: Int,
    val packPath: String?,
    val packChecksum: ObjectId?,
    val packSize: Long,
    val indexSize: Long,
    val aggressive: Boolean,
    val warnings: List<String> = emptyList(),
    val expiredReflogEntries: Int = 0,
    val rewrittenReflogs: Int = 0
)

/**
 * Thrown when a caller requests unsupported unreachable-object pruning.
 *
 * kGit deliberately refuses `--prune=now`: it does not coordinate ref creation
 * with its reachability walk, so a ref published after the revalidation could
 * start pointing at an object that is about to be deleted. The repository is
 * left untouched.
 */
class GcPruneNotSupportedException(message: String) : IllegalArgumentException(message)

/**
 * A conservative local `gc`.
 *
 * The service computes the reachable set and writes only reachable objects that
 * are not already present in an existing primary pack into a new non-delta
 * pack. Avoided duplication matters when Git has already packed the repository:
 * running kGit's `gc` on such a repository must not copy every object into a
 * second pack on each run.
 *
 * The new pack is opened through the strict reader and every written object is
 * read back before any loose file is deleted. Only loose copies of objects
 * written by this run are removed; loose copies of objects that were already
 * packed are left untouched, so a stale or damaged existing pack can never
 * cause data loss. Old packs are never deleted, and unreachable loose objects
 * are never deleted. The index and working tree are not touched.
 *
 * Alternate object directories are read for reachability, and reachable objects
 * that only exist there are copied into the new primary pack. Alternate
 * directories are never written to or pruned, so a gc run cannot damage a
 * shared source repository.
 *
 * `--prune=now` is rejected before any repository mutation. Safe concurrent
 * pruning would require a lock honored by every ref writer during the
 * reachability walk and deletion; kGit does not provide that guarantee.
 */
class GcService(private val repository: Repository) {
    /**
     * Runs garbage collection.
     *
     * @param aggressive use the maximum zlib level (9). The writer never emits
     * deltas, so this affects compressed size only.
     * @param pruneNow must be false; `true` throws
     * [GcPruneNotSupportedException] without modifying the repository.
     */
    fun gc(
        aggressive: Boolean = false,
        pruneNow: Boolean = false,
        nowEpochSeconds: Long? = null
    ): GcResult {
        if (pruneNow) {
            throw GcPruneNotSupportedException(
                "gc --prune=now is not supported: safe concurrent pruning cannot be " +
                    "guaranteed, so no unreachable objects were deleted and the " +
                    "repository was not modified. Run gc without --prune to pack " +
                    "reachable objects; unreachable loose objects are retained."
            )
        }

        val warnings = ArrayList<String>()
        if (repository.alternateObjectDirectories.isNotEmpty()) {
            warnings.add(
                "alternate object directories are read-only: kGit reads them but never " +
                    "deletes or rewrites their objects; reachable objects are packed into " +
                    "this repository"
            )
        }
        // Reflog expiry is only performed after every fallible packing and
        // verification step has succeeded, so a failed gc leaves reflogs intact.
        fun finish(result: GcResult): GcResult {
            val reflogExpiry = nowEpochSeconds?.let {
                ReflogExpiry(repository).expire(it)
            }
            val allWarnings = warnings + (reflogExpiry?.warnings ?: emptyList())
            return result.copy(
                warnings = allWarnings,
                expiredReflogEntries = reflogExpiry?.expiredEntries ?: 0,
                rewrittenReflogs = reflogExpiry?.rewrittenReflogs ?: 0
            )
        }
        val before = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        val reachable = Reachability(repository).collectAll()
        if (reachable.isEmpty()) {
            val after = ObjectStorageScan.scan(
                repository.gitDir,
                repository.limits.maxIndexSizeBytes
            )
            return finish(
                GcResult(
                    reachableObjects = 0,
                    packedObjects = 0,
                    removedLoose = 0,
                    looseBefore = before.loose.size,
                    looseAfter = after.loose.size,
                    packPath = null,
                    packChecksum = null,
                    packSize = 0L,
                    indexSize = 0L,
                    aggressive = aggressive,
                    warnings = warnings
                )
            )
        }

        // Skip objects that already live in a primary-repository pack. Git's
        // own gc leaves the repository in that state, and copying those objects
        // again makes every kGit gc grow the pack directory. Alternate packs are
        // deliberately not consulted: an object that only exists in an
        // alternate still needs a primary packed copy.
        val alreadyPacked = HashSet<ObjectId>()
        for (pair in before.packs) {
            for (entry in pair.index.entries) alreadyPacked.add(entry.id)
        }
        val toPack = reachable.filter { it !in alreadyPacked }
        if (toPack.isEmpty()) {
            val after = ObjectStorageScan.scan(
                repository.gitDir,
                repository.limits.maxIndexSizeBytes
            )
            return finish(
                GcResult(
                    reachableObjects = reachable.size,
                    packedObjects = 0,
                    removedLoose = 0,
                    looseBefore = before.loose.size,
                    looseAfter = after.loose.size,
                    packPath = null,
                    packChecksum = null,
                    packSize = 0L,
                    indexSize = 0L,
                    aggressive = aggressive,
                    warnings = warnings
                )
            )
        }

        val writer = repository.createPackWriter()
        val packed = try {
            writer.write(
                toPack,
                compressionLevel = if (aggressive) 9 else 6
            )
        } catch (exception: IllegalArgumentException) {
            throw IllegalStateException(
                "gc could not write the reachable objects as one pack: " +
                    "${exception.message}. Raise kgit.maxPackSizeBytes (or reduce " +
                    "the object count per run) and retry; the pack writer is " +
                    "in-memory and does not split packs.",
                exception
            )
        }

        // Verify the complete pack before deleting any loose copy. readRaw also
        // re-checks the object hash and, because this writer emits no deltas,
        // exercises the same entry reader used later by normal commands.
        val pack = PackFile.open(
            repository.gitDir,
            packed.indexPath,
            maxObjectSizeBytes = repository.limits.maxObjectSizeBytes,
            maxIndexSizeBytes = repository.limits.maxIndexSizeBytes,
            maxDeltaDepth = repository.limits.maxDeltaDepth,
            maxCumulativeDeltaBytes = repository.limits.maxCumulativeDeltaBytes
        )
        if (pack.objectCount != toPack.size) {
            throw IllegalStateException(
                "new pack contains ${pack.objectCount} objects, expected ${toPack.size}"
            )
        }
        for (id in toPack) {
            val raw = pack.readRaw(id)
            if (raw.id != id) {
                throw IllegalStateException(
                    "new pack returned ${raw.id.name()} while verifying ${id.name()}"
                )
            }
        }

        // Only loose copies of objects written by this run are removed. A loose
        // copy of an object that was already packed stays in place: skipping it
        // is the safe behavior if the existing pack is damaged.
        var removed = 0
        for (id in toPack.sortedBy { it.name() }) {
            if (removeLooseObject(id)) removed++
        }

        val after = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        return finish(
            GcResult(
                reachableObjects = reachable.size,
                packedObjects = packed.objectCount,
                removedLoose = removed,
                looseBefore = before.loose.size,
                looseAfter = after.loose.size,
                packPath = packed.packPath,
                packChecksum = packed.packChecksum,
                packSize = packed.packSize,
                indexSize = packed.indexSize,
                aggressive = aggressive,
                warnings = warnings
            )
        )
    }

    private fun removeLooseObject(id: ObjectId): Boolean {
        val path = ObjectStorageScan.loosePath(id)
        if (!repository.gitDir.isFile(path)) return false
        repository.gitDir.delete(path)
        deleteEmptyLooseDirectory(path)
        return true
    }

    private fun deleteEmptyLooseDirectory(path: String) {
        val directory = path.substringBeforeLast('/', "")
        if (repository.gitDir.isDirectory(directory) &&
            repository.gitDir.list(directory).isEmpty()
        ) {
            repository.gitDir.delete(directory)
        }
    }
}
