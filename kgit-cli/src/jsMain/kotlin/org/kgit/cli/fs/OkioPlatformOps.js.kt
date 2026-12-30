package org.kgit.cli.fs

import okio.FileSystem
import okio.IOException
import okio.NodeJsFileSystem
import org.kgit.cli.js.NodeBufferModule
import org.kgit.cli.js.NodeFs
import org.kgit.cli.js.NodeProcess
import org.kgit.cli.js.fromNodeBase64
import org.kgit.cli.js.nodeErrorCode
import org.kgit.cli.js.readBase64
import org.kgit.cli.js.toNodeBase64
import org.kgit.core.errors.NoSuchFileException

internal actual object OkioPlatformOps {
    actual val isPosixHost: Boolean
        get() = NodeProcess.platform != "win32"

    actual fun isHostFileSystem(fileSystem: FileSystem): Boolean =
        fileSystem === NodeJsFileSystem

    actual fun readSymbolicLink(path: String): String = try {
        NodeFs.readlinkSync(path, "utf8")
    } catch (failure: Throwable) {
        val code = nodeErrorCode(failure)
        if (code == "ENOENT" || code == "ENOTDIR") throw NoSuchFileException(path)
        if (code == "EINVAL") throw IllegalArgumentException("not a symbolic link: $path")
        throw IOException("cannot read symbolic link $path: $code ${failure.message}")
    }

    actual fun createSymbolicLink(linkPath: String, target: String) {
        try {
            NodeFs.symlinkSync(target, linkPath)
        } catch (failure: Throwable) {
            val code = nodeErrorCode(failure)
            if (code == "EPERM" || code == "EACCES" || code == "ENOSYS" ||
                code == "ENOTSUP" || code == "EINVAL"
            ) {
                throw UnsupportedOperationException(
                    "symbolic links are not supported on this filesystem: " +
                        "$code ${failure.message}",
                    failure
                )
            }
            throw IOException("cannot create symbolic link $linkPath: $code ${failure.message}")
        }
    }

    actual fun lstat(path: String): OkioRawMetadata? = stat(path, follow = false)

    actual fun stat(path: String): OkioRawMetadata? = stat(path, follow = true)

    private fun stat(path: String, follow: Boolean): OkioRawMetadata? = try {
        val stats = if (follow) NodeFs.statSync(path) else NodeFs.lstatSync(path)
        OkioRawMetadata(
            isDirectory = stats.isDirectory(),
            isRegularFile = stats.isFile(),
            isSymbolicLink = stats.isSymbolicLink(),
            size = stats.size.toLong(),
            lastModified = stats.mtimeMs.toLong()
        )
    } catch (failure: Throwable) {
        val code = nodeErrorCode(failure)
        if (code == "ENOENT" || code == "ENOTDIR") {
            null
        } else {
            throw IOException("cannot stat $path: $code ${failure.message}")
        }
    }

    actual fun realpath(path: String): String? = try {
        NodeFs.realpathSync(path)
    } catch (failure: Throwable) {
        val code = nodeErrorCode(failure)
        if (code == "ENOENT" || code == "ENOTDIR") {
            null
        } else {
            throw IOException("cannot resolve $path: $code ${failure.message}")
        }
    }

    actual fun readDirectory(path: String): List<String> = try {
        NodeFs.readdirSync(path).toList()
    } catch (failure: Throwable) {
        throw nodeFileFailure(path, "list", failure)
    }

    actual fun readBytes(path: String): ByteArray = try {
        NodeFs.readBase64(path).fromNodeBase64()
    } catch (failure: Throwable) {
        throw nodeFileFailure(path, "read", failure)
    }

    actual fun readRange(path: String, offset: Long, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        val fd = try {
            NodeFs.openSync(path, "r")
        } catch (failure: Throwable) {
            throw nodeFileFailure(path, "open", failure)
        }
        try {
            val buffer = NodeBufferModule.Buffer.alloc(length)
            var total = 0
            while (total < length) {
                val read = NodeFs.readSync(
                    fd,
                    buffer,
                    total,
                    length - total,
                    (offset + total).toDouble()
                )
                if (read <= 0) {
                    throw IOException(
                        "unexpected end of file while reading $path at " +
                            "offset ${offset + total} (wanted $length bytes)"
                    )
                }
                total += read
            }
            return buffer.toString("base64").fromNodeBase64()
        } catch (failure: Throwable) {
            if (failure is IOException) throw failure
            throw nodeFileFailure(path, "read", failure)
        } finally {
            try {
                NodeFs.closeSync(fd)
            } catch (_: Throwable) {
                // Preserve the original result or failure.
            }
        }
    }

    actual fun createFile(path: String, data: ByteArray): Boolean {
        val fd = try {
            NodeFs.openSync(path, "wx")
        } catch (failure: Throwable) {
            val code = nodeErrorCode(failure)
            if (code == "EEXIST") return false
            throw nodeFileFailure(path, "create", failure)
        }
        try {
            if (data.isNotEmpty()) {
                val buffer = NodeBufferModule.Buffer.from(data.toNodeBase64(), "base64")
                var written = 0
                while (written < data.size) {
                    val rest = buffer.subarray(written, data.size)
                    val count = NodeFs.writeSync(fd, rest)
                    if (count <= 0) throw IOException("could not write $path")
                    written += count
                }
            }
        } catch (failure: Throwable) {
            try {
                NodeFs.unlinkSync(path)
            } catch (_: Throwable) {
                // Preserve the original failure.
            }
            throw if (failure is IOException) failure else nodeFileFailure(path, "write", failure)
        } finally {
            try {
                NodeFs.closeSync(fd)
            } catch (_: Throwable) {
                // Preserve the original result or failure.
            }
        }
        return true
    }

    actual fun makeDirectory(path: String): Boolean = try {
        NodeFs.mkdirSync(path)
        true
    } catch (failure: Throwable) {
        val code = nodeErrorCode(failure)
        if (code == "EEXIST") {
            false
        } else {
            throw nodeFileFailure(path, "create directory", failure)
        }
    }

    actual fun rename(source: String, target: String) {
        try {
            NodeFs.renameSync(source, target)
        } catch (failure: Throwable) {
            throw nodeFileFailure(if (nodeErrorCode(failure) == "ENOENT") source else target, "move", failure)
        }
    }

    actual fun delete(path: String, directory: Boolean) {
        try {
            if (directory) NodeFs.rmdirSync(path) else NodeFs.unlinkSync(path)
        } catch (failure: Throwable) {
            throw nodeFileFailure(path, "delete", failure)
        }
    }

    private fun nodeFileFailure(path: String, action: String, failure: Throwable): Throwable {
        val code = nodeErrorCode(failure)
        if (code == "ENOENT" || code == "ENOTDIR") return NoSuchFileException(path)
        return IOException("cannot $action $path: $code ${failure.message}")
    }
}
