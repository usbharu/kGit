@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class
)

package org.kgit.cli.fs

import kotlinx.cinterop.AutofreeScope
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlin.native.OsFamily
import kotlin.native.Platform
import okio.IOException
import org.kgit.core.errors.NoSuchFileException
import platform.posix.EACCES
import platform.posix.EINVAL
import platform.posix.ENOENT
import platform.posix.ENOSYS
import platform.posix.ENOTDIR
import platform.posix.ENOTSUP
import platform.posix.EPERM
import platform.posix.errno

internal actual object OkioPlatformOps {
    actual val isPosixHost: Boolean
        get() = Platform.osFamily != OsFamily.WINDOWS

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
}

internal fun String.cString(scope: AutofreeScope): CPointer<ByteVar> {
    val bytes = encodeToByteArray()
    val buffer = scope.allocArray<ByteVar>(bytes.size + 1)
    for (index in bytes.indices) buffer[index] = bytes[index]
    buffer[bytes.size] = 0
    return buffer
}
