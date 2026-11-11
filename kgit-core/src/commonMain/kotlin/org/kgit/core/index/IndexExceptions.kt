package org.kgit.core.index

/**
 * Thrown when an index file is truncated, has an invalid checksum, contains
 * malformed entries, or uses an unsupported extension.
 *
 * This is an [IllegalArgumentException] so callers that already classify bad
 * repository data as an invalid argument keep working.
 */
class CorruptIndexException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

/**
 * Thrown when a [DirCacheFile] update cannot acquire `index.lock` because
 * another process owns it. The existing lock file is never touched.
 */
class IndexLockException(message: String) : IllegalStateException(message)
