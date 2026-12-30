package org.kgit.core.fs

import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException as KgitNoSuchFileException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.nio.file.NoSuchFileException as JavaNoSuchFileException

/**
 * A [FileStore] backed by `java.nio.file`.
 *
 * The constructor creates [root] when necessary. All paths are validated by the
 * shared [FileStorePaths] rules, and operations refuse to write through symbolic
 * links that resolve outside the store root. Writes use a temporary file in the
 * destination directory followed by an atomic rename where the filesystem
 * supports it.
 */
class NioFileStore(val root: Path) : RootedFileStore {
    private val absoluteRoot: Path = root.toAbsolutePath().normalize()
    private val realRoot: Path

    override val rootPath: String get() = absoluteRoot.toString()

    override fun openFileStore(path: String): FileStore? = try {
        // toRealPath resolves symbolic links and `..` in filesystem order, which
        // is required for alternate paths such as `/a/link/../objects`.
        val candidate = Path.of(path).toRealPath()
        if (Files.isDirectory(candidate)) NioFileStore(candidate) else null
    } catch (_: Exception) {
        null
    }

    init {
        if (!Files.exists(absoluteRoot)) {
            Files.createDirectories(absoluteRoot)
        }
        if (!Files.isDirectory(absoluteRoot)) {
            throw IllegalArgumentException("file store root is not a directory: $absoluteRoot")
        }
        realRoot = absoluteRoot.toRealPath()
    }

    override fun exists(path: String): Boolean =
        Files.exists(resolve(path), LinkOption.NOFOLLOW_LINKS)

    override fun isDirectory(path: String): Boolean =
        Files.isDirectory(resolve(path), LinkOption.NOFOLLOW_LINKS)

    override fun isFile(path: String): Boolean =
        Files.isRegularFile(resolve(path), LinkOption.NOFOLLOW_LINKS)

    override fun isRegularFile(path: String): Boolean =
        Files.isRegularFile(resolve(path), LinkOption.NOFOLLOW_LINKS)

    override fun isSymbolicLink(path: String): Boolean =
        Files.isSymbolicLink(resolve(path))

    override fun readSymbolicLink(path: String): String =
        decodeSymbolicLinkTarget(readSymbolicLinkBytes(path))

    override fun readSymbolicLinkBytes(path: String): ByteArray {
        val target = resolve(path)
        if (!Files.isSymbolicLink(target)) {
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw KgitNoSuchFileException(path)
            }
            throw IllegalArgumentException("not a symbolic link: $path")
        }
        val link = try {
            Files.readSymbolicLink(target)
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
        return symbolicLinkTargetBytes(link)
    }

    override fun writeSymbolicLink(path: String, target: String) {
        writeSymbolicLinkBytes(path, target.encodeToByteArray())
    }

