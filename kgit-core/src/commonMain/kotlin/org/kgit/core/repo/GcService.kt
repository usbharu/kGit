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
 * @property removedLoose number of loose object files removed after the new pack
 * was verified.
 * @property looseBefore loose-object files observed before packing.
 * @property looseAfter loose-object files observed after removal.
 * @property packPath path of the newly written pack, or `null` for a no-op.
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
    val aggressive: Boolean
)

/**
 * A conservative local `gc`.
 *
 * The service computes the reachable set, writes every reachable object into a
 * new non-delta pack, opens that pack through the strict reader, and only then
 * deletes loose files for objects that are now packed. It deliberately does not
 * delete unreachable loose objects and does not remove older packs: doing either
 * without a full repack/prune transaction could discard recoverable data. The
 * result is that repeated runs are safe, old packs may duplicate objects, and
 * `git fsck` still sees every ref.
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
     */
    fun gc(aggressive: Boolean = false): GcResult {
        val before = ObjectStorageScan.scan(repository.gitDir)
        val reachable = Reachability(repository).collectAll()
        if (reachable.isEmpty()) {
            return GcResult(
                reachableObjects = 0,
                packedObjects = 0,
                removedLoose = 0,
                looseBefore = before.loose.size,
                looseAfter = before.loose.size,
                packPath = null,
                packChecksum = null,
                packSize = 0L,
                indexSize = 0L,
                aggressive = aggressive
            )
        }

        val writer = PackWriter(repository.objectDatabase, repository.gitDir)
        val packed = writer.write(
            reachable,
            compressionLevel = if (aggressive) 9 else 6
        )

        // Verify the complete pack before deleting any loose copy. readRaw also
        // re-checks the object hash and, because this writer emits no deltas,
        // exercises the same entry reader used later by normal commands.
        val pack = PackFile.open(repository.gitDir, packed.indexPath)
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
            val path = ObjectStorageScan.loosePath(id)
            if (!repository.gitDir.isFile(path)) continue
            repository.gitDir.delete(path)
            removed++
            val directory = path.substringBeforeLast('/', "")
            if (repository.gitDir.isDirectory(directory) &&
                repository.gitDir.list(directory).isEmpty()
            ) {
                repository.gitDir.delete(directory)
            }
        }

        val after = ObjectStorageScan.scan(repository.gitDir)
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
            aggressive = aggressive
        )
    }
}
