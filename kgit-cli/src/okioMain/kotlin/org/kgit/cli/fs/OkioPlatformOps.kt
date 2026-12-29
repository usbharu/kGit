package org.kgit.cli.fs

import okio.FileSystem
import okio.IOException
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileInfo
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.fs.RootedFileStore
import kotlin.random.Random

internal data class OkioRawMetadata(
    val isDirectory: Boolean,
    val isRegularFile: Boolean,
    val isSymbolicLink: Boolean,
    val size: Long,
    val lastModified: Long
)

/**
 * Platform primitives that Okio cannot express without altering path or link
 * target strings.
 *
 * Okio parses both `/` and `\` as path separators on every host and normalizes
 * symbolic-link targets through [okio.Path]. POSIX hosts treat backslashes as
 * ordinary file-name characters and Git stores link targets byte-for-byte, so
 * POSIX hosts use these raw helpers instead.
 */
internal expect object OkioPlatformOps {
    /** True on POSIX hosts where `\` is an ordinary file-name character. */
    val isPosixHost: Boolean

    /** True when [fileSystem] is the host platform's ordinary filesystem. */
    fun isHostFileSystem(fileSystem: FileSystem): Boolean

    /** Returns the exact link target stored at [path]. */
    fun readSymbolicLink(path: String): String

    /** Creates a symbolic link at [linkPath] whose stored target is [target]. */
    fun createSymbolicLink(linkPath: String, target: String)

    /** Returns metadata without following a final symbolic link. */
    fun lstat(path: String): OkioRawMetadata?

    /** Returns metadata after following symbolic links. */
    fun stat(path: String): OkioRawMetadata?

    /** Returns the canonical absolute path, or null when [path] does not exist. */
    fun realpath(path: String): String?

    /** Lists direct child names of [path]. */
    fun readDirectory(path: String): List<String>

    /** Reads the complete contents of [path]. */
    fun readBytes(path: String): ByteArray

    /** Reads exactly [length] bytes starting at [offset]. */
    fun readRange(path: String, offset: Long, length: Int): ByteArray

    /**
     * Creates [path] exclusively and writes [data]. Returns false when [path]
     * already exists.
     */
    fun createFile(path: String, data: ByteArray): Boolean

    /** Creates one directory. Returns false when [path] already exists. */
    fun makeDirectory(path: String): Boolean

    /** Renames [source] to [target], replacing a file destination. */
    fun rename(source: String, target: String)

    /** Deletes a non-directory or an empty directory. */
    fun delete(path: String, directory: Boolean)
}

/**
 * A [RootedFileStore] over raw host paths for POSIX file names that contain a
 * backslash. Normal paths stay on Okio; this backend mirrors the same safety
 * checks and [FileStore] contract without ever passing raw names through
 * Okio's mixed-separator [okio.Path] parser.
 */
