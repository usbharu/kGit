package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.pack.PackFile

/**
 * Summary of one [GcService.gc] run.
 *
 * @property reachableObjects number of objects reachable from refs, HEAD, the
 * index, reflogs, and in-progress operation state.
 * @property packedObjects number of objects written to the new pack (0 when
 * there was nothing reachable).
 * @property removedLoose number of reachable loose object files removed after
 * the new pack was verified.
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
    val warnings: List<String> = emptyList()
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
 * The service computes the reachable set, writes every reachable object into a
 * new non-delta pack, opens that pack through the strict reader, and only then
 * deletes loose files for objects that are now packed. Old packs are never
 * deleted, and unreachable loose objects are never deleted. The index and
 * working tree are not touched.
 *
 * Alternate object directories are read for reachability, and objects that only
 * exist there are copied into the new primary pack. Alternate directories are
 * never written to or pruned, so a gc run cannot damage a shared source
 * repository.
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
    fun gc(aggressive: Boolean = false, pruneNow: Boolean = false): GcResult {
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
            return GcResult(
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
        }

        val writer = repository.createPackWriter()
        val packed = try {
            writer.write(
                reachable,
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
        if (pack.objectCount != reachable.size) {
            throw IllegalStateException(
                "new pack contains ${pack.objectCount} objects, expected ${reachable.size}"
            )
        }
        for (id in reachable) {
            val raw = pack.readRaw(id)
            if (raw.id != id) {
                throw IllegalStateException(
                    "new pack returned ${raw.id.name()} while verifying ${id.name()}"
                )
            }
        }

        var removed = 0
        for (id in reachable.sortedBy { it.name() }) {
            if (removeLooseObject(id)) removed++
        }

        val after = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        return GcResult(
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
