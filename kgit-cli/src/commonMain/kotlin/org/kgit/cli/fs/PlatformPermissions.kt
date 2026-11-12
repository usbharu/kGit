package org.kgit.cli.fs

/**
 * Reports whether [path] has an executable bit on the host.
 *
 * The common [FileStore] contract only needs a yes/no answer. Platforms without
 * POSIX permission bits (notably Windows) return `false` for every path.
 */
expect fun platformIsExecutable(path: String): Boolean

/**
 * Sets or clears the executable bit(s) of [path] where the host supports them.
 *
 * This is deliberately a no-op on Windows and other platforms without POSIX
 * mode bits. File contents remain readable and writable.
 */
expect fun platformSetExecutable(path: String, executable: Boolean)
