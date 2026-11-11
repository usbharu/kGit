package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.pack.PackFile
import org.kgit.core.pack.PackWriter

/**
 * Summary of one [GcService.gc] run.
 *
 * @property reachableObjects number of objects reachable from refs, HEAD, the
 * index, and reflogs.
 * @property packedObjects number of objects written to the new pack (0 when
 * there was nothing reachable).
 * @property removedLoose number of reachable loose object files removed after
 * the new pack was verified.
 * @property removedUnreachable number of unreachable loose object files removed
 * by `--prune=now`. Always 0 without that option.
 * @property looseBefore loose-object files observed before packing.
 * @property looseAfter loose-object files observed after removal.
 * @property packPath path of the newly written pack, or `null` for a no-op.
 */
data class GcResult(
    val reachableObjects: Int,
    val packedObjects: Int,
    val removedLoose: Int,
    val removedUnreachable: Int,
    val looseBefore: Int,
    val looseAfter: Int,
    val packPath: String?,
    val packChecksum: ObjectId?,
    val packSize: Long,
    val indexSize: Long,
    val aggressive: Boolean
)

/**
 * A conservative local `gc`.
 *
 * The service computes the reachable set, writes every reachable object into a
 * new non-delta pack, opens that pack through the strict reader, and only then
 * deletes loose files for objects that are now packed. Old packs are never
 * deleted: an unreachable object that also exists in an older pack is retained.
 *
 * By default unreachable loose objects are also retained. Passing
 * `pruneNow = true` (CLI `--prune=now`) deletes loose objects that are
 * unreachable from refs, `HEAD`, the index, and reflogs, using the same roots
 * as Git's reflog-aware prune. Only loose files observed before the run are
 * considered, so an object written concurrently after that snapshot is not
 * removed.
 *
 * Reflogs are read as reachability roots (so recoverable objects survive) but
 * are never rewritten. The index and working tree are not touched.
 */
class GcService(private val repository: Repository) {
    /**
     * Runs garbage collection.
     *
     * @param aggressive use the maximum zlib level (9). The writer never emits
     * deltas, so this affects compressed size only.
     * @param pruneNow delete unreachable loose objects after the new pack has
     * been verified and reachable loose copies have been removed.
     */
    fun gc(aggressive: Boolean = false, pruneNow: Boolean = false): GcResult {
        val before = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        val reachable = Reachability(repository).collectAll()
        if (reachable.isEmpty()) {
            val removedUnreachable = if (pruneNow) {
                pruneUnreachable(before.loose, reachable)
            } else {
                0
            }
            val after = ObjectStorageScan.scan(
                repository.gitDir,
                repository.limits.maxIndexSizeBytes
            )
            return GcResult(
                reachableObjects = 0,
                packedObjects = 0,
                removedLoose = 0,
                removedUnreachable = removedUnreachable,
                looseBefore = before.loose.size,
                looseAfter = after.loose.size,
                packPath = null,
                packChecksum = null,
                packSize = 0L,
                indexSize = 0L,
                aggressive = aggressive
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

        val removedUnreachable = if (pruneNow) {
            pruneUnreachable(before.loose, reachable)
        } else {
            0
        }

        val after = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        return GcResult(
            reachableObjects = reachable.size,
            packedObjects = packed.objectCount,
            removedLoose = removed,
            removedUnreachable = removedUnreachable,
            looseBefore = before.loose.size,
            looseAfter = after.loose.size,
            packPath = packed.packPath,
            packChecksum = packed.packChecksum,
            packSize = packed.packSize,
            indexSize = packed.indexSize,
            aggressive = aggressive
        )
    }

    private fun pruneUnreachable(
        loose: List<LooseObjectFile>,
        reachable: Set<ObjectId>
    ): Int {
        var removed = 0
        for (objectFile in loose.sortedBy { it.id.name() }) {
            if (objectFile.id in reachable) continue
            if (!repository.gitDir.isFile(objectFile.path)) continue
            repository.gitDir.delete(objectFile.path)
            removed++
            deleteEmptyLooseDirectory(objectFile.path)
        }
        return removed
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
