package org.kgit.cli.fs

import org.kgit.cli.wasm.NodeMetadata
import org.kgit.cli.wasm.nodeError
import org.kgit.cli.wasm.nodeLstat
import org.kgit.cli.wasm.nodePlatform
import org.kgit.cli.wasm.nodeSetExecutable

/**
 * Executable-bit support for the Wasm/Node host.
 *
 * Node exposes POSIX mode bits through `fs.statSync` / `fs.chmodSync`. On
 * Windows those bits are not meaningful, so both functions mirror the MinGW
 * behavior (always false / no-op).
 */
actual fun platformIsExecutable(path: String): Boolean {
    if (nodePlatform() == "win32") return false
    val encoded = nodeLstat(path)
    if (nodeError(encoded) != null) return false
    val parts = encoded.split('|')
    if (parts.size != 5 || parts[0] != "M") return false
    val type = parts[1].toIntOrNull() ?: return false
    val mode = parts[4].toIntOrNull() ?: return false
    // Git's index mode only tracks the owner execute bit (`0o100`).
    return type == NodeMetadata.TYPE_FILE && (mode and 0x40) != 0
}

actual fun platformSetExecutable(path: String, executable: Boolean) {
    if (nodePlatform() == "win32") return
    try {
        nodeSetExecutable(path, executable)
    } catch (_: Throwable) {
        // Permission bits are best effort on filesystems that lack them.
    }
}
