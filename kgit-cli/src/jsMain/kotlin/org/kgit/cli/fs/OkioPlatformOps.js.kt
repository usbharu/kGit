package org.kgit.cli.fs

import okio.IOException
import org.kgit.cli.js.NodeFs
import org.kgit.cli.js.NodeProcess
import org.kgit.cli.js.nodeErrorCode
import org.kgit.core.errors.NoSuchFileException

internal actual object OkioPlatformOps {
    actual val isPosixHost: Boolean
        get() = NodeProcess.platform != "win32"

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
}
