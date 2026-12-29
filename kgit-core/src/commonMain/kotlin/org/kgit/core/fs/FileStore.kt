package org.kgit.core.fs

import org.kgit.core.errors.FileTooLargeException

/**
 * Metadata for one direct child of a directory in a [FileStore].
 *
 * Symbolic links are never reported as directories: [isDirectory] is `false`
 * and [isSymbolicLink] is `true` even when the link target is a directory.
 * Directory listings and tree walks therefore never traverse links.
 *
 * @property name the child's file name (not a path).
 * @property isDirectory whether the entry is a real directory (links are not
 * followed).
 * @property size size in bytes for files and the length of the target path for
 * symbolic links, `0` for directories.
 * @property lastModified last modification time in milliseconds since the epoch.
 * @property isSymbolicLink whether the entry itself is a symbolic link.
 * @property isRegularFile whether the entry is a regular file. FIFOs, sockets
 * and device nodes are not regular files, and symbolic links are never
 * reported as regular files even when their target is one.
 */
data class FileInfo(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val isSymbolicLink: Boolean = false,
    val isRegularFile: Boolean = !isDirectory && !isSymbolicLink
)

/**
 * Decodes a symbolic-link target for the text-based [FileStore.readSymbolicLink]
 * API.
 *
 * Valid UTF-8 is returned unchanged. Targets that are not valid UTF-8 cannot be
 * represented as text; they become a length-preserving placeholder (`?` once per
 * raw byte) instead of the replacement character, which would change the
 * encoded size. Callers that need the real target must use
 * [FileStore.readSymbolicLinkBytes].
 */
fun decodeSymbolicLinkTarget(target: ByteArray): String {
    val text = target.decodeToString()
    return if (text.encodeToByteArray().contentEquals(target)) {
        text
    } else {
        "?".repeat(target.size)
    }
}

/**
 * A minimal, platform-neutral filesystem rooted at a fixed directory.
 *
 * All paths are relative, `/`-separated, and must stay inside the store root.
 * Empty paths and `.` components denote the root. Absolute paths and any `..`
 * component are rejected rather than normalized away, so callers cannot escape
 * the root by accident.
 *
 * Implementations must not follow symbolic links outside their root for writes.
 */
interface FileStore {
    /** Returns true when [path] exists (the root itself always exists). */
    fun exists(path: String): Boolean

    /** Returns true when [path] is a directory. Missing paths return false. */
    fun isDirectory(path: String): Boolean

    /** Returns true when [path] is a regular file. Missing paths return false. */
    fun isFile(path: String): Boolean

    /**
     * Returns true when [path] is a regular file and not a symbolic link.
     *
     * Unlike [isFile], implementations report `false` for FIFOs, sockets and
     * device nodes. Callers that read file content use this method to avoid
     * blocking on a special file.
     */
    fun isRegularFile(path: String): Boolean = isFile(path) && !isSymbolicLink(path)

    /**
     * Returns true when [path] itself is a symbolic link, without following it.
     * Missing paths return false.
     */
    fun isSymbolicLink(path: String): Boolean

    /**
     * Returns the target stored in the symbolic link at [path] as text.
     *
     * The target is returned exactly as stored (relative or absolute); it is not
     * resolved. Git stores link targets as raw path bytes. The text API cannot
     * represent targets that are not valid UTF-8; those are reported through
     * [decodeSymbolicLinkTarget] as a length-preserving placeholder. Callers
     * that must preserve every byte use [readSymbolicLinkBytes].
     *
     * @throws org.kgit.core.errors.NoSuchFileException if [path] does not exist.
     * @throws IllegalArgumentException if [path] is not a symbolic link.
     */
    fun readSymbolicLink(path: String): String

