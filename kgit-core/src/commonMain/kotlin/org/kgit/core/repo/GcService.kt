package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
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
 * @property removedUnreachable number of unreachable loose object files removed
 * by `--prune=now`. Always 0 without that option.
 * @property looseBefore loose-object files observed before packing.
 * @property looseAfter loose-object files observed after removal.
 * @property packPath path of the newly written pack, or `null` for a no-op.
 * @property warnings non-fatal safety notices, including a skipped prune.
 * @property pruneSkipped true when `--prune=now` refused to delete because the
 * repository changed or its locks could not be acquired.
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
    val aggressive: Boolean,
    val warnings: List<String> = emptyList(),
    val pruneSkipped: Boolean = false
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
 * unreachable from refs, `HEAD`, the index, reflogs, and
 * `MERGE_HEAD` / `ORIG_HEAD` / cherry-pick / revert / rebase state. Only loose
 * files observed before the run are considered, so an object written
 * concurrently after that snapshot is not removed. Immediately before deletion
 * the same roots are re-checked under locks; any concurrent change skips the
 * prune with a warning.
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
        val snapshot = if (pruneNow) RepositorySnapshot.capture(repository) else null
        val warnings = ArrayList<String>()
        var pruneSkipped = false
        val before = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        val reachable = Reachability(repository).collectAll()
        if (reachable.isEmpty()) {
            var removedUnreachable = 0
            if (pruneNow) {
                val pruned = pruneUnreachable(before.loose, requireNotNull(snapshot))
                removedUnreachable = pruned.removed
                warnings.addAll(pruned.warnings)
                pruneSkipped = pruned.skipped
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
                aggressive = aggressive,
                warnings = warnings,
                pruneSkipped = pruneSkipped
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

        var removedUnreachable = 0
        if (pruneNow) {
            val pruned = pruneUnreachable(before.loose, requireNotNull(snapshot))
            removedUnreachable = pruned.removed
            warnings.addAll(pruned.warnings)
            pruneSkipped = pruned.skipped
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
            aggressive = aggressive,
            warnings = warnings,
            pruneSkipped = pruneSkipped
        )
    }

    private data class PruneOutcome(
        val removed: Int,
        val warnings: List<String>,
        val skipped: Boolean
    )

    /**
     * Deletes unreachable loose objects only while the repository's refs,
     * `HEAD`, index, reflogs and operation-state files are locked and unchanged
     * from [snapshot]. A concurrent ref/index/state publication or an occupied
     * lock makes the prune a no-op with a warning instead of risking data loss.
     */
    private fun pruneUnreachable(
        loose: List<LooseObjectFile>,
        snapshot: RepositorySnapshot
    ): PruneOutcome {
        val locks = PruneLocks.acquire(repository, snapshot)
            ?: return PruneOutcome(
                0,
                listOf(
                    "gc --prune=now skipped: repository locks are held by another " +
                        "operation; no unreachable objects were deleted"
                ),
                true
            )
        try {
            val current = try {
                RepositorySnapshot.capture(repository)
            } catch (failure: Throwable) {
                return PruneOutcome(
                    0,
                    listOf(
                        "gc --prune=now skipped: could not re-read repository state: " +
                            (failure.message
                                ?: failure::class.simpleName
                                ?: "unknown error")
                    ),
                    true
                )
            }
            if (!snapshot.matches(current)) {
                return PruneOutcome(
                    0,
                    listOf(
                        "gc --prune=now skipped: refs, HEAD, index, reflogs or " +
                            "operation state changed during gc; no unreachable objects " +
                            "were deleted"
                    ),
                    true
                )
            }
            val reachable = try {
                Reachability(repository).collectAll()
            } catch (failure: Throwable) {
                return PruneOutcome(
                    0,
                    listOf(
                        "gc --prune=now skipped: safe reachability could not be " +
                            "established: " +
                            (failure.message
                                ?: failure::class.simpleName
                                ?: "unknown error")
                    ),
                    true
                )
            }
            // The fresh walk is authoritative; it was computed under the same
            // locks that protect the snapshot comparison above.
            var removed = 0
            for (objectFile in loose.sortedBy { it.id.name() }) {
                if (objectFile.id in reachable) continue
                if (!repository.gitDir.isFile(objectFile.path)) continue
                repository.gitDir.delete(objectFile.path)
                removed++
                deleteEmptyLooseDirectory(objectFile.path)
            }
            return PruneOutcome(removed, emptyList(), false)
        } finally {
            locks.release()
        }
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

    /** A read-only snapshot of every root that makes an object reachable. */
    private class RepositorySnapshot(
        val refs: List<Ref>,
        val head: Ref?,
        val index: ByteArray?,
        val stateFiles: Map<String, ByteArray?>,
        val reflogs: Map<String, ByteArray?>
    ) {
        fun matches(other: RepositorySnapshot): Boolean {
            if (refs != other.refs || head != other.head) return false
            if (!bytesEqual(index, other.index)) return false
            if (!byteMapsEqual(stateFiles, other.stateFiles)) return false
            return byteMapsEqual(reflogs, other.reflogs)
        }

        companion object {
            fun capture(repository: Repository): RepositorySnapshot {
                val gitDir = repository.gitDir
                val state = LinkedHashMap<String, ByteArray?>()
                for (path in Reachability.OPERATION_STATE_FILES) {
                    state[path] = try {
                        if (gitDir.isFile(path)) gitDir.read(path) else null
                    } catch (_: NoSuchFileException) {
                        null
                    }
                }
                val reflogs = LinkedHashMap<String, ByteArray?>()
                if (gitDir.isDirectory("logs")) {
                    captureFiles(gitDir, "logs", reflogs)
                }
                val index = try {
                    if (gitDir.isFile("index")) gitDir.read("index") else null
                } catch (_: NoSuchFileException) {
                    null
                }
                return RepositorySnapshot(
                    refs = repository.refDatabase.list(""),
                    head = repository.refDatabase.head(),
                    index = index,
                    stateFiles = state,
                    reflogs = reflogs
                )
            }

            private fun captureFiles(
                gitDir: FileStore,
                directory: String,
                result: MutableMap<String, ByteArray?>
            ) {
                val entries = try {
                    gitDir.list(directory)
                } catch (_: NoSuchFileException) {
                    return
                }
                for (entry in entries) {
                    val path = "$directory/${entry.name}"
                    if (entry.isDirectory) {
                        captureFiles(gitDir, path, result)
                    } else if (!entry.isSymbolicLink && !entry.name.endsWith(".lock")) {
                        try {
                            result[path] = gitDir.read(path)
                        } catch (_: NoSuchFileException) {
                            // Removed between listing and reading; the next
                            // comparison will notice if that mattered.
                        }
                    }
                }
            }

            private fun bytesEqual(left: ByteArray?, right: ByteArray?): Boolean = when {
                left == null -> right == null
                right == null -> false
                else -> left.contentEquals(right)
            }

            private fun byteMapsEqual(
                left: Map<String, ByteArray?>,
                right: Map<String, ByteArray?>
            ): Boolean {
                if (left.keys != right.keys) return false
                for ((key, value) in left) {
                    if (!bytesEqual(value, right[key])) return false
                }
                return true
            }
        }
    }

    /**
     * Locks the roots compared by [RepositorySnapshot] and the index/merge-state
     * writers. Lock order matches the rest of kGit: HEAD, refs, reflogs,
     * merge-state, packed-refs, index.
     */
    private class PruneLocks(
        private val gitDir: FileStore,
        private val locks: List<String>
    ) {
        fun release() {
            for (lock in locks.asReversed()) {
                try {
                    if (gitDir.isFile(lock)) gitDir.delete(lock)
                } catch (_: Throwable) {
                    // The prune result is more important than a stale lock.
                }
            }
        }

        companion object {
            fun acquire(
                repository: Repository,
                snapshot: RepositorySnapshot
            ): PruneLocks? {
                val gitDir = repository.gitDir
                val names = LinkedHashSet<String>()
                names.add("HEAD.lock")
                snapshot.refs
                    .map { it.name }
                    .filter { it != "HEAD" }
                    .sorted()
                    .forEach { names.add("$it.lock") }
                snapshot.reflogs.keys.sorted().forEach { names.add("$it.lock") }
                names.add("MERGE_HEAD.lock")
                names.add("packed-refs.lock")
                names.add("index.lock")

                val acquired = ArrayList<String>()
                for (lock in names) {
                    val created = try {
                        gitDir.createNew(lock, ByteArray(0))
                    } catch (_: Throwable) {
                        false
                    }
                    if (!created) {
                        for (owned in acquired.asReversed()) {
                            try {
                                if (gitDir.isFile(owned)) gitDir.delete(owned)
                            } catch (_: Throwable) {
                                // Best effort while refusing to prune.
                            }
                        }
                        return null
                    }
                    acquired.add(lock)
                }
                return PruneLocks(gitDir, acquired)
            }
        }
    }
}