    override fun writeSymbolicLinkBytes(path: String, target: ByteArray) {
        val link = resolve(path)
        if (link == absoluteRoot) {
            throw IllegalArgumentException("cannot create a symbolic link at the store root")
        }
        if (Files.isDirectory(link, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("cannot replace a directory with a symbolic link: $path")
        }
        val parent = link.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, path)
        Files.createDirectories(parent)
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(link)
        }
        try {
            Files.createSymbolicLink(link, symbolicLinkTargetPath(target))
        } catch (exception: UnsupportedOperationException) {
            throw UnsupportedOperationException(
                "symbolic links are not supported on this filesystem: ${exception.message}",
                exception
            )
        }
    }

    override fun isExecutable(path: String): Boolean {
        val target = resolve(path)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return false
        try {
            val view = Files.getFileAttributeView(
                target,
                PosixFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            if (view != null) {
                // Git's index mode only considers the owner execute bit
                // (`mode & 0100`), not the group/other bits.
                return PosixFilePermission.OWNER_EXECUTE in
                    view.readAttributes().permissions()
            }
        } catch (_: UnsupportedOperationException) {
            // Fall through to the java.io fallback.
        }
        return Files.isExecutable(target)
    }

    override fun read(path: String): ByteArray {
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        return try {
            Files.readAllBytes(target)
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
    }

    override fun readRange(path: String, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        require(offset <= Long.MAX_VALUE - length.toLong()) {
            "range overflows: offset=$offset, length=$length"
        }
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)
        if (Files.isDirectory(target)) {
            throw IllegalArgumentException("not a file: $path")
        }
        try {
            FileChannel.open(target, StandardOpenOption.READ).use { channel ->
                val size = channel.size()
                FileStorePaths.requireRange(path, offset, length, size)
                if (length == 0) return ByteArray(0)
                val result = ByteArray(length)
                channel.position(offset)
                var total = 0
                while (total < length) {
                    val read = channel.read(ByteBuffer.wrap(result, total, length - total))
                    if (read < 0) {
                        throw IOException(
                            "unexpected end of file while reading $path at " +
                                "offset ${offset + total} (wanted $length bytes)"
                        )
                    }
                    total += read
                }
                return result
            }
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
    }

    override fun readLimited(path: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val target = resolve(path)
        ensureReadableInsideRoot(target, path)

        // Read from the same open stream so a concurrent rewrite cannot make us
        // allocate an unbounded array after a separate size check. At most one
        // byte beyond the limit is consumed, which is enough to prove overflow.
        val bytesAllowed = if (maxBytes == Long.MAX_VALUE) Long.MAX_VALUE else maxBytes + 1
        val output = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0L
        try {
            Files.newInputStream(target).use { stream ->
                while (total < bytesAllowed) {
                    val wanted = minOf(chunk.size.toLong(), bytesAllowed - total).toInt()
                    val read = stream.read(chunk, 0, wanted)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw FileTooLargeException(path, total, maxBytes)
                    output.write(chunk, 0, read)
                }
            }
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
        return output.toByteArray()
    }

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        val target = resolve(path)
        if (target == absoluteRoot) throw IllegalArgumentException("cannot write to the store root")
        if (Files.isDirectory(target)) {
            throw IOException("cannot write to a directory: $path")
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(target)) {
            throw IOException("refusing to write through symbolic link: $path")
        }

        val parent = target.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, path)
        Files.createDirectories(parent)

        var temporary: Path? = null
        try {
            temporary = writeTemporaryFile(parent, data)
            applyPermissions(temporary, executable)
            try {
                Files.move(
                    temporary,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary?.let {
                try {
                    Files.deleteIfExists(it)
                } catch (_: IOException) {
                    // Preserve the original failure when cleanup also fails.
                }
            }
        }
    }

    /**
     * Writes [data] to a fresh temporary file in [parent].
     *
     * `Files.createTempFile` requests mode 0600 on POSIX, which ignores the
     * process umask and makes every written file private. Creating the file
     * with `CREATE_NEW` uses the filesystem default (`0666 & ~umask`), which
     * matches how Git creates working-tree and metadata files.
     */
    private fun writeTemporaryFile(parent: Path, data: ByteArray): Path {
        while (true) {
            val candidate = parent.resolve(".kgit-${UUID.randomUUID()}.tmp")
            val stream = try {
                Files.newOutputStream(
                    candidate,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
                )
            } catch (_: FileAlreadyExistsException) {
                continue
            }
            try {
                stream.use { it.write(data) }
                return candidate
            } catch (exception: Throwable) {
                try {
                    Files.deleteIfExists(candidate)
                } catch (_: IOException) {
                    // Preserve the original write failure.
                }
                throw exception
            }
        }
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        val target = resolve(path)
        if (target == absoluteRoot) throw IllegalArgumentException("cannot create the store root")
        if (Files.isDirectory(target)) return false
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(target)) {
            return false
        }

        val parent = target.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, path)
        Files.createDirectories(parent)

        val stream = try {
            Files.newOutputStream(
                target,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            )
        } catch (_: FileAlreadyExistsException) {
            return false
        }
        try {
            stream.use { it.write(data) }
            applyPermissions(target, executable)
        } catch (exception: Throwable) {
            // Only the file this call just created is removed; a competing
            // owner can never reach this branch because CREATE_NEW failed.
            try {
                Files.deleteIfExists(target)
            } catch (_: IOException) {
                // Preserve the original failure.
            }
            throw exception
        }
        return true
    }

    override fun mkdirs(path: String) {
        val target = resolve(path)
        if (Files.isSymbolicLink(target)) {
            throw IOException("cannot create a directory through a symbolic link: $path")
        }
        ensureWritablePathInsideRoot(target, path)
        try {
            Files.createDirectories(target)
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
    }

    override fun list(path: String): List<FileInfo> {
        val directory = resolve(path)
        if (!Files.exists(directory)) throw KgitNoSuchFileException(path)
        if (!Files.isDirectory(directory)) throw IllegalArgumentException("not a directory: $path")
        ensureReadableInsideRoot(directory, path)

        val entries = ArrayList<FileInfo>()
        Files.newDirectoryStream(directory).use { stream ->
            for (entry in stream) {
                val name = entry.fileName.toString()
                if (name == "." || name == "..") continue
                val symbolicLink = Files.isSymbolicLink(entry)
                val isDirectory = !symbolicLink && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)
                val attributes = try {
                    Files.readAttributes(
                        entry,
                        BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS
                    )
                } catch (_: IOException) {
                    null
                }
                val size = if (isDirectory) 0L else attributes?.size() ?: 0L
                val modified = attributes?.lastModifiedTime()?.toMillis() ?: 0L
                entries.add(
                    FileInfo(
                        name = name,
                        isDirectory = isDirectory,
                        size = size,
                        lastModified = modified,
                        isSymbolicLink = symbolicLink,
                        isRegularFile = !symbolicLink && attributes?.isRegularFile == true
                    )
                )
            }
        }
        entries.sortBy { it.name }
        return entries
    }

    override fun delete(path: String) {
        val target = resolve(path)
        if (target == absoluteRoot) throw IllegalArgumentException("cannot delete the store root")
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw KgitNoSuchFileException(path)
        }
        ensureWritablePathInsideRoot(target.parent ?: absoluteRoot, path)
        try {
            Files.delete(target)
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
    }

    override fun deleteRecursively(path: String) {
        val target = resolve(path)
        if (target == absoluteRoot) {
            val children = Files.newDirectoryStream(absoluteRoot).use { stream ->
                stream.map { it.fileName.toString() }
            }
            for (child in children) deleteRecursively(child)
            return
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return
        ensureWritablePathInsideRoot(target.parent ?: absoluteRoot, path)

        Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(directory: Path, exception: IOException?): FileVisitResult {
                if (exception != null) throw exception
                Files.deleteIfExists(directory)
                return FileVisitResult.CONTINUE
            }
        })
    }

    override fun move(from: String, to: String) {
        val source = resolve(from)
        val target = resolve(to)
        if (source == absoluteRoot || target == absoluteRoot) {
            throw IllegalArgumentException("cannot move the store root")
        }
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
            throw KgitNoSuchFileException(from)
        }
        ensureWritablePathInsideRoot(source.parent ?: absoluteRoot, from)
        val parent = target.parent ?: absoluteRoot
        ensureWritablePathInsideRoot(parent, to)
        Files.createDirectories(parent)
        try {
            Files.move(
                source,
                target,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun size(path: String): Long {
        val target = resolve(path)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw KgitNoSuchFileException(path)
        }
        if (Files.isSymbolicLink(target)) {
            return try {
                Files.readAttributes(
                    target,
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS
                ).size()
            } catch (exception: JavaNoSuchFileException) {
                throw KgitNoSuchFileException(path)
            }
        }
        ensureReadableInsideRoot(target, path)
        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) return 0L
        return try {
            Files.size(target)
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
    }

    override fun lastModified(path: String): Long {
        val target = resolve(path)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw KgitNoSuchFileException(path)
        }
        if (!Files.isSymbolicLink(target)) {
            ensureReadableInsideRoot(target, path)
        }
        return try {
            Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toMillis()
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(path)
        }
    }

    override fun setExecutable(path: String, executable: Boolean) {
        val target = resolve(path)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw KgitNoSuchFileException(path)
        }
        if (Files.isSymbolicLink(target)) {
            throw IllegalArgumentException("not a regular file: $path")
        }
        ensureReadableInsideRoot(target, path)
        applyPermissions(target, executable)
    }

    /**
     * Recovers the raw target bytes of [link].
     *
     * `Path.toString()` decodes the platform path bytes with the JVM's file
     * name charset, replacing invalid sequences. On POSIX hosts `Path.toUri()`
     * percent-encodes the original bytes instead, so a relative link target can
     * be recovered by removing the (equally encoded) working directory prefix.
     *
     * `Path.toUri()` appends a trailing `/` when the target names an existing
     * directory, even though that slash is not part of the bytes Git stored.
     * A [Path] never preserves a trailing slash, so the `toString()` bytes are
     * used whenever they round-trip to the URI bytes; otherwise only the URI
     * can preserve non-UTF-8 targets, and its artificial slash is removed.
     */
    private fun symbolicLinkTargetBytes(link: Path): ByteArray {
        val text = link.toString()
        val textBytes = text.encodeToByteArray()
        if (File.separatorChar != '/') return textBytes
        val uriBytes = symbolicLinkUriTargetBytes(link)
        val withoutDirectorySlash = if (!text.endsWith("/") &&
            uriBytes.isNotEmpty() &&
            uriBytes[uriBytes.size - 1] == '/'.code.toByte()
        ) {
            uriBytes.copyOfRange(0, uriBytes.size - 1)
        } else {
            uriBytes
        }
        return if (withoutDirectorySlash.contentEquals(textBytes)) {
            textBytes
        } else {
            withoutDirectorySlash
        }
    }

    private fun symbolicLinkUriTargetBytes(link: Path): ByteArray {
        val absoluteBytes = percentDecode(link.toUri().rawPath)
        if (link.isAbsolute) return absoluteBytes
        val workingDirectory = percentDecode(Path.of("").toAbsolutePath().toUri().rawPath)
        if (absoluteBytes.size < workingDirectory.size) {
            return link.toString().encodeToByteArray()
        }
        val prefix = absoluteBytes.copyOfRange(0, workingDirectory.size)
        if (!prefix.contentEquals(workingDirectory)) {
            return link.toString().encodeToByteArray()
        }
        return absoluteBytes.copyOfRange(workingDirectory.size, absoluteBytes.size)
    }

    /**
     * Builds a [Path] whose raw target bytes are exactly [target].
     *
     * Valid UTF-8 targets take the normal `Path.of` route. On POSIX hosts,
     * invalid UTF-8 components are built from a percent-encoded `file:` URI,
     * which is the only public Java NIO API that preserves raw path bytes.
     * Each component is resolved separately so `.` and `..` are not normalized
     * away; the bytes stored in the link must match the Git blob exactly.
     */
    private fun symbolicLinkTargetPath(target: ByteArray): Path {
        val text = target.decodeToString()
        if (text.encodeToByteArray().contentEquals(target)) return Path.of(text)
        if (File.separatorChar != '/') {
            throw IllegalArgumentException(
                "symbolic link target is not valid UTF-8 and cannot be represented " +
                    "on this platform"
            )
        }
        // A Path cannot represent empty components. Refuse rather than store a
        // different target than the one Git asked for.
        if (target.size > 1 && target[target.size - 1] == '/'.code.toByte()) {
            throw IllegalArgumentException(
                "non-UTF-8 symbolic link target with a trailing slash cannot be " +
                    "represented exactly"
            )
        }
        for (index in 1 until target.size) {
            if (target[index] == '/'.code.toByte() &&
                target[index - 1] == '/'.code.toByte()
            ) {
                throw IllegalArgumentException(
                    "non-UTF-8 symbolic link target with an empty component cannot " +
                        "be represented exactly"
                )
            }
        }

        val absolute = target.isNotEmpty() && target[0] == '/'.code.toByte()
        var result = if (absolute) Path.of("/") else Path.of("")
        var start = 0
        for (index in 0..target.size) {
            if (index == target.size || target[index] == '/'.code.toByte()) {
                if (index > start) {
                    val component = target.copyOfRange(start, index)
                    result = result.resolve(rawComponent(component))
                }
                start = index + 1
            }
        }
        return result
    }

    private fun rawComponent(component: ByteArray): Path {
        val text = component.decodeToString()
        if (text.encodeToByteArray().contentEquals(component) &&
            text != "." && text != ".."
        ) {
            return Path.of(text)
        }
        val encoded = percentEncode(component)
        return Paths.get(URI.create("file:///kgit-raw/$encoded")).fileName
    }

    private fun percentDecode(encoded: String): ByteArray {
        val output = ByteArrayOutputStream(encoded.length)
        var index = 0
        while (index < encoded.length) {
            val character = encoded[index]
            if (character == '%' && index + 2 < encoded.length) {
                val high = hexValue(encoded[index + 1])
                val low = hexValue(encoded[index + 2])
                if (high >= 0 && low >= 0) {
                    output.write(high * 16 + low)
                    index += 3
                    continue
                }
            }
            if (character.code <= 0x7F) {
                output.write(character.code)
            } else {
                val bytes = character.toString().encodeToByteArray()
                output.write(bytes, 0, bytes.size)
            }
            index++
        }
        return output.toByteArray()
    }

    private fun percentEncode(bytes: ByteArray): String = buildString(bytes.size * 3) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            if (value in 'a'.code..'z'.code ||
                value in 'A'.code..'Z'.code ||
                value in '0'.code..'9'.code ||
                value == '-'.code || value == '.'.code ||
                value == '_'.code || value == '~'.code
            ) {
                append(value.toChar())
            } else {
                append('%')
                append(HEX[value ushr 4])
                append(HEX[value and 0x0F])
            }
        }
    }

    private fun hexValue(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in 'a'..'f' -> character - 'a' + 10
        in 'A'..'F' -> character - 'A' + 10
        else -> -1
    }

    private fun resolve(path: String): Path {
        val canonical = FileStorePaths.normalize(path)
        if (canonical.isEmpty()) return absoluteRoot
        val resolved = absoluteRoot.resolve(canonical).normalize()
        if (!resolved.startsWith(absoluteRoot)) {
            throw IllegalArgumentException("path escapes the store root: $path")
        }
        return resolved
    }

    /**
     * Verifies that [path] and every existing ancestor up to the root do not
     * resolve outside [realRoot] through a symbolic link.
     */
    private fun ensureWritablePathInsideRoot(path: Path, displayPath: String) {
        if (!path.startsWith(absoluteRoot)) {
            throw IllegalArgumentException("path escapes the store root: $displayPath")
        }
        var current = absoluteRoot
        val relative = try {
            absoluteRoot.relativize(path)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("path escapes the store root: $displayPath")
        }
        for (component in relative) {
            current = current.resolve(component)
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) break
            if (Files.isSymbolicLink(current)) {
                val real = try {
                    current.toRealPath()
                } catch (_: IOException) {
                    throw IOException("cannot resolve symbolic link in path: $current")
                }
                if (!real.startsWith(realRoot)) {
                    throw IOException("symbolic link escapes the store root: $current")
                }
            } else {
                val real = current.toRealPath()
                if (!real.startsWith(realRoot)) {
                    throw IOException("path escapes the store root: $current")
                }
            }
        }
    }

    private fun ensureReadableInsideRoot(target: Path, displayPath: String) {
        val real = try {
            target.toRealPath()
        } catch (exception: JavaNoSuchFileException) {
            throw KgitNoSuchFileException(displayPath)
        } catch (exception: IOException) {
            throw exception
        }
        if (!real.startsWith(realRoot)) {
            throw IOException("path escapes the store root through a symbolic link: $displayPath")
        }
    }

    private fun applyPermissions(path: Path, executable: Boolean) {
        try {
            val view = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
            if (view != null) {
                // Keep the permissions the filesystem and umask produced. Git
                // only tracks the owner execute bit, so changing that bit must
                // not add group/other read or execute access.
                val permissions = view.readAttributes().permissions().toMutableSet()
                if (executable) {
                    permissions.add(PosixFilePermission.OWNER_EXECUTE)
                } else {
                    permissions.remove(PosixFilePermission.OWNER_EXECUTE)
                }
                view.setPermissions(permissions)
                return
            }
        } catch (_: UnsupportedOperationException) {
            // Fall through to the java.io fallback.
        }

        try {
            path.toFile().setExecutable(executable, true)
        } catch (_: Exception) {
            // Executable bits are best effort on filesystems that lack them.
        }
    }

    private companion object {
        const val HEX = "0123456789ABCDEF"
    }
}
