@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.kgit.cli.fs

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.pointed
import platform.posix.lseek
import platform.posix.mkdir
import platform.posix.open
import platform.posix.size_t
import platform.posix.stat

// Windows MinGW uses the Okio fallback in OkioFileStore, so these POSIX leaf
// helpers are never called there. They only keep the shared posixNativeMain
// source compiling for the mingw target.
internal fun okioPosixReadLink(
    path: CValuesRef<ByteVar>?,
    buffer: CPointer<ByteVar>?,
    size: size_t
): Long = -1L

internal fun okioPosixSymlink(target: CValuesRef<ByteVar>?, link: CValuesRef<ByteVar>?): Int = -1

internal fun okioPosixLstat(path: CValuesRef<ByteVar>?, status: CPointer<stat>?): Int = -1

internal fun okioPosixRealpath(
    path: CValuesRef<ByteVar>?,
    buffer: CPointer<ByteVar>?
): CPointer<ByteVar>? = null

internal fun okioPosixStatMtimeMillis(status: CPointer<stat>?): Long =
    status!!.pointed.st_mtime * 1000L

internal fun okioPosixSeekSet(fd: Int, offset: Long): Long =
    lseek(fd, offset.toInt(), 0).toLong()

internal fun okioPosixMkdir(path: CValuesRef<ByteVar>?, mode: Int): Int = mkdir(path)

internal fun okioPosixOpenCreate(path: CValuesRef<ByteVar>?, flags: Int): Int =
    open(path, flags)
