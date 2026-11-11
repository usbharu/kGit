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
     * Runs [block] under `index.lock` and publishes the returned index when it
     * differs structurally from the one that was read.
     *
     * @throws IndexLockException when `index.lock` already exists.
     */
    fun update(block: (DirCache) -> DirCache): DirCache {
        if (!gitDir.createNew(lockPath, ByteArray(0))) {
            throw IndexLockException(
                "Unable to create '$lockPath': File exists. " +
                    "Another kGit or Git process may be using the index."
            )
        }

        var published = false
        try {
            val current = read()
            val updated = block(current)
            if (updated == current) return current

            val encoded = updated.encode()
            gitDir.write(lockPath, encoded)
            gitDir.move(lockPath, path)
            published = true
            return updated
        } finally {
            if (!published) {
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
