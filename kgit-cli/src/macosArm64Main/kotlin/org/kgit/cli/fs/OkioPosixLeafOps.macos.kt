@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.kgit.cli.fs

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValuesRef
import platform.posix.readlink
import platform.posix.symlink
import platform.posix.size_t

internal fun okioPosixReadLink(
    path: CValuesRef<ByteVar>?,
    buffer: CPointer<ByteVar>?,
    size: size_t
): Long = readlink(path, buffer, size).toLong()

internal fun okioPosixSymlink(target: CValuesRef<ByteVar>?, link: CValuesRef<ByteVar>?): Int =
    symlink(target, link)
