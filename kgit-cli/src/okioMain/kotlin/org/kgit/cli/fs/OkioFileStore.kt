package org.kgit.cli.fs

import okio.Buffer
import okio.FileSystem
import okio.FileNotFoundException
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileInfo
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.fs.RootedFileStore
import kotlin.random.Random

/**
 * A [RootedFileStore] over an injected Okio [FileSystem].
 *
 * JS hosts inject `NodeJsFileSystem`; Native hosts inject `FileSystem.SYSTEM`.
 * Keeping the file system as a constructor parameter lets tests use a real
 * temporary directory while the production host chooses the platform backend.
 *
 * Paths follow the common [FileStorePaths] rules exactly: relative,
 * `/`-separated, no absolute paths, no `..`, and no NUL. Symlinks are reported
 * as links, never as directories, and writes refuse to follow a link that
 * resolves outside the store root.
 */
class OkioFileStore(
    private val fileSystem: FileSystem,
    rootPath: String
) : RootedFileStore {
    private val windows: Boolean = HostPath.isWindowsPath(rootPath)
    private val displayRoot: String = HostPath.normalize(rootPath, windows)
    private val hostFileSystem: Boolean = OkioPlatformOps.isHostFileSystem(fileSystem)
    private val posixHost: Boolean = OkioPlatformOps.isPosixHost && hostFileSystem
    private val forceRawRoot: Boolean = posixHost && displayRoot.contains('\\')
    private val rawStore: RawPathFileStore by lazy(LazyThreadSafetyMode.NONE) {
        RawPathFileStore(fileSystem, displayRoot)
    }
    private val absoluteRoot: Path = displayRoot.toOkioPath()
    private val realRoot: Path

    override val rootPath: String = displayRoot

    override fun openFileStore(path: String): FileStore? = try {
        // Canonicalize through the filesystem so `..` after a symbolic link is
        // resolved in filesystem order, not lexically.
        val candidate = if (windows) path.replace('\\', '/') else path
        if (forceRawRoot || (posixHost && candidate.contains('\\'))) {
            val canonical = OkioPlatformOps.realpath(candidate) ?: return null
            return if (OkioPlatformOps.stat(canonical)?.isDirectory == true) {
                OkioFileStore(fileSystem, canonical)
            } else {
                null
            }
        }
        val canonical = fileSystem.canonicalize(candidate.toOkioPath())
        if (fileSystem.metadataOrNull(canonical)?.isDirectory == true) {
            OkioFileStore(fileSystem, canonical.toString())
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    init {
        if (forceRawRoot) {
            rawStore
            realRoot = absoluteRoot
        } else {
            if (!fileSystem.exists(absoluteRoot)) {
                fileSystem.createDirectories(absoluteRoot)
            }
            // Follow a symlinked store root (for example a `.git` link to the
            // real Git directory). Canonicalization also rejects dangling
            // links, and the target must itself be a directory.
            val followed = try {
                fileSystem.canonicalize(absoluteRoot)
            } catch (_: IOException) {
                throw IllegalArgumentException("file store root is not a directory: $rootPath")
            }
            if (fileSystem.metadataOrNull(followed)?.isDirectory != true) {
                throw IllegalArgumentException("file store root is not a directory: $rootPath")
            }
            realRoot = followed
        }
    }

    private fun usesRaw(path: String): Boolean =
        forceRawRoot || (posixHost && path.contains('\\'))

    private fun usesRawTraversal(path: String): Boolean =
        forceRawRoot || posixHost || usesRaw(path)

    override fun exists(path: String): Boolean =
        if (usesRaw(path)) rawStore.exists(path) else fileSystem.metadataOrNull(resolve(path)) != null

    override fun isDirectory(path: String): Boolean {
        if (usesRaw(path)) return rawStore.isDirectory(path)
        val metadata = fileSystem.metadataOrNull(resolve(path)) ?: return false
        return metadata.isDirectory && metadata.symlinkTarget == null
    }

    override fun isFile(path: String): Boolean {
        if (usesRaw(path)) return rawStore.isFile(path)
        val metadata = fileSystem.metadataOrNull(resolve(path)) ?: return false
        return metadata.isRegularFile && metadata.symlinkTarget == null
    }

    override fun isRegularFile(path: String): Boolean {
        if (usesRaw(path)) return rawStore.isRegularFile(path)
        val metadata = fileSystem.metadataOrNull(resolve(path)) ?: return false
        return metadata.isRegularFile && metadata.symlinkTarget == null
    }

    override fun isSymbolicLink(path: String): Boolean =
        if (usesRaw(path)) {
            rawStore.isSymbolicLink(path)
        } else {
            fileSystem.metadataOrNull(resolve(path))?.symlinkTarget != null
        }

    /**
     * Okio models paths as strings on every backend, so a link target that is
     * not valid UTF-8 cannot be recovered here. Callers that must preserve raw
     * target bytes use the platform-specific `NioFileStore` (JVM) or
     * `WasmNodeFileStore` (Node Buffer bindings) instead.
     */
    override fun readSymbolicLink(path: String): String {
        if (usesRaw(path)) return rawStore.readSymbolicLink(path)
        val target = resolve(path)
        val metadata = fileSystem.metadataOrNull(target) ?: throw NoSuchFileException(path)
        val stored = metadata.symlinkTarget
            ?: throw IllegalArgumentException("not a symbolic link: $path")
        if (OkioPlatformOps.isPosixHost) {
            return OkioPlatformOps.readSymbolicLink(target.toString())
        }
        return stored.toString()
    }

    override fun writeSymbolicLink(path: String, target: String) {
        if (usesRaw(path)) {
            rawStore.writeSymbolicLink(path, target)
            return
        }
        val link = resolve(path)
        if (link == absoluteRoot) {
            throw IllegalArgumentException("cannot create a symbolic link at the store root")
        }
        if (fileSystem.metadataOrNull(link)?.isDirectory == true) {
            throw IOException("cannot replace a directory with a symbolic link: $path")
        }
        val parent = link.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, path)
        fileSystem.createDirectories(parent)
        if (fileSystem.metadataOrNull(link) != null) {
            fileSystem.delete(link, mustExist = false)
        }
        try {
            if (OkioPlatformOps.isPosixHost) {
                OkioPlatformOps.createSymbolicLink(link.toString(), target)
            } else {
                fileSystem.createSymlink(link, target.toPath())
            }
        } catch (exception: UnsupportedOperationException) {
            throw UnsupportedOperationException(
                "symbolic links are not supported on this filesystem: ${exception.message}",
                exception
            )
        }
    }

    override fun isExecutable(path: String): Boolean {
        if (usesRaw(path)) return rawStore.isExecutable(path)
        val target = resolve(path)
        val metadata = fileSystem.metadataOrNull(target) ?: return false
        if (!metadata.isRegularFile || metadata.symlinkTarget != null) return false
        return platformIsExecutable(target.toString())
    }

    override fun read(path: String): ByteArray {
        if (usesRaw(path)) return rawStore.read(path)
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        return try {
            fileSystem.read(target) { readByteArray() }
        } catch (_: FileNotFoundException) {
            throw NoSuchFileException(path)
        }
    }

    override fun readRange(path: String, offset: Long, length: Int): ByteArray {
        if (usesRaw(path)) return rawStore.readRange(path, offset, length)
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        require(offset <= Long.MAX_VALUE - length.toLong()) {
            "range overflows: offset=$offset, length=$length"
        }
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        val handle = try {
            fileSystem.openReadOnly(target)
        } catch (_: FileNotFoundException) {
            throw NoSuchFileException(path)
        }
        try {
            val size = handle.size()
            FileStorePaths.requireRange(path, offset, length, size)
            if (length == 0) return ByteArray(0)
            val result = ByteArray(length)
            var total = 0
            while (total < length) {
                val read = handle.read(offset + total, result, total, length - total)
                if (read <= 0) {
                    throw IOException(
                        "unexpected end of file while reading $path at " +
                            "offset ${offset + total} (wanted $length bytes)"
                    )
                }
                total += read
            }
            return result
        } finally {
            handle.close()
        }
    }

    override fun readLimited(path: String, maxBytes: Long): ByteArray {
        if (usesRaw(path)) return rawStore.readLimited(path, maxBytes)
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        val source = try {
            fileSystem.source(target)
        } catch (_: FileNotFoundException) {
            throw NoSuchFileException(path)
        }
        source.buffer().use { buffered ->
            val output = Buffer()
            val limit = if (maxBytes == Long.MAX_VALUE) Long.MAX_VALUE else maxBytes + 1
            var total = 0L
            while (total < limit) {
                val read = buffered.read(output, limit - total)
                if (read <= 0L) break
                total += read
                if (total > maxBytes) {
                    throw FileTooLargeException(path, total, maxBytes)
                }
            }
            return output.readByteArray()
        }
    }

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        if (usesRaw(path)) {
            rawStore.write(path, data, executable)
            return
        }
        val target = resolve(path)
        if (target == absoluteRoot) throw IllegalArgumentException("cannot write to the store root")
        val metadata = fileSystem.metadataOrNull(target)
        if (metadata?.isDirectory == true) {
            throw IOException("cannot write to a directory: $path")
        }
        if (metadata?.symlinkTarget != null) {
            throw IOException("refusing to write through symbolic link: $path")
        }
        val parent = target.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, path)
        fileSystem.createDirectories(parent)

        val temporary = temporaryPath(parent)
        try {
            fileSystem.write(temporary) { write(data) }
            platformSetExecutable(temporary.toString(), executable)
            atomicMoveReplacing(temporary, target)
        } finally {
            if (fileSystem.metadataOrNull(temporary) != null) {
                try {
                    fileSystem.delete(temporary, mustExist = false)
                } catch (_: IOException) {
                    // Preserve the original failure.
                }
            }
        }
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        if (usesRaw(path)) return rawStore.createNew(path, data, executable)
        val target = resolve(path)
        if (target == absoluteRoot) throw IllegalArgumentException("cannot create the store root")
        if (fileSystem.metadataOrNull(target) != null) return false
        val parent = target.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, path)
        fileSystem.createDirectories(parent)

        val sink = try {
            fileSystem.sink(target, mustCreate = true)
        } catch (exception: IOException) {
            // A competing creator may have won between the metadata check and
            // O_EXCL. Report ownership, not an error, in that case.
            if (fileSystem.metadataOrNull(target) != null) return false
            throw exception
        }
        try {
            sink.buffer().use { it.write(data) }
            platformSetExecutable(target.toString(), executable)
        } catch (failure: Throwable) {
            try {
                fileSystem.delete(target, mustExist = false)
            } catch (_: IOException) {
                // Preserve the original failure.
            }
            throw failure
        }
        return true
    }

    override fun mkdirs(path: String) {
        if (usesRaw(path)) {
            rawStore.mkdirs(path)
            return
        }
        val target = resolve(path)
        if (target == absoluteRoot) return
        if (fileSystem.metadataOrNull(target)?.symlinkTarget != null) {
            throw IOException("cannot create a directory through a symbolic link: $path")
        }
        ensureWritablePathInsideRoot(target, path)
        try {
            fileSystem.createDirectories(target)
        } catch (_: FileNotFoundException) {
            throw NoSuchFileException(path)
        }
    }

    override fun list(path: String): List<FileInfo> {
        if (usesRawTraversal(path)) return rawStore.list(path)
        val directory = resolve(path)
        ensureReadableInsideRoot(directory, path)
        if (fileSystem.metadataOrNull(directory)?.isDirectory != true) {
            throw IllegalArgumentException("not a directory: $path")
        }
        val entries = ArrayList<FileInfo>()
        for (entry in fileSystem.list(directory)) {
            val name = entry.name
            if (name == "." || name == "..") continue
            val metadata = fileSystem.metadataOrNull(entry)
            val symbolicLink = metadata?.symlinkTarget != null
            val isDirectory = metadata?.isDirectory == true && !symbolicLink
            entries.add(
                FileInfo(
                    name = name,
                    isDirectory = isDirectory,
                    size = if (isDirectory) 0L else metadata?.size ?: 0L,
                    lastModified = metadata?.lastModifiedAtMillis ?: 0L,
                    isSymbolicLink = symbolicLink,
                    isRegularFile = !symbolicLink && metadata?.isRegularFile == true
                )
            )
        }
        entries.sortBy { it.name }
        return entries
    }

    override fun delete(path: String) {
        if (usesRaw(path)) {
            rawStore.delete(path)
            return
        }
        val target = resolve(path)
        if (target == absoluteRoot) throw IllegalArgumentException("cannot delete the store root")
        if (fileSystem.metadataOrNull(target) == null) throw NoSuchFileException(path)
        ensureWritablePathInsideRoot(target.parent ?: absoluteRoot, path)
        try {
            fileSystem.delete(target, mustExist = true)
        } catch (_: FileNotFoundException) {
            throw NoSuchFileException(path)
        }
    }

    override fun deleteRecursively(path: String) {
        if (usesRawTraversal(path)) {
            rawStore.deleteRecursively(path)
            return
        }
        val target = resolve(path)
        if (target == absoluteRoot) {
            for (child in list("")) deleteRecursively(child.name)
            return
        }
        if (fileSystem.metadataOrNull(target) == null) return
        ensureWritablePathInsideRoot(target.parent ?: absoluteRoot, path)
        fileSystem.deleteRecursively(target, mustExist = false)
    }

    override fun move(from: String, to: String) {
        if (usesRaw(from) || usesRaw(to)) {
            rawStore.move(from, to)
            return
        }
        val source = resolve(from)
        val target = resolve(to)
        if (source == absoluteRoot || target == absoluteRoot) {
            throw IllegalArgumentException("cannot move the store root")
        }
        if (fileSystem.metadataOrNull(source) == null) throw NoSuchFileException(from)
        ensureWritablePathInsideRoot(source.parent ?: absoluteRoot, from)
        val parent = target.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, to)
        fileSystem.createDirectories(parent)
        atomicMoveReplacing(source, target)
    }

    override fun size(path: String): Long {
        if (usesRaw(path)) return rawStore.size(path)
        val target = resolve(path)
        val metadata = fileSystem.metadataOrNull(target) ?: throw NoSuchFileException(path)
        if (metadata.symlinkTarget != null) return metadata.size ?: 0L
        ensureReadableInsideRoot(target, path)
        if (metadata.isDirectory) return 0L
        return metadata.size ?: 0L
    }

    override fun lastModified(path: String): Long {
        if (usesRaw(path)) return rawStore.lastModified(path)
        val target = resolve(path)
        val metadata = fileSystem.metadataOrNull(target) ?: throw NoSuchFileException(path)
        if (metadata.symlinkTarget == null) ensureReadableInsideRoot(target, path)
        return metadata.lastModifiedAtMillis ?: 0L
    }

    override fun setExecutable(path: String, executable: Boolean) {
        if (usesRaw(path)) {
            rawStore.setExecutable(path, executable)
            return
        }
        val target = resolve(path)
        val metadata = fileSystem.metadataOrNull(target) ?: throw NoSuchFileException(path)
        if (metadata.symlinkTarget != null) {
            throw IllegalArgumentException("not a regular file: $path")
        }
        ensureReadableInsideRoot(target, path)
        platformSetExecutable(target.toString(), executable)
    }

    private fun resolve(path: String): Path {
        val canonical = FileStorePaths.normalize(path)
        return if (canonical.isEmpty()) absoluteRoot else absoluteRoot / canonical
    }

    private fun temporaryPath(parent: Path): Path {
        repeat(16) {
            val candidate = parent / ".kgit-${Random.nextLong().toULong().toString(16)}.tmp"
            if (fileSystem.metadataOrNull(candidate) == null) return candidate
        }
        throw IOException("could not allocate a temporary file in $parent")
    }

    private fun atomicMoveReplacing(source: Path, target: Path) {
        try {
            fileSystem.atomicMove(source, target)
        } catch (first: IOException) {
            val targetMetadata = try {
                fileSystem.metadataOrNull(target)
            } catch (_: IOException) {
                null
            } ?: throw first
            // Never replace a real directory, empty or not.
            if (targetMetadata.isDirectory && targetMetadata.symlinkTarget == null) throw first
            val sourceMetadata = try {
                fileSystem.metadataOrNull(source)
            } catch (_: IOException) {
                null
            } ?: throw first
            if (sourceMetadata.isDirectory && sourceMetadata.symlinkTarget == null) throw first
            // Only a same-parent destination conflict is safe to retry by
            // removing the file being replaced. Cross-device moves, permission
            // failures and a vanished source must leave the target intact.
            if (source.parent != target.parent) throw first
            if (!isReplaceConflict(first)) throw first
            try {
                fileSystem.delete(target, mustExist = false)
            } catch (_: IOException) {
                throw first
            }
            try {
                fileSystem.atomicMove(source, target)
            } catch (_: IOException) {
                throw first
            }
        }
    }

    private fun isReplaceConflict(failure: IOException): Boolean {
        val message = buildString {
            append(failure.message ?: "")
            failure.cause?.let { append(' ').append(it.message ?: "") }
        }.lowercase()
        val notAConflict = listOf(
            "eacces", "eperm", "access is denied", "permission denied", "permission",
            "exdev", "cross-device", "cross device", "enoent", "no such file",
            "enotdir", "not a directory", "enotempty", "directory not empty",
            "eisdir", "is a directory", "enospc", "no space", "disk full",
            "input/output", "eio"
        )
        if (notAConflict.any { it in message }) return false
        return listOf(
            "eexist", "already exists", "file exists", "error_already_exists",
            "error_file_exists", "conflict", "target exists"
        ).any { it in message }
    }

    /**
     * Verifies that [path] and every existing ancestor up to the root stay
     * inside the canonical store root when symbolic links are followed.
     */
    private fun ensureWritablePathInsideRoot(path: Path, displayPath: String) {
        if (!isWithin(path, absoluteRoot)) {
            throw IllegalArgumentException("path escapes the store root: $displayPath")
        }
        var current = absoluteRoot
        val relative = try {
            path.relativeTo(absoluteRoot)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("path escapes the store root: $displayPath")
        }
        for (component in relative.segments) {
            current = current / component
            val metadata = fileSystem.metadataOrNull(current) ?: break
            val linkTarget = metadata.symlinkTarget
            val resolved = if (linkTarget != null) {
                val parent = current.parent ?: absoluteRoot
                if (linkTarget.isAbsolute) linkTarget else parent / linkTarget
            } else {
                current
            }
            val canonical = try {
                fileSystem.canonicalize(resolved)
            } catch (_: IOException) {
                throw IOException("cannot resolve symbolic link in path: $current")
            }
            if (!isWithin(canonical, realRoot)) {
                throw IOException("symbolic link escapes the store root: $current")
            }
        }
    }

    private fun ensureReadableInsideRoot(target: Path, displayPath: String) {
        if (fileSystem.metadataOrNull(target) == null) throw NoSuchFileException(displayPath)
        val canonical = try {
            fileSystem.canonicalize(target)
        } catch (_: FileNotFoundException) {
            throw NoSuchFileException(displayPath)
        }
        if (!isWithin(canonical, realRoot)) {
            throw IOException("path escapes the store root through a symbolic link: $displayPath")
        }
    }

    private fun isWithin(path: Path, root: Path): Boolean =
        HostPath.pathStartsWith(path.toString(), root.toString(), windows)
}

/**
 * Converts a normalized host path string to an Okio [Path] without letting
 * Okio collapse a UNC `//server/share` prefix into `/server/share`.
 */
internal fun String.toOkioPath(): Path =
    if (startsWith("//")) replace('/', '\\').toPath() else toPath()
