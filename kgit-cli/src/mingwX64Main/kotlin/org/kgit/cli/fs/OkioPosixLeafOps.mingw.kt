@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.kgit.cli.fs

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValuesRef
import platform.posix.size_t

// Windows MinGW uses the Okio fallback in OkioFileStore, so these POSIX leaf
// helpers are never called there. They only keep the shared posixNativeMain
// source compiling for the mingw target.
internal fun okioPosixReadLink(
    path: CValuesRef<ByteVar>?,
    buffer: CPointer<ByteVar>?,
    size: size_t
): Long = -1L

internal fun okioPosixSymlink(target: CValuesRef<ByteVar>?, link: CValuesRef<ByteVar>?): Int = -1
