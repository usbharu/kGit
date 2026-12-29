package org.kgit.cli.fs

/**
 * Platform primitives that Okio cannot express without altering path or link
 * target strings.
 *
 * Okio parses both `/` and `\` as path separators on every host and normalizes
 * symbolic-link targets through [okio.Path]. POSIX hosts treat backslashes as
 * ordinary file-name characters and Git stores link targets byte-for-byte, so
 * POSIX hosts use these raw helpers instead.
 */
internal expect object OkioPlatformOps {
    /** True on POSIX hosts where `\` is an ordinary file-name character. */
    val isPosixHost: Boolean

    /** Returns the exact link target stored at [path]. */
    fun readSymbolicLink(path: String): String

    /** Creates a symbolic link at [linkPath] whose stored target is [target]. */
    fun createSymbolicLink(linkPath: String, target: String)
}
