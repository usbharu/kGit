@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class
)

package org.kgit.cli.fs

import kotlinx.cinterop.AutofreeScope
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlin.native.OsFamily
import kotlin.native.Platform
import okio.Buffer
import okio.FileSystem
import okio.IOException
import org.kgit.core.errors.NoSuchFileException
import platform.posix.EACCES
import platform.posix.EEXIST
import platform.posix.EINTR
import platform.posix.EINVAL
import platform.posix.EISDIR
import platform.posix.ENOENT
import platform.posix.ENOSYS
import platform.posix.ENOTDIR
import platform.posix.ENOTEMPTY
import platform.posix.ENOTSUP
import platform.posix.EPERM
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.closedir
import platform.posix.errno
import platform.posix.open
import platform.posix.opendir
import platform.posix.read
import platform.posix.readdir
import platform.posix.rename
import platform.posix.rmdir
import platform.posix.stat
import platform.posix.unlink
import platform.posix.write

internal actual object OkioPlatformOps {
    actual val isPosixHost: Boolean
        get() = Platform.osFamily != OsFamily.WINDOWS

    actual fun isHostFileSystem(fileSystem: FileSystem): Boolean =
        fileSystem === FileSystem.SYSTEM

    actual fun readSymbolicLink(path: String): String {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        return memScoped {
            val cPath = path.cString(this)
            var size = 1024
            while (size <= (1 shl 20)) {
                val buffer = allocArray<ByteVar>(size)
                val count = okioPosixReadLink(cPath, buffer, size.convert()).toLong()
                if (count < 0) throwSymlinkFailure(path, "read symbolic link")
                if (count < size) {
                    val bytes = ByteArray(count.toInt()) { index -> buffer[index].toByte() }
                    return@memScoped bytes.decodeToString()
                }
                size *= 2
            }
            throw IOException("symbolic link target is too long: $path")
        }
    }

    actual fun createSymbolicLink(linkPath: String, target: String) {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        memScoped {
            val cTarget = target.cString(this)
            val cLink = linkPath.cString(this)
            if (okioPosixSymlink(cTarget, cLink) != 0) {
                throwSymlinkFailure(linkPath, "create symbolic link")
            }
        }
    }

    actual fun lstat(path: String): OkioRawMetadata? {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        return memScoped {
            val cPath = path.cString(this)
            val status = alloc<stat>()
            if (okioPosixLstat(cPath, status.ptr) != 0) {
                val code = errno
                if (isMissing(code)) return@memScoped null
                throwPosixFailure(path, "stat", code)
            }
            metadataFromStat(status, symbolic = true)
        }
    }

    actual fun stat(path: String): OkioRawMetadata? {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        return memScoped {
            val cPath = path.cString(this)
            val status = alloc<stat>()
            if (stat(cPath, status.ptr) != 0) {
                val code = errno
                if (isMissing(code)) return@memScoped null
                throwPosixFailure(path, "stat", code)
            }
            metadataFromStat(status, symbolic = false)
        }
    }

    actual fun realpath(path: String): String? {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        return memScoped {
            val cPath = path.cString(this)
            val buffer = allocArray<ByteVar>(8192)
            val resolved = okioPosixRealpath(cPath, buffer)
            if (resolved == null) {
                val code = errno
                if (isMissing(code)) return@memScoped null
                throwPosixFailure(path, "resolve", code)
            }
            resolved.toKString()
        }
    }

    actual fun readDirectory(path: String): List<String> {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        return memScoped {
            val cPath = path.cString(this)
            val directory = opendir(cPath)
            if (directory == null) throwPosixFailure(path, "open directory", errno)
            try {
                val names = ArrayList<String>()
                while (true) {
                    val entry = readdir(directory) ?: break
                    names.add(entry.pointed.d_name.toKString())
                }
                names
            } finally {
                closedir(directory)
            }
        }
    }

    actual fun readBytes(path: String): ByteArray {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        val fd = openFile(path, O_RDONLY)
        try {
            val output = Buffer()
            val chunk = ByteArray(8192)
            while (true) {
                val count = chunk.usePinned { pinned ->
                    read(fd, pinned.addressOf(0), chunk.size.convert())
                }.toLong()
                if (count < 0) {
                    val code = errno
                    if (code == EINTR) continue
                    throwPosixFailure(path, "read", code)
                }
                if (count == 0L) break
                output.write(chunk, 0, count.toInt())
            }
            return output.readByteArray()
        } finally {
            close(fd)
        }
    }

    actual fun readRange(path: String, offset: Long, length: Int): ByteArray {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        if (length == 0) return ByteArray(0)
        val fd = openFile(path, O_RDONLY)
        try {
            if (okioPosixSeekSet(fd, offset) < 0L) throwPosixFailure(path, "seek", errno)
            val result = ByteArray(length)
            var total = 0
            while (total < length) {
                val count = result.usePinned { pinned ->
                    read(fd, pinned.addressOf(total), (length - total).convert())
                }.toLong()
                if (count < 0) {
                    val code = errno
                    if (code == EINTR) continue
                    throwPosixFailure(path, "read", code)
                }
                if (count == 0L) {
                    throw IOException(
                        "unexpected end of file while reading $path at " +
                            "offset ${offset + total} (wanted $length bytes)"
                    )
                }
                total += count.toInt()
            }
            return result
        } finally {
            close(fd)
        }
    }

    actual fun createFile(path: String, data: ByteArray): Boolean {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        val flags = O_WRONLY or O_CREAT or O_EXCL
        val fd = memScoped {
            val cPath = path.cString(this)
            okioPosixOpenCreate(cPath, flags)
        }
        if (fd < 0) {
            val code = errno
            if (code == EEXIST) return false
            throwPosixFailure(path, "create", code)
        }
        try {
            var offset = 0
            while (offset < data.size) {
                val count = data.usePinned { pinned ->
                    write(fd, pinned.addressOf(offset), (data.size - offset).convert())
                }.toLong()
                if (count < 0) {
                    val code = errno
                    if (code == EINTR) continue
                    throwPosixFailure(path, "write", code)
                }
                if (count == 0L) throw IOException("could not write $path")
                offset += count.toInt()
            }
        } catch (failure: Throwable) {
            close(fd)
            memScoped {
                val cPath = path.cString(this)
                unlink(cPath)
            }
            throw failure
        }
        close(fd)
        return true
    }

    actual fun makeDirectory(path: String): Boolean {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        val result = memScoped {
            val cPath = path.cString(this)
            okioPosixMkdir(cPath, 511)
        }
        if (result == 0) return true
        val code = errno
        if (code == EEXIST) return false
        throwPosixFailure(path, "create directory", code)
    }

    actual fun rename(source: String, target: String) {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        val result = memScoped {
            val cSource = source.cString(this)
            val cTarget = target.cString(this)
            rename(cSource, cTarget)
        }
        if (result != 0) {
            val code = errno
            val path = if (isMissing(code)) source else target
            throwPosixFailure(path, "move", code)
        }
    }

    actual fun delete(path: String, directory: Boolean) {
        if (!isPosixHost) throw UnsupportedOperationException("raw POSIX paths are unavailable")
        val result = memScoped {
            val cPath = path.cString(this)
            if (directory) rmdir(cPath) else unlink(cPath)
        }
        if (result != 0) throwPosixFailure(path, "delete", errno)
    }

    private fun openFile(path: String, flags: Int): Int {
        val fd = memScoped {
            val cPath = path.cString(this)
            open(cPath, flags)
        }
        if (fd < 0) throwPosixFailure(path, "open", errno)
        return fd
    }

    private fun metadataFromStat(status: stat, symbolic: Boolean): OkioRawMetadata {
        val mode = status.st_mode.toInt()
        val type = mode and 0xF000
        return OkioRawMetadata(
            isDirectory = type == 0x4000,
            isRegularFile = type == 0x8000,
            isSymbolicLink = symbolic && type == 0xA000,
            size = status.st_size.toLong(),
            lastModified = okioPosixStatMtimeMillis(status.ptr)
        )
    }

    private fun isMissing(code: Int): Boolean = code == ENOENT || code == ENOTDIR

    private fun throwSymlinkFailure(path: String, action: String): Nothing {
        val code = errno
        when (code) {
            ENOENT, ENOTDIR -> throw NoSuchFileException(path)
            EINVAL -> throw IllegalArgumentException("not a symbolic link: $path")
            EPERM, EACCES, ENOSYS, ENOTSUP -> throw UnsupportedOperationException(
                "$action is not supported: $path (errno $code)"
            )
            else -> throw IOException("cannot $action $path (errno $code)")
        }
    }

    private fun throwPosixFailure(path: String, action: String, code: Int): Nothing {
        when (code) {
            ENOENT, ENOTDIR -> throw NoSuchFileException(path)
            EISDIR -> throw IOException("cannot $action directory: $path")
            ENOTEMPTY, EEXIST -> throw IOException(
                "cannot $action $path: target exists or is not empty (errno $code)"
            )
            EPERM, EACCES -> throw IOException("cannot $action $path: permission denied")
            else -> throw IOException("cannot $action $path (errno $code)")
        }
    }
}

internal fun String.cString(scope: AutofreeScope): CPointer<ByteVar> {
    val bytes = encodeToByteArray()
    val buffer = scope.allocArray<ByteVar>(bytes.size + 1)
    for (index in bytes.indices) buffer[index] = bytes[index]
    buffer[bytes.size] = 0
    return buffer
}