    /**
     * Returns the raw target bytes stored in the symbolic link at [path].
     *
     * The default implementation round-trips through the text API, which is
     * lossy for targets that are not valid UTF-8. Backends that can preserve
     * raw path bytes override this method.
     *
     * @throws org.kgit.core.errors.NoSuchFileException if [path] does not exist.
     * @throws IllegalArgumentException if [path] is not a symbolic link.
     */
    fun readSymbolicLinkBytes(path: String): ByteArray =
        readSymbolicLink(path).encodeToByteArray()

    /**
     * Creates or replaces a symbolic link at [path] whose stored target is
     * [target]. Parent directories are created as needed. The target path is not
     * resolved or validated against the store root: it is repository content.
     *
     * @throws UnsupportedOperationException when the platform cannot create
     * symbolic links.
     */
    fun writeSymbolicLink(path: String, target: String)

    /**
     * Creates or replaces a symbolic link at [path] whose stored target is the
     * raw bytes [target].
     *
     * The default implementation decodes [target] as UTF-8 and delegates to
     * [writeSymbolicLink], so it is only lossless for valid UTF-8 targets.
     * Backends that can write raw path bytes override this method.
     *
     * @throws UnsupportedOperationException when the platform cannot create
     * symbolic links.
     */
    fun writeSymbolicLinkBytes(path: String, target: ByteArray) {
        writeSymbolicLink(path, target.decodeToString())
    }

    /**
     * Returns true when [path] is a regular file with at least one executable
     * permission bit. Symbolic links and directories return false.
     */
    fun isExecutable(path: String): Boolean

    /**
     * Reads the complete contents of [path].
     *
     * @throws org.kgit.core.errors.NoSuchFileException if the file does not exist.
     */
    fun read(path: String): ByteArray

    /**
     * Reads exactly [length] bytes starting at [offset] without requiring the
     * caller to load the rest of the file.
     *
     * Implementations must seek/read only the requested range; the default
     * "read the whole file and slice" behavior was removed because pack
     * checksum reading repeats this call over large files.
     *
     * `offset == size(path)` with `length == 0` is a valid empty read at the end
     * of the file. Any range that is not fully inside the file is rejected.
     *
     * @throws org.kgit.core.errors.NoSuchFileException if the file does not exist.
     * @throws IllegalArgumentException if [offset] or [length] is negative, the
     * range overflows, or the range extends past the end of the file.
     */
    fun readRange(path: String, offset: Long, length: Int): ByteArray

    /**
     * Reads at most [maxBytes] bytes from [path].
     *
     * Implementations must stop reading as soon as they can prove that the file
     * is larger than [maxBytes]; a file that is exactly [maxBytes] is allowed.
     *
     * @throws org.kgit.core.errors.NoSuchFileException if the file does not exist.
     * @throws org.kgit.core.errors.FileTooLargeException if the file is larger
     * than [maxBytes].
     */
    fun readLimited(path: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val observedSize = size(path)
        if (observedSize > maxBytes) throw FileTooLargeException(path, observedSize, maxBytes)
        val data = read(path)
        if (data.size.toLong() > maxBytes) {
            throw FileTooLargeException(path, data.size.toLong(), maxBytes)
        }
        return data
    }

    /**
     * Writes [data] to [path], creating parent directories as needed.
     *
     * The write is atomic where the platform makes that possible. [executable]
     * controls the POSIX executable bit on platforms that support it.
     */
    fun write(path: String, data: ByteArray, executable: Boolean = false)

    /**
     * Atomically creates a new file at [path] containing [data], creating parent
     * directories as needed.
     *
     * Returns `false` without modifying anything when [path] already exists. This
     * is the primitive used for Git's exclusive `*.lock` files: only the caller
     * that received `true` owns the lock and may later replace or delete it.
     */
    fun createNew(path: String, data: ByteArray, executable: Boolean = false): Boolean

    /** Creates [path] and all missing parents. Existing directories are fine. */
    fun mkdirs(path: String)

    /**
     * Lists the direct children of [path], sorted by name, excluding `.` and `..`.
     *
     * @throws org.kgit.core.errors.NoSuchFileException if [path] does not exist.
     */
    fun list(path: String): List<FileInfo>

