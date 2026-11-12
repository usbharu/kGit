package org.kgit.core.index

import org.kgit.core.fs.FileStore

/**
 * Locked access to the index file in a Git directory.
 *
 * Updates follow Git's lock protocol:
 *
 * 1. create `<path>.lock` exclusively, failing if another process owns it;
 * 2. read the current index while holding the lock;
 * 3. encode the new index into the lock file and atomically rename it over the
 *    real index.
 *
 * A lock is only removed when this instance created it and did not publish it,
 * so a competing writer's lock is never stolen.
 */
class DirCacheFile(
    private val gitDir: FileStore,
    private val path: String = "index"
) {
    private val lockPath: String = "$path.lock"

    /** Reads the index; a missing index is the empty index. */
    fun read(): DirCache = DirCache.read(gitDir, path)

    /**
     * Reads the exact on-disk index bytes, or `null` when the index does not
     * exist.
     *
     * This is intentionally separate from [read]: re-encoding a parsed
     * [DirCache] can drop or rewrite extensions and stat fields, while a
     * rollback must restore the original file byte-for-byte.
     */
    fun readRaw(): ByteArray? = if (gitDir.exists(path)) gitDir.read(path) else null

    /**
     * Replaces the index with [bytes] (or removes it when `null`) while holding
     * `index.lock`.
     *
     * The lock is acquired before the current index is replaced and released
     * exactly once, so readers never observe a partially written index.
     *
     * @throws IndexLockException when `index.lock` already exists.
     */
    fun restoreRaw(bytes: ByteArray?) {
        if (!gitDir.createNew(lockPath, ByteArray(0))) {
            throw IndexLockException(
                "Unable to create '$lockPath': File exists. " +
                    "Another kGit or Git process may be using the index."
            )
        }

        var lockConsumed = false
        try {
            if (bytes == null) {
                if (gitDir.isFile(path)) gitDir.delete(path)
                // No index is published, but this call still owns index.lock;
                // leaving it behind would block every later index update.
                if (gitDir.exists(lockPath)) gitDir.delete(lockPath)
            } else {
                gitDir.write(lockPath, bytes)
                gitDir.move(lockPath, path)
            }
            lockConsumed = true
        } finally {
            if (!lockConsumed) {
                try {
                    if (gitDir.exists(lockPath)) gitDir.delete(lockPath)
                } catch (_: Exception) {
                    // Preserve the original failure; a stale empty lock is less
                    // harmful than masking the real error.
                }
            }
        }
    }

    /**
     * Runs [block] under `index.lock` and publishes the returned index when it
     * differs structurally from the one that was read.
     *
     * @throws IndexLockException when `index.lock` already exists.
     */
    fun update(block: (DirCache) -> DirCache): DirCache {
        var result: DirCache? = null
        updateTransaction { current, publish ->
            val updated = block(current)
            publish(updated)
            result = updated
        }
        return result
            ?: throw IllegalStateException("index update completed without a result")
    }

    /**
     * Runs [block] while holding `index.lock` and lets the block choose when to
     * publish the new index. The lock is acquired before [block] starts, so a
     * competing writer is rejected before a caller can touch the working tree.
     * [publish] must be called at most once; calling it writes the encoded index
     * to the lock file and atomically replaces the real index.
     *
     * If the block or the publisher throws, the lock file is removed (unless it
     * was already consumed) and the real index is left untouched. Worktree
     * rollback is the caller's responsibility; this class only guarantees index
     * atomicity.
     *
     * @throws IndexLockException when `index.lock` already exists.
     */
    fun <T> updateTransaction(block: (DirCache, (DirCache) -> Unit) -> T): T {
        if (!gitDir.createNew(lockPath, ByteArray(0))) {
            throw IndexLockException(
                "Unable to create '$lockPath': File exists. " +
                    "Another kGit or Git process may be using the index."
            )
        }

        var lockConsumed = false
        var publishCalled = false
        try {
            val current = read()
            val publish: (DirCache) -> Unit = { updated ->
                check(!publishCalled) { "the index publisher may only be called once" }
                publishCalled = true
                if (updated == current) {
                    // Nothing changed: remove the empty lock without replacing
                    // the index file.
                    if (gitDir.exists(lockPath)) gitDir.delete(lockPath)
                    lockConsumed = true
                } else {
                    val encoded = updated.encode()
                    gitDir.write(lockPath, encoded)
                    gitDir.move(lockPath, path)
                    lockConsumed = true
                }
            }
            return block(current, publish)
        } finally {
            if (!lockConsumed) {
                try {
                    if (gitDir.exists(lockPath)) gitDir.delete(lockPath)
                } catch (_: Exception) {
                    // Preserve the original failure; a stale empty lock is less
                    // harmful than masking the real error.
                }
            }
        }
    }
}
