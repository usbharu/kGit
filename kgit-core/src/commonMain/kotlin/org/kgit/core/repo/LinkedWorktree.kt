package org.kgit.core.repo

import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore

/**
 * Reads the metadata that links a worktree Git directory to its common Git
 * directory.
 *
 * A linked worktree's `.git` file points at `<common>/worktrees/<id>`. That
 * directory contains `commondir` (usually `../..`) and `gitdir` (the path back
 * to the worktree's `.git` file). The common directory is not reachable through
 * the rooted [FileStore] API, so it is reopened through the host path stored in
 * [RootedFileStore.rootPath].
 */
internal object LinkedWorktree {
    /** Returns the common Git directory for [gitDir], or null for a main repo. */
    fun commonDir(gitDir: FileStore): FileStore? {
        if (!gitDir.isFile("commondir")) return null
        val value = gitDir.read("commondir").decodeToString().trim()
        require(value.isNotEmpty()) { "commondir is empty" }
        val rooted = gitDir as? RootedFileStore
            ?: throw IllegalStateException(
                "a linked worktree requires a host-path-backed Git directory"
            )
        val path = resolveHostPath(rooted.rootPath, value)
        return rooted.openFileStore(path)
            ?: throw IllegalStateException("cannot open common Git directory: $path")
    }

    /** Infers the working tree path from the metadata `gitdir` file. */
    fun workTree(gitDir: FileStore): FileStore? {
        if (!gitDir.isFile("gitdir")) return null
        val value = gitDir.read("gitdir").decodeToString().trim()
        if (value.isEmpty()) return null
        val rooted = gitDir as? RootedFileStore ?: return null
        val dotGitPath = resolveHostPath(rooted.rootPath, value)
        val workTreePath = removeLastComponent(dotGitPath) ?: return null
        return rooted.openFileStore(workTreePath)
    }

    /** True when [gitDir] is a linked worktree's private Git directory. */
    fun isLinked(gitDir: FileStore): Boolean = gitDir.isFile("commondir")

    /**
     * Resolves [value] against [rootPath] and lexically removes `.` and `..`.
     * Both `/` and `\` are accepted as separators because Git may have written
     * the metadata on another platform.
     */
    fun resolveHostPath(rootPath: String, value: String): String {
        val normalizedValue = value.replace('\\', '/')
        val root = rootPath.replace('\\', '/')
        val absoluteValue = normalizedValue.startsWith("/") ||
            (normalizedValue.length >= 3 && normalizedValue[1] == ':' &&
                normalizedValue[2] == '/')
        val combined = if (absoluteValue) normalizedValue else "$root/$normalizedValue"
        val drive = when {
            combined.length >= 2 && combined[1] == ':' -> combined.substring(0, 2)
            else -> ""
        }
        val withoutDrive = if (drive.isEmpty()) combined else combined.substring(2)
        val absolute = withoutDrive.startsWith("/")
        val parts = ArrayList<String>()
        for (part in withoutDrive.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") {
                    parts.removeAt(parts.lastIndex)
                } else if (!absolute) {
                    parts.add(part)
                }
                else -> parts.add(part)
            }
        }
        val body = parts.joinToString("/")
        return drive + if (absolute) "/$body" else body
    }

    private fun removeLastComponent(path: String): String? {
        val slash = path.lastIndexOf('/')
        if (slash < 0) return null
        if (slash == 0) return "/"
        return path.substring(0, slash)
    }
}
