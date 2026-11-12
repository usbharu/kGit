package org.kgit.cli.fs

import org.kgit.cli.js.NodeFs
import org.kgit.cli.js.NodeProcess

actual fun platformIsExecutable(path: String): Boolean {
    if (NodeProcess.platform == "win32") return false
    return try {
        (NodeFs.statSync(path).mode and 0x40) != 0
    } catch (_: Throwable) {
        false
    }
}

actual fun platformSetExecutable(path: String, executable: Boolean) {
    if (NodeProcess.platform == "win32") return
    try {
        val current = NodeFs.statSync(path).mode and 0x1FF
        val updated = if (executable) {
            current or 0x49 // owner, group and other execute bits; read bits stay as-is
        } else {
            current and 0x1B6 // clear 0o111
        }
        NodeFs.chmodSync(path, updated)
    } catch (_: Throwable) {
        // Permission bits are best effort on filesystems that lack them.
    }
}
