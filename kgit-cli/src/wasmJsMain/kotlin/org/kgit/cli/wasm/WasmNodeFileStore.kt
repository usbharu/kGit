package org.kgit.cli.wasm

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileInfo
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.fs.decodeSymbolicLinkTarget
import org.kgit.core.fs.RootedFileStore
import org.kgit.cli.fs.HostPath

/**
 * A [RootedFileStore] over synchronous Node `fs` calls.
 *
 * This is the Wasm counterpart of `OkioFileStore`: paths are relative,
 * `/`-separated, lexically confined to [rootPath], and symbolic links are
 * reported without being followed. Node's `lstat`/`readlink`/`symlink` are used
 * directly because Okio has no wasmJs `okio-nodefilesystem` variant.
 *
 * Writes are atomic (`temp file + rename`) and parents are created on demand.
 * Reads canonicalize existing paths so a link inside the store cannot expose
 * files outside the root. The same check-then-use window as the JVM/Okio
 * backends remains for concurrent link swaps.
 */
class WasmNodeFileStore(rootPath: String) : RootedFileStore {
    private val windows: Boolean = nodePlatform() == "win32"
    override val rootPath: String = HostPath.normalize(rootPath, windows).let {
        if (HostPath.isAbsolute(it, windows)) it else HostPath.resolve(nodeCwd(), it, windows)
    }
    private val realRoot: String

    override fun openFileStore(path: String): FileStore? = try {
        // stat (not lstat) and realpath follow symbolic links, matching the JVM
        // and Okio stores.
        val metadata = decodeNodeMetadataOrNull(path, nodeStat(path))
        if (metadata?.isDirectory == true) {
            WasmNodeFileStore(realpathOrSelf(path))
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    init {
        if (rootPath.isEmpty()) throw IllegalArgumentException("file store root must not be empty")
        if (!existsAbsolute(this.rootPath)) {
            decodeNodeUnit(this.rootPath, nodeMkdirs(this.rootPath))
        }
        // Follow symbolic links so a `.git` symlink to a real directory opens,
        // matching the JVM/Okio stores. Dangling links and links to files are
        // still rejected because the followed target must be a directory.
        val metadata = decodeNodeMetadataOrNull(this.rootPath, nodeStat(this.rootPath))
            ?: throw IllegalArgumentException("file store root does not exist: $rootPath")
        if (!metadata.isDirectory) {
            throw IllegalArgumentException("file store root is not a directory: $rootPath")
        }
        realRoot = realpathOrSelf(this.rootPath)
    }

    override fun exists(path: String): Boolean =
        decodeNodeMetadataOrNull(path, nodeLstat(resolve(path))) != null

    override fun isDirectory(path: String): Boolean =
        decodeNodeMetadataOrNull(path, nodeLstat(resolve(path)))?.isDirectory == true

    override fun isFile(path: String): Boolean =
        decodeNodeMetadataOrNull(path, nodeLstat(resolve(path)))?.isFile == true

    override fun isRegularFile(path: String): Boolean {
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(resolve(path)))
            ?: return false
        // lstat reports S_IFREG for regular files. The type field already
        // excludes FIFOs, sockets and device nodes, but checking the mode bits
        // keeps the answer correct even if a platform maps every entry to the
        // generic "file" type.
        val kind = metadata.mode and MODE_TYPE_MASK
        return metadata.isFile && (kind == MODE_REGULAR || kind == 0)
    }

    override fun isSymbolicLink(path: String): Boolean =
        decodeNodeMetadataOrNull(path, nodeLstat(resolve(path)))?.isSymbolicLink == true

    override fun readSymbolicLink(path: String): String =
        decodeSymbolicLinkTarget(readSymbolicLinkBytes(path))

    override fun readSymbolicLinkBytes(path: String): ByteArray {
        val target = resolve(path)
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(target))
            ?: throw NoSuchFileException(path)
        if (!metadata.isSymbolicLink) {
            throw IllegalArgumentException("not a symbolic link: $path")
        }
        return decodeNodeBytes(path, nodeReadSymbolicLink(target))
    }

