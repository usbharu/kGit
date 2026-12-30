@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.kgit.cli.fs

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.pointed
import platform.posix.lseek
import platform.posix.lstat
import platform.posix.mkdir
import platform.posix.mode_t
import platform.posix.open
import platform.posix.readlink
import platform.posix.realpath
import platform.posix.stat
import platform.posix.symlink
import platform.posix.size_t

internal fun okioPosixReadLink(
    path: CValuesRef<ByteVar>?,
    buffer: CPointer<ByteVar>?,
    size: size_t
): Long = readlink(path, buffer, size).toLong()

internal fun okioPosixSymlink(target: CValuesRef<ByteVar>?, link: CValuesRef<ByteVar>?): Int =
    symlink(target, link)

internal fun okioPosixLstat(path: CValuesRef<ByteVar>?, status: CPointer<stat>?): Int =
    lstat(path, status)

internal fun okioPosixRealpath(
    path: CValuesRef<ByteVar>?,
    buffer: CPointer<ByteVar>?
): CPointer<ByteVar>? = realpath(path, buffer)

internal fun okioPosixStatMtimeMillis(status: CPointer<stat>?): Long {
    val timespec = status!!.pointed.st_mtimespec
    return timespec.tv_sec * 1000L + timespec.tv_nsec / 1_000_000L
}

internal fun okioPosixSeekSet(fd: Int, offset: Long): Long =
    lseek(fd, offset, 0).toLong()

internal fun okioPosixMkdir(path: CValuesRef<ByteVar>?, mode: Int): Int =
    mkdir(path, mode.convert<mode_t>())

internal fun okioPosixOpenCreate(path: CValuesRef<ByteVar>?, flags: Int): Int =
    open(path, flags, 438.convert<mode_t>())
