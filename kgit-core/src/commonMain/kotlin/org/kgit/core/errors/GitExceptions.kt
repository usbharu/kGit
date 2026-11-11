package org.kgit.core.errors

import org.kgit.core.ObjectId

/**
 * Thrown when a requested object does not exist in an object database.
 */
class NoSuchObjectException(val objectId: ObjectId) :
    RuntimeException("object not found: ${objectId.name()}")

/**
 * Thrown when a pack file or its index is structurally invalid, fails a
 * checksum, or contains an object that does not hash to its index entry.
 */
class CorruptPackException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Thrown when a pack or index uses a format version kGit does not implement.
 */
class UnsupportedPackException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Thrown when stored object bytes are malformed, fail their checksum, or do not
 * match the expected object id.
 */
class CorruptObjectException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Thrown when decompression would produce more bytes than the caller allows.
 *
 * This is an [IllegalArgumentException] so existing callers that classify
 * malformed zlib input as a bad argument keep working, while callers reading
 * untrusted repositories can distinguish size-limit failures from corruption.
 */
class ObjectTooLargeException(val maxOutputSize: Int, message: String? = null) :
    IllegalArgumentException(
        message ?: "decompressed object exceeds the maximum size of $maxOutputSize bytes"
    )

/**
 * Thrown by a [org.kgit.core.fs.FileStore] when a path does not exist.
 *
 * This is deliberately independent of `java.nio.file.NoSuchFileException` so the
 * abstraction works on every Kotlin Multiplatform target.
 */
class NoSuchFileException(val path: String) :
    RuntimeException("no such file or directory: $path")

/**
 * Thrown when a bounded read encounters a file larger than the caller allows.
 *
 * The size is the number of bytes observed before the read was abandoned, which
 * can be one more than [maxBytes]. Callers should treat this as an untrusted
 * input size-limit failure, not as corruption of the file format itself.
 */
class FileTooLargeException(
    val path: String,
    val size: Long,
    val maxBytes: Long
) : RuntimeException("file $path is too large: $size bytes (limit $maxBytes)")

/**
 * Thrown when no Git repository can be found at (or above) a location.
 */
class RepositoryNotFoundException(val start: String?) :
    RuntimeException(
        if (start == null) "not a git repository" else "not a git repository: $start"
    )

/**
 * Thrown when a ref update cannot be applied, for example because the expected
 * old value does not match or because the ref is symbolic.
 */
open class RefUpdateException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/**
 * Thrown when a ref changed since an operation captured its expected value.
 *
 * This is a [RefUpdateException] so existing callers still fail the operation,
 * while transactional callers can translate it into a concurrent-modification
 * error.
 */
class RefExpectedValueException(message: String) : RefUpdateException(message)

/**
 * Thrown when an abbreviated object id matches more than one object.
 */
class AmbiguousObjectException(val prefix: String, val candidates: List<ObjectId>) :
    RuntimeException(
        "ambiguous object abbreviation '$prefix' (${candidates.size} candidates: " +
            candidates.joinToString { it.name() } + ")"
    )
