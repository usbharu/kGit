@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.kgit.cli.native

import platform.posix._O_BINARY
import platform.posix._fileno
import platform.posix._setmode
import platform.posix.stderr
import platform.posix.stdin
import platform.posix.stdout

internal actual fun ensureBinaryStdio() {
    _setmode(_fileno(stdin), _O_BINARY)
    _setmode(_fileno(stdout), _O_BINARY)
    _setmode(_fileno(stderr), _O_BINARY)
}
