@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class
)

package org.kgit.cli.native

import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import okio.Buffer
import okio.IOException
import org.kgit.cli.host.CliOutput
import platform.posix.EINTR
import platform.posix.ERANGE
import platform.posix.fflush
import platform.posix.fwrite
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.localtime
import platform.posix.read
import platform.posix.time
import platform.posix.time_tVar

/**
 * POSIX actuals for [NativeCliHost].
 *
 * This file is added as a source directory to the macOS, Linux and MinGW leaf
 * source sets, not to `nativeMain`, so each target compiles it with its own C
 * interop library. The code is identical on all three platforms; executable
 * permission bits are handled separately in `PlatformPermissions.posix.kt`.
 */
internal actual fun nativePlatformCwd(): String {
    var size = 4096
    while (size <= (1 shl 20)) {
        val buffer = ByteArray(size)
        val result = buffer.usePinned { pinned ->
            getcwd(pinned.addressOf(0), size.convert())
        }
        if (result != null) {
            val end = buffer.indexOf(0).let { if (it < 0) buffer.size else it }
            return buffer.decodeToString(0, end)
        }
        if (platform.posix.errno != ERANGE) break
        size *= 2
    }
    throw IllegalStateException("could not determine the current working directory")
}

internal actual fun nativePlatformGetEnv(name: String): String? =
    getenv(name)?.toKString()

internal actual fun nativePlatformReadStdin(): ByteArray {
    ensureBinaryStdio()
    val output = Buffer()
    val chunk = ByteArray(8192)
    while (true) {
        val readCount = chunk.usePinned { pinned ->
            read(0, pinned.addressOf(0), chunk.size.convert()).toLong()
        }
        if (readCount < 0) {
            if (platform.posix.errno == EINTR) continue
            throw IOException("could not read standard input (errno ${platform.posix.errno})")
        }
        if (readCount == 0L) break
        output.write(chunk, 0, readCount.toInt())
    }
    return output.readByteArray()
}

internal actual fun nativePlatformEpochSeconds(): Long = time(null).toLong()

internal actual fun nativePlatformOffsetMinutes(): Int = memScoped {
    val now = time(null)
    val seconds = alloc<time_tVar>()
    seconds.value = now
    val local = localtime(seconds.ptr) ?: return@memScoped 0
    val tm = local.pointed
    offsetMinutesFromLocalFields(
        epochSeconds = now.toLong(),
        year = tm.tm_year + 1900,
        month = tm.tm_mon + 1,
        day = tm.tm_mday,
        hour = tm.tm_hour,
        minute = tm.tm_min,
        second = tm.tm_sec
    )
}

internal actual fun nativeStdoutOutput(): CliOutput {
    ensureBinaryStdio()
    return StdioCliOutput(platform.posix.stdout)
}

internal actual fun nativeStderrOutput(): CliOutput {
    ensureBinaryStdio()
    return StdioCliOutput(platform.posix.stderr)
}

private class StdioCliOutput(
    private val file: CValuesRef<platform.posix.FILE>?
) : CliOutput {
    override fun writeBytes(data: ByteArray) {
        if (data.isEmpty()) return
        data.usePinned { pinned ->
            var offset = 0
            while (offset < data.size) {
                val written = fwrite(
                    pinned.addressOf(offset),
                    1.convert(),
                    (data.size - offset).convert(),
                    file
                )
                if (written == 0UL) break
                offset += written.toInt()
            }
        }
        fflush(file)
    }

    override fun flush() {
        fflush(file)
    }
}