internal class RawPathFileStore(
    private val fileSystem: FileSystem,
    private val displayRoot: String
) : RootedFileStore {
    private val realRoot: String

    override val rootPath: String
        get() = displayRoot

    init {
        require(displayRoot.isNotEmpty()) { "file store root must not be empty" }
        if (OkioPlatformOps.lstat(displayRoot) == null) {
            ensureAbsoluteDirectories(displayRoot)
        }
        if (OkioPlatformOps.stat(displayRoot)?.isDirectory != true) {
            throw IllegalArgumentException("file store root is not a directory: $displayRoot")
        }
        realRoot = OkioPlatformOps.realpath(displayRoot) ?: displayRoot
    }

    override fun openFileStore(path: String): FileStore? = try {
        val canonical = OkioPlatformOps.realpath(path) ?: return null
        if (OkioPlatformOps.stat(canonical)?.isDirectory == true) {
            OkioFileStore(fileSystem, canonical)
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    override fun exists(path: String): Boolean =
        OkioPlatformOps.lstat(absolute(FileStorePaths.normalize(path))) != null

    override fun isDirectory(path: String): Boolean {
        val metadata = OkioPlatformOps.lstat(absolute(FileStorePaths.normalize(path)))
            ?: return false
        return metadata.isDirectory && !metadata.isSymbolicLink
    }

    override fun isFile(path: String): Boolean {
        val metadata = OkioPlatformOps.lstat(absolute(FileStorePaths.normalize(path)))
            ?: return false
        return metadata.isRegularFile && !metadata.isSymbolicLink
    }

    override fun isRegularFile(path: String): Boolean {
        val metadata = OkioPlatformOps.lstat(absolute(FileStorePaths.normalize(path)))
            ?: return false
        return metadata.isRegularFile && !metadata.isSymbolicLink
    }

    override fun isSymbolicLink(path: String): Boolean =
        OkioPlatformOps.lstat(absolute(FileStorePaths.normalize(path)))?.isSymbolicLink == true

    override fun readSymbolicLink(path: String): String {
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: throw NoSuchFileException(path)
        if (!metadata.isSymbolicLink) throw IllegalArgumentException("not a symbolic link: $path")
        return OkioPlatformOps.readSymbolicLink(target)
    }

    override fun writeSymbolicLink(path: String, target: String) {
        val relative = FileStorePaths.normalize(path)
        if (relative.isEmpty()) {
            throw IllegalArgumentException("cannot create a symbolic link at the store root")
        }
        val link = absolute(relative)
        val metadata = OkioPlatformOps.lstat(link)
        if (metadata?.isDirectory == true && !metadata.isSymbolicLink) {
            throw IOException("cannot replace a directory with a symbolic link: $path")
        }
        val parentRelative = FileStorePaths.parent(relative)
        ensureWritableRelative(parentRelative, path)
        makeDirectories(parentRelative, path)
        if (metadata != null) OkioPlatformOps.delete(link, directory = false)
        try {
            OkioPlatformOps.createSymbolicLink(link, target)
        } catch (exception: UnsupportedOperationException) {
            throw UnsupportedOperationException(
                "symbolic links are not supported on this filesystem: ${exception.message}",
                exception
            )
        }
    }

    override fun isExecutable(path: String): Boolean {
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: return false
        if (!metadata.isRegularFile || metadata.isSymbolicLink) return false
        return platformIsExecutable(target)
    }

    override fun read(path: String): ByteArray {
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        ensureReadableInsideRoot(target, path)
        return try {
            OkioPlatformOps.readBytes(target)
        } catch (_: NoSuchFileException) {
            throw NoSuchFileException(path)
        }
    }

    override fun readRange(path: String, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        require(offset <= Long.MAX_VALUE - length.toLong()) {
            "range overflows: offset=$offset, length=$length"
        }
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        ensureReadableInsideRoot(target, path)
        val metadata = OkioPlatformOps.stat(target) ?: throw NoSuchFileException(path)
        FileStorePaths.requireRange(path, offset, length, metadata.size)
        if (length == 0) return ByteArray(0)
        return try {
            OkioPlatformOps.readRange(target, offset, length)
        } catch (_: NoSuchFileException) {
            throw NoSuchFileException(path)
        }
    }

    override fun readLimited(path: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        ensureReadableInsideRoot(target, path)
        val metadata = OkioPlatformOps.stat(target) ?: throw NoSuchFileException(path)
        if (metadata.size > maxBytes) throw FileTooLargeException(path, metadata.size, maxBytes)
        val data = try {
            OkioPlatformOps.readBytes(target)
        } catch (_: NoSuchFileException) {
            throw NoSuchFileException(path)
        }
        if (data.size.toLong() > maxBytes) {
            throw FileTooLargeException(path, data.size.toLong(), maxBytes)
        }
        return data
    }

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        val relative = FileStorePaths.normalize(path)
        if (relative.isEmpty()) throw IllegalArgumentException("cannot write to the store root")
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target)
        if (metadata?.isDirectory == true && !metadata.isSymbolicLink) {
            throw IOException("cannot write to a directory: $path")
        }
        if (metadata?.isSymbolicLink == true) {
            throw IOException("refusing to write through symbolic link: $path")
        }
        val parentRelative = FileStorePaths.parent(relative)
        ensureWritableRelative(parentRelative, path)
        makeDirectories(parentRelative, path)
        val temporary = allocateTemporary(parentRelative, data)
        try {
            platformSetExecutable(temporary, executable)
            atomicMoveReplacing(temporary, target)
        } finally {
            if (OkioPlatformOps.lstat(temporary) != null) {
                try {
                    OkioPlatformOps.delete(temporary, directory = false)
                } catch (_: IOException) {
                    // Preserve the original failure.
                }
            }
        }
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        val relative = FileStorePaths.normalize(path)
        if (relative.isEmpty()) throw IllegalArgumentException("cannot create the store root")
        val target = absolute(relative)
        if (OkioPlatformOps.lstat(target) != null) return false
        val parentRelative = FileStorePaths.parent(relative)
        ensureWritableRelative(parentRelative, path)
        makeDirectories(parentRelative, path)
        val created = try {
            OkioPlatformOps.createFile(target, data)
        } catch (_: NoSuchFileException) {
            throw NoSuchFileException(path)
        }
        if (!created) return false
        try {
            platformSetExecutable(target, executable)
        } catch (failure: Throwable) {
            try {
                OkioPlatformOps.delete(target, directory = false)
            } catch (_: IOException) {
                // Preserve the original failure.
            }
            throw failure
        }
        return true
    }

    override fun mkdirs(path: String) {
        val relative = FileStorePaths.normalize(path)
        if (relative.isEmpty()) return
        val target = absolute(relative)
        if (OkioPlatformOps.lstat(target)?.isSymbolicLink == true) {
            throw IOException("cannot create a directory through a symbolic link: $path")
        }
        ensureWritableRelative(relative, path)
        makeDirectories(relative, path)
    }

    override fun list(path: String): List<FileInfo> {
        val relative = FileStorePaths.normalize(path)
        val directory = absolute(relative)
        ensureReadableInsideRoot(directory, path)
        val metadata = OkioPlatformOps.lstat(directory)
        if (metadata?.isDirectory != true || metadata.isSymbolicLink) {
            throw IllegalArgumentException("not a directory: $path")
        }
        val entries = ArrayList<FileInfo>()
        for (name in OkioPlatformOps.readDirectory(directory)) {
            if (name == "." || name == "..") continue
            val child = join(directory, name)
            val childMetadata = OkioPlatformOps.lstat(child)
            val symbolicLink = childMetadata?.isSymbolicLink == true
            val isDirectory = childMetadata?.isDirectory == true && !symbolicLink
            entries.add(
                FileInfo(
                    name = name,
                    isDirectory = isDirectory,
                    size = if (isDirectory) 0L else childMetadata?.size ?: 0L,
                    lastModified = childMetadata?.lastModified ?: 0L,
                    isSymbolicLink = symbolicLink,
                    isRegularFile = !symbolicLink && childMetadata?.isRegularFile == true
                )
            )
        }
        entries.sortBy { it.name }
        return entries
    }

    override fun delete(path: String) {
        val relative = FileStorePaths.normalize(path)
        if (relative.isEmpty()) throw IllegalArgumentException("cannot delete the store root")
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: throw NoSuchFileException(path)
        ensureWritableRelative(FileStorePaths.parent(relative), path)
        try {
            OkioPlatformOps.delete(target, directory = metadata.isDirectory && !metadata.isSymbolicLink)
        } catch (_: NoSuchFileException) {
            throw NoSuchFileException(path)
        }
    }

    override fun deleteRecursively(path: String) {
        val relative = FileStorePaths.normalize(path)
        if (relative.isEmpty()) {
            for (child in list("")) deleteRecursively(child.name)
            return
        }
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: return
        ensureWritableRelative(FileStorePaths.parent(relative), path)
        deleteTree(target, metadata)
    }

    override fun move(from: String, to: String) {
        val fromRelative = FileStorePaths.normalize(from)
        val toRelative = FileStorePaths.normalize(to)
        if (fromRelative.isEmpty() || toRelative.isEmpty()) {
            throw IllegalArgumentException("cannot move the store root")
        }
        val source = absolute(fromRelative)
        val target = absolute(toRelative)
        if (OkioPlatformOps.lstat(source) == null) throw NoSuchFileException(from)
        ensureWritableRelative(FileStorePaths.parent(fromRelative), from)
        val targetParent = FileStorePaths.parent(toRelative)
        ensureWritableRelative(targetParent, to)
        makeDirectories(targetParent, to)
        try {
            atomicMoveReplacing(source, target)
        } catch (_: NoSuchFileException) {
            throw NoSuchFileException(from)
        }
    }

    override fun size(path: String): Long {
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: throw NoSuchFileException(path)
        if (metadata.isSymbolicLink) return metadata.size
        ensureReadableInsideRoot(target, path)
        if (metadata.isDirectory) return 0L
        return metadata.size
    }

    override fun lastModified(path: String): Long {
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: throw NoSuchFileException(path)
        if (!metadata.isSymbolicLink) ensureReadableInsideRoot(target, path)
        return metadata.lastModified
    }

    override fun setExecutable(path: String, executable: Boolean) {
        val relative = FileStorePaths.normalize(path)
        val target = absolute(relative)
        val metadata = OkioPlatformOps.lstat(target) ?: throw NoSuchFileException(path)
        if (metadata.isSymbolicLink) throw IllegalArgumentException("not a regular file: $path")
        ensureReadableInsideRoot(target, path)
        platformSetExecutable(target, executable)
    }

    private fun absolute(relative: String): String = join(displayRoot, relative)

    private fun join(base: String, child: String): String = when {
        child.isEmpty() -> base
        base.endsWith("/") -> "$base$child"
        else -> "$base/$child"
    }

    private fun ensureAbsoluteDirectories(path: String) {
        if (path == "/") return
        var current = ""
        for (part in path.split('/')) {
            if (part.isEmpty()) continue
            current = "$current/$part"
            if (OkioPlatformOps.stat(current) == null) {
                OkioPlatformOps.makeDirectory(current)
            }
        }
    }

    private fun ensureWritableRelative(relative: String, displayPath: String) {
        var current = displayRoot
        if (relative.isEmpty()) return
        for (segment in relative.split('/')) {
            if (segment.isEmpty()) continue
            current = join(current, segment)
            val metadata = OkioPlatformOps.lstat(current) ?: break
            if (metadata.isSymbolicLink) {
                val linkTarget = OkioPlatformOps.readSymbolicLink(current)
                val parent = current.substringBeforeLast('/', missingDelimiterValue = "")
                val resolved = if (linkTarget.startsWith("/")) {
                    linkTarget
                } else {
                    join(if (parent.isEmpty()) "/" else parent, linkTarget)
                }
                val canonical = OkioPlatformOps.realpath(resolved)
                    ?: throw IOException("cannot resolve symbolic link in path: $current")
                if (!isWithin(canonical, realRoot)) {
                    throw IOException("symbolic link escapes the store root: $current")
                }
            } else {
                val canonical = OkioPlatformOps.realpath(current)
                    ?: throw IOException("cannot resolve symbolic link in path: $current")
                if (!isWithin(canonical, realRoot)) {
                    throw IOException("symbolic link escapes the store root: $current")
                }
            }
        }
    }

    private fun ensureReadableInsideRoot(target: String, displayPath: String) {
        OkioPlatformOps.lstat(target) ?: throw NoSuchFileException(displayPath)
        val canonical = OkioPlatformOps.realpath(target) ?: throw NoSuchFileException(displayPath)
        if (!isWithin(canonical, realRoot)) {
            throw IOException("path escapes the store root through a symbolic link: $displayPath")
        }
    }

    private fun makeDirectories(relative: String, displayPath: String) {
        if (relative.isEmpty()) return
        var current = displayRoot
        for (segment in relative.split('/')) {
            if (segment.isEmpty()) continue
            current = join(current, segment)
            val metadata = OkioPlatformOps.lstat(current)
            if (metadata == null) {
                OkioPlatformOps.makeDirectory(current)
            } else if (OkioPlatformOps.stat(current)?.isDirectory != true) {
                throw IOException("cannot create directory at $current for $displayPath")
            }
        }
    }

    private fun allocateTemporary(parentRelative: String, data: ByteArray): String {
        val parent = absolute(parentRelative)
        repeat(16) {
            val name = ".kgit-${Random.nextLong().toULong().toString(16)}.tmp"
            val candidate = join(parent, name)
            if (OkioPlatformOps.lstat(candidate) == null) {
                if (OkioPlatformOps.createFile(candidate, data)) return candidate
            }
        }
        throw IOException("could not allocate a temporary file in $parent")
    }

    private fun atomicMoveReplacing(source: String, target: String) {
        OkioPlatformOps.rename(source, target)
    }

    private fun deleteTree(target: String, metadata: OkioRawMetadata) {
        if (metadata.isDirectory && !metadata.isSymbolicLink) {
            for (name in OkioPlatformOps.readDirectory(target)) {
                if (name == "." || name == "..") continue
                val child = join(target, name)
                val childMetadata = OkioPlatformOps.lstat(child) ?: continue
                deleteTree(child, childMetadata)
            }
            OkioPlatformOps.delete(target, directory = true)
        } else {
            OkioPlatformOps.delete(target, directory = false)
        }
    }

    private fun isWithin(path: String, root: String): Boolean {
        if (path == root) return true
        val prefix = if (root.endsWith("/")) root else "$root/"
        return path.startsWith(prefix)
    }
}
