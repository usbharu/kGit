package org.kgit.cli.fs

import java.nio.file.Files
import java.nio.file.Path

actual fun platformIsExecutable(path: String): Boolean =
    try {
        val target = Path.of(path)
        Files.isRegularFile(target) && Files.isExecutable(target)
    } catch (_: Exception) {
        false
    }

actual fun platformSetExecutable(path: String, executable: Boolean) {
    try {
        Path.of(path).toFile().setExecutable(executable, false)
    } catch (_: Exception) {
        // Permission bits are best effort on filesystems that lack them.
    }
}
