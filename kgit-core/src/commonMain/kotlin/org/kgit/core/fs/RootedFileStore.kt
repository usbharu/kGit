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

    /**
     * Opens the existing directory at the absolute host path [path] as a
     * [FileStore], or returns `null` when this host cannot open it.
     *
     * Git keeps some object data outside the repository, most notably the
     * directories listed in `objects/info/alternates`. Implementations must not
     * create [path]; a missing directory or a path that is a regular file is
     * reported as `null`.
     */
    fun openFileStore(path: String): FileStore? = null
}
