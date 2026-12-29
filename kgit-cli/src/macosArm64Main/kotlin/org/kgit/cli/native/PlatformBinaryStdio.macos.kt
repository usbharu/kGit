package org.kgit.cli.native

internal actual fun ensureBinaryStdio() {
    // POSIX standard streams are always binary; no mode switch is needed.
}
