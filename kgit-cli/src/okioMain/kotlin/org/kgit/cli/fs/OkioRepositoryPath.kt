package org.kgit.cli.fs

import okio.FileSystem
import okio.IOException
import org.kgit.core.repo.RepositoryPath

/**
 * [RepositoryPath] over an injected Okio [FileSystem].
 *
 * Discovery follows symlinks (like the operating system does for `.git`
 * entries) but never mutates anything. Values are absolute lexical strings in
 * the host's path syntax, normalized with [HostPath].
 */
class OkioRepositoryPath(
    private val fileSystem: FileSystem,
    override val value: String,
    windows: Boolean
) : RepositoryPath {
    private val windows: Boolean = windows || HostPath.isWindowsPath(value)

    override fun resolve(path: String): RepositoryPath =
        OkioRepositoryPath(fileSystem, HostPath.resolve(value, path, windows), windows)

    override fun normalize(): RepositoryPath =
        OkioRepositoryPath(fileSystem, HostPath.normalize(value, windows), windows)

    override fun parent(): RepositoryPath? =
        HostPath.parent(value, windows)?.let { OkioRepositoryPath(fileSystem, it, windows) }

    override fun fileName(): String? = HostPath.fileName(value, windows)

    override fun exists(): Boolean =
        fileSystem.metadataOrNull(value.toOkioPath()) != null

    override fun isDirectory(): Boolean =
        followedMetadata()?.isDirectory == true

    override fun isRegularFile(): Boolean =
        followedMetadata()?.isRegularFile == true

    override fun readText(): String =
        fileSystem.read(value.toOkioPath()) { readUtf8() }

    private fun followedMetadata(): okio.FileMetadata? {
        val resolved = try {
            fileSystem.canonicalize(value.toOkioPath())
        } catch (_: IOException) {
            return null
        }
        return fileSystem.metadataOrNull(resolved)
    }
}
