package org.kgit.core.fs

/**
 * A [FileStore] that can report its root as a platform path string.
 *
 * Command-line hosts need both views of a repository location: the rooted
 * [FileStore] used by common repository code, and the absolute host path used
 * for display and for resolving user-supplied paths. Implementations that wrap
 * a real filesystem (for example `NioFileStore` on the JVM) can provide both
 * without the command layer casting to a platform-specific class.
 *
 * The value is opaque to common code: it is only passed back to the host that
 * created it. It is absolute and normalized when the host can guarantee that.
 */
interface RootedFileStore : FileStore {
    /** Host path of the store root, for example `/home/user/project/.git`. */
    val rootPath: String
}
