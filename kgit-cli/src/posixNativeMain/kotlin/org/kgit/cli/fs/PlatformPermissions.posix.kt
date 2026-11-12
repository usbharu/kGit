@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class
)

package org.kgit.cli.fs

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlin.native.OsFamily
import kotlin.native.Platform
import platform.posix.S_IXGRP
import platform.posix.S_IXOTH
import platform.posix.S_IXUSR
import platform.posix.chmod
import platform.posix.stat

private val executableBits: Int = (S_IXUSR or S_IXGRP or S_IXOTH).toInt()

actual fun platformIsExecutable(path: String): Boolean {
    if (Platform.osFamily == OsFamily.WINDOWS) return false
    return memScoped {
        val status = alloc<stat>()
        if (stat(path, status.ptr) != 0) return@memScoped false
        (status.st_mode.toInt() and executableBits) != 0
    }
}

actual fun platformSetExecutable(path: String, executable: Boolean) {
    if (Platform.osFamily == OsFamily.WINDOWS) return
    memScoped {
        val status = alloc<stat>()
        if (stat(path, status.ptr) != 0) return@memScoped
        val permissions = status.st_mode.toInt() and 0x1FF
        val updated = if (executable) {
            permissions or executableBits
        } else {
            permissions and executableBits.inv()
        }
        chmod(path, updated.convert())
    }
}