    override fun writeSymbolicLink(path: String, target: String) {
        writeSymbolicLinkBytes(path, target.encodeToByteArray())
    }

    override fun writeSymbolicLinkBytes(path: String, target: ByteArray) {
        val canonical = FileStorePaths.normalize(path)
        val link = resolveCanonical(canonical)
        if (link == rootPath) {
            throw IllegalArgumentException("cannot create a symbolic link at the store root")
        }
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(link))
        if (metadata?.isDirectory == true) {
            throw NodeFileSystemException(
                "cannot replace a directory with a symbolic link: $path"
            )
        }
        ensureWritablePathInsideRoot(
            resolveCanonical(FileStorePaths.parent(canonical)),
            path
        )
        val result = try {
            nodeWriteSymbolicLinkBytes(link, encodeBytes(target))
        } catch (failure: Throwable) {
            throw UnsupportedOperationException(
                "symbolic links are not supported on this filesystem: ${failure.message}",
                failure
            )
        }
        val error = nodeError(result)
        if (error != null) {
            if (error.code == "EPERM" || error.code == "EACCES" ||
                error.code == "ENOSYS" || error.code == "ENOTSUP" ||
                error.code == "EINVAL"
            ) {
                throw UnsupportedOperationException(
                    "symbolic links are not supported on this filesystem: " +
                        "${error.code}: ${error.message}"
                )
            }
        }
        decodeNodeUnit(path, result)
    }

    override fun isExecutable(path: String): Boolean {
        if (windows) return false
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(resolve(path))) ?: return false
        if (!metadata.isFile) return false
        return metadata.mode and 0x40 != 0 // 0o100: owner execute bit
    }

    override fun read(path: String): ByteArray {
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        return decodeNodeBytes(path, nodeReadFile(target))
    }

    override fun readRange(path: String, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        require(offset <= Long.MAX_VALUE - length.toLong()) {
            "range overflows: offset=$offset, length=$length"
        }
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        val encoded = nodeReadRange(target, offset.toString(), length)
        val error = nodeError(encoded)
        if (error != null) {
            if (isMissingNodeError(error)) throw NoSuchFileException(path)
            if (error.code == "ERANGE") throw IllegalArgumentException(error.message)
            throw NodeFileSystemException("${error.code}: ${error.message}")
        }
        return decodeNodeBytes(path, encoded)
    }

    override fun readLimited(path: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        return decodeNodeLimitedBytes(
            path,
            maxBytes,
            nodeReadFileLimited(target, maxBytes.toString())
        )
    }

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        val canonical = FileStorePaths.normalize(path)
        val target = resolveCanonical(canonical)
        if (target == rootPath) {
            throw IllegalArgumentException("cannot write to the store root")
        }
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(target))
        if (metadata?.isDirectory == true) {
            throw NodeFileSystemException("cannot write to a directory: $path")
        }
        if (metadata?.isSymbolicLink == true) {
            throw NodeFileSystemException("refusing to write through symbolic link: $path")
        }
        val parent = FileStorePaths.parent(canonical)
        ensureWritablePathInsideRoot(resolveCanonical(parent), path)
        val effectiveExecutable = executable && !windows
        decodeNodeUnit(
            path,
            nodeWriteFileAtomic(target, encodeBytes(data), effectiveExecutable)
        )
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        val canonical = FileStorePaths.normalize(path)
        val target = resolveCanonical(canonical)
        if (target == rootPath) {
            throw IllegalArgumentException("cannot create the store root")
        }
        if (decodeNodeMetadataOrNull(path, nodeLstat(target)) != null) return false
        val parent = FileStorePaths.parent(canonical)
        ensureWritablePathInsideRoot(resolveCanonical(parent), path)
        val effectiveExecutable = executable && !windows
        return decodeNodeCreate(
            path,
            nodeCreateNew(target, encodeBytes(data), effectiveExecutable)
        )
    }

    override fun mkdirs(path: String) {
        val canonical = FileStorePaths.normalize(path)
        val target = resolveCanonical(canonical)
        if (target == rootPath) return
        if (decodeNodeMetadataOrNull(path, nodeLstat(target))?.isSymbolicLink == true) {
            throw NodeFileSystemException(
                "cannot create a directory through a symbolic link: $path"
            )
        }
        ensureWritablePathInsideRoot(target, path)
        decodeNodeUnit(path, nodeMkdirs(target))
    }

    override fun list(path: String): List<FileInfo> {
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(target))
            ?: throw NoSuchFileException(path)
        if (!metadata.isDirectory) throw IllegalArgumentException("not a directory: $path")
        val encoded = nodeListDirectory(target)
        if (encoded.startsWith(NODE_FS_ERROR_PREFIX)) {
            throwNodeError(path, encoded)
        }
        if (!encoded.startsWith("L|")) {
            throw NodeFileSystemException("unexpected Node list result: $encoded")
        }
        val body = encoded.substring(2)
        if (body.isEmpty()) return emptyList()
        val entries = ArrayList<FileInfo>()
        for (record in body.split('\n')) {
            val fields = record.split('|')
            if (fields.size != 4) {
                throw NodeFileSystemException("unexpected Node list record: $record")
            }
            val type = fields[1].toIntOrNull() ?: NodeMetadata.TYPE_OTHER
            val size = fields[2].toLongOrNull() ?: 0L
            val lastModified = fields[3].toLongOrNull() ?: 0L
            val isDirectory = type == NodeMetadata.TYPE_DIRECTORY
            entries.add(
                FileInfo(
                    name = nodeNameFromBase64(fields[0]),
                    isDirectory = isDirectory,
                    size = if (isDirectory) 0L else size,
                    lastModified = lastModified,
                    isSymbolicLink = type == NodeMetadata.TYPE_SYMLINK,
                    isRegularFile = type == NodeMetadata.TYPE_FILE
                )
            )
        }
        entries.sortBy { it.name }
        return entries
    }

    override fun delete(path: String) {
        val canonical = FileStorePaths.normalize(path)
        val target = resolveCanonical(canonical)
        if (target == rootPath) throw IllegalArgumentException("cannot delete the store root")
        if (decodeNodeMetadataOrNull(path, nodeLstat(target)) == null) {
            throw NoSuchFileException(path)
        }
        ensureWritablePathInsideRoot(
            resolveCanonical(FileStorePaths.parent(canonical)),
            path
        )
        decodeNodeUnit(path, nodeDelete(target))
    }

    override fun deleteRecursively(path: String) {
        val canonical = FileStorePaths.normalize(path)
        val target = resolveCanonical(canonical)
        if (target == rootPath) {
            for (child in list("")) deleteRecursively(child.name)
            return
        }
        if (decodeNodeMetadataOrNull(path, nodeLstat(target)) == null) return
        ensureWritablePathInsideRoot(
            resolveCanonical(FileStorePaths.parent(canonical)),
            path
        )
        decodeNodeUnit(path, nodeDeleteRecursively(target))
    }

    override fun move(from: String, to: String) {
        val sourceCanonical = FileStorePaths.normalize(from)
        val targetCanonical = FileStorePaths.normalize(to)
        val source = resolveCanonical(sourceCanonical)
        val target = resolveCanonical(targetCanonical)
        if (source == rootPath || target == rootPath) {
            throw IllegalArgumentException("cannot move the store root")
        }
        if (decodeNodeMetadataOrNull(from, nodeLstat(source)) == null) {
            throw NoSuchFileException(from)
        }
        ensureWritablePathInsideRoot(
            resolveCanonical(FileStorePaths.parent(sourceCanonical)),
            from
        )
        ensureWritablePathInsideRoot(
            resolveCanonical(FileStorePaths.parent(targetCanonical)),
            to
        )
        decodeNodeUnit(to, nodeMove(source, target, replaceExisting = true))
    }

    override fun size(path: String): Long {
        val target = resolve(path)
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(target))
            ?: throw NoSuchFileException(path)
        if (metadata.isSymbolicLink) return metadata.size
        ensureReadableInsideRoot(target, path)
        return if (metadata.isDirectory) 0L else metadata.size
    }

    override fun lastModified(path: String): Long {
        val target = resolve(path)
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(target))
            ?: throw NoSuchFileException(path)
        if (!metadata.isSymbolicLink) ensureReadableInsideRoot(target, path)
        return metadata.lastModified
    }

    override fun setExecutable(path: String, executable: Boolean) {
        val target = resolve(path)
        val metadata = decodeNodeMetadataOrNull(path, nodeLstat(target))
            ?: throw NoSuchFileException(path)
        if (metadata.isSymbolicLink || !metadata.isFile) {
            throw IllegalArgumentException("not a regular file: $path")
        }
        ensureReadableInsideRoot(target, path)
        // Windows has no executable mode bits, but the target must still be
        // validated like any other platform before this becomes a no-op.
        if (windows) return
        decodeNodeUnit(path, nodeSetExecutable(target, executable))
    }

    private fun resolve(path: String): String = resolveCanonical(FileStorePaths.normalize(path))

    private fun resolveCanonical(canonical: String): String =
        if (canonical.isEmpty()) rootPath else HostPath.resolve(rootPath, canonical, windows)

    private fun existsAbsolute(path: String): Boolean =
        decodeNodeMetadataOrNull(path, nodeLstat(path)) != null

    private fun realpathOrSelf(path: String): String {
        val encoded = nodeRealpath(path)
        val error = nodeError(encoded)
        if (error != null) return path
        if (!encoded.startsWith("P|")) {
            throw NodeFileSystemException("unexpected Node realpath result: $encoded")
        }
        return encoded.substring(2)
    }

    /**
     * Verifies that [path] and every existing ancestor stay inside the canonical
     * store root when symbolic links are followed.
     */
    private fun ensureWritablePathInsideRoot(path: String, displayPath: String) {
        if (!HostPath.pathStartsWith(path, rootPath, windows)) {
            throw IllegalArgumentException("path escapes the store root: $displayPath")
        }
        val relative = HostPath.relativePath(rootPath, path, windows)
        var current = rootPath
        for (component in relative.split('/')) {
            if (component.isEmpty() || component == ".") continue
            current = HostPath.resolve(current, component, windows)
            val metadata = decodeNodeMetadataOrNull(current, nodeLstat(current)) ?: break
            if (metadata.isSymbolicLink) {
                val encoded = nodeRealpath(current)
                val error = nodeError(encoded)
                if (error != null) {
                    throw NodeFileSystemException(
                        "cannot resolve symbolic link $current: ${error.code}: ${error.message}"
                    )
                }
                if (!encoded.startsWith("P|")) {
                    throw NodeFileSystemException(
                        "unexpected Node realpath result: $encoded"
                    )
                }
                val resolved = encoded.substring(2)
                if (!HostPath.pathStartsWith(resolved, realRoot, windows)) {
                    throw NodeFileSystemException(
                        "symbolic link escapes the store root: $current"
                    )
                }
            }
        }
    }

    private fun ensureReadableInsideRoot(target: String, displayPath: String) {
        if (!existsAbsolute(target)) throw NoSuchFileException(displayPath)
        val encoded = nodeRealpath(target)
        val error = nodeError(encoded)
        if (error != null) {
            if (isMissingNodeError(error)) throw NoSuchFileException(displayPath)
            throw NodeFileSystemException("${error.code}: ${error.message}")
        }
        if (!encoded.startsWith("P|")) {
            throw NodeFileSystemException("unexpected Node realpath result: $encoded")
        }
        val resolved = encoded.substring(2)
        if (!HostPath.pathStartsWith(resolved, realRoot, windows)) {
            throw NodeFileSystemException(
                "path escapes the store root through a symbolic link: $displayPath"
            )
        }
    }
}

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private fun encodeBytes(data: ByteArray): String =
    kotlin.io.encoding.Base64.encode(data)

private const val MODE_TYPE_MASK = 0xF000
private const val MODE_REGULAR = 0x8000