    /**
     * Deletes a file, symbolic link, or empty directory.
     *
     * @throws org.kgit.core.errors.NoSuchFileException if [path] does not exist.
     */
    fun delete(path: String)

    /** Deletes [path] recursively. A missing path is a no-op. */
    fun deleteRecursively(path: String)

    /**
     * Moves [from] to [to], replacing an existing file and creating parent
     * directories for the destination.
     */
    fun move(from: String, to: String)

    /** Returns the size of [path] in bytes. Directories report `0`. */
    fun size(path: String): Long

    /** Returns the last modification time of [path] in epoch milliseconds. */
    fun lastModified(path: String): Long

    /** Sets or clears the POSIX executable bit of [path] where supported. */
    fun setExecutable(path: String, executable: Boolean)
}

/**
 * Path validation and canonicalization shared by [FileStore] implementations.
 *
 * This is public so out-of-module [FileStore] backends, such as the CLI's
 * Okio-backed implementation, apply exactly the same traversal rules as
 * `NioFileStore` and `MemoryFileStore`.
 */
object FileStorePaths {
    /**
     * Converts a caller-supplied path into the canonical relative form used by
     * [FileStore].
     *
     * Repository paths always use `/` as the separator on every host, and a
     * backslash is an ordinary file-name character (POSIX allows it). Windows
     * NIO and Okio both accept `/`, so backslashes are deliberately not
     * rewritten to separators here.
     *
     * @throws IllegalArgumentException for absolute paths, NUL bytes, or any
     * path containing a `..` component.
     */
    fun normalize(path: String): String {
        require('\u0000' !in path) { "path must not contain NUL: $path" }
        require(!path.startsWith("/")) { "absolute paths are not allowed: $path" }
        // A leading backslash is root-relative on Windows, and two leading
        // backslashes start a UNC path. Neither may enter the store root. The
        // CLI escapes a leading wildcard directory name in a pathspec with a
        // backslash (`\[ab]/...`); keep that escaped spelling as a literal
        // candidate so pathspec probing does not fail before unescaping.
        require(!path.startsWith("\\") || isEscapedPathspecPrefix(path)) {
            "absolute paths are not allowed: $path"
        }
        // Reject drive-absolute (`C:/x`) and drive-relative (`C:`, `C:foo`)
        // paths. A backslash in the middle of a component is still an ordinary
        // POSIX file-name character.
        require(!isWindowsDrivePath(path)) { "absolute paths are not allowed: $path" }

        val components = path.split('/')
        val canonical = ArrayList<String>(components.size)
        for (component in components) {
            when (component) {
                "", "." -> Unit
                ".." -> throw IllegalArgumentException("path escapes the store root: $path")
                else -> {
                    require(':' !in component || components.size == 1 || !isWindowsDrive(component)) {
                        "absolute paths are not allowed: $path"
                    }
                    canonical.add(component)
                }
            }
        }
        return canonical.joinToString("/")
    }

    private fun isWindowsDrive(component: String): Boolean =
        component.length == 2 && component[1] == ':' && component[0].isLetter()

    private fun isWindowsDrivePath(path: String): Boolean =
        path.length >= 2 && path[1] == ':' && path[0].isLetter()

    private fun isEscapedPathspecPrefix(path: String): Boolean =
        path.length >= 2 && (path[1] == '[' || path[1] == '*' || path[1] == '?')

    /** Returns the parent path of a canonical path, or `""` for a root child. */
    fun parent(path: String): String = path.substringBeforeLast('/', "")

    /** Validates a byte range against a known file size. */
    fun requireRange(path: String, offset: Long, length: Int, size: Long) {
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        require(offset <= Long.MAX_VALUE - length.toLong()) {
            "range overflows: offset=$offset, length=$length"
        }
        require(offset <= size && length.toLong() <= size - offset) {
            "range offset=$offset length=$length is outside $path (size $size)"
        }
    }
}
