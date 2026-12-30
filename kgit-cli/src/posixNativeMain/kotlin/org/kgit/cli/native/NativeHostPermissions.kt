@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class
)

package org.kgit.cli.native

import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlin.native.OsFamily
import kotlin.native.Platform
import platform.posix.chmod
import platform.posix.stat

internal actual fun nativeHostPermissionBits(path: String): Int? {
    if (Platform.osFamily == OsFamily.WINDOWS) return null
    return memScoped {
        val status = alloc<stat>()
        if (stat(path, status.ptr) != 0) return@memScoped null
        status.st_mode.toInt() and 0x1FF
    }
}

internal actual fun nativeHostSetPermissionBits(path: String, bits: Int) {
    if (Platform.osFamily == OsFamily.WINDOWS) return
    chmod(path, (bits and 0x1FF).convert())
}
