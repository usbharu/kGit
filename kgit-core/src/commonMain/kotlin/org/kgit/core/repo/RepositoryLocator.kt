package org.kgit.core.repo

import org.kgit.core.errors.RepositoryNotFoundException

/**
 * The small set of host path operations needed to discover a repository.
 *
 * `kgit-core` is platform neutral, so repository discovery cannot depend on
 * `java.nio.file.Path` or any other host path type. A platform host implements
 * this interface over its native path representation; [RepositoryLocator] then
 * performs the Git-compatible walk in common code.
 *
 * Implementations must behave like lexical, absolute paths: [resolve] and
 * [parent] do not need to touch the filesystem, while the query methods do.
 * [normalize] returns an equivalent path without `.` or `..` components.
 */
interface RepositoryPath {
    /** Host path value used for diagnostics and for reopening the location. */
    val value: String

    /** Resolves a possibly absolute or relative path against this path. */
    fun resolve(path: String): RepositoryPath

    /** Returns a lexically normalized path. */
    fun normalize(): RepositoryPath

    /** Returns the parent path, or `null` at a filesystem root. */
    fun parent(): RepositoryPath?

    /** Returns the final path component, or `null` at a filesystem root. */
    fun fileName(): String?

    fun exists(): Boolean

    fun isDirectory(): Boolean

    fun isRegularFile(): Boolean

    /** Reads the complete file as UTF-8 text. */
    fun readText(): String
}

/**
 * A discovered Git directory and its optional working tree.
 *
 * [workTree] is `null` for bare repositories. Discovery cannot read
 * `core.bare`; callers open the [gitDir] through their repository factory,
 * which applies the usual config rules.
 */
data class RepositoryLocation(
    val gitDir: RepositoryPath,
    val workTree: RepositoryPath?
)

/**
 * Common repository discovery for hosts that provide [RepositoryPath].
 *
 * This mirrors the JVM `JvmRepository` search rules:
 *
 * - a directory containing `.git` (directory or `gitdir:` file) is a working
 *   tree;
 * - a `.git` file whose `gitdir:` target is not a valid Git directory is an
 *   error; discovery never falls back to a parent repository in that case;
 * - a bare Git directory is recognized by `HEAD`, `objects` and `refs`;
 * - discovery walks towards the filesystem root;
 * - a `.git` directory found while walking is also treated as a working tree
 *   with its parent as the work tree.
 *
 * The helper is intentionally not wired into the JVM host yet. It exists so
 * JS, Native and Wasm hosts can reuse the same discovery rules without copying
 * platform-specific code.
 */
object RepositoryLocator {
    /** Finds the repository containing [start], walking towards the root. */
    fun locate(start: RepositoryPath): RepositoryLocation {
        if (!start.exists()) throw RepositoryNotFoundException(start.value)
        var candidate: RepositoryPath? = if (start.isDirectory()) {
            start.normalize()
        } else {
            start.normalize().parent()
        }

        while (candidate != null) {
            val directory = candidate
            val dotGit = directory.resolve(".git")
            if (dotGit.isDirectory()) {
                if (isGitDir(dotGit)) {
                    return RepositoryLocation(dotGit, directory)
                }
            } else if (dotGit.isRegularFile()) {
                val gitDir = readGitDirFile(directory)
                if (!isGitDir(gitDir)) {
                    // A .git file is an explicit pointer to the Git directory.
                    // A broken pointer is an error, not permission to keep
                    // searching and operate on some parent repository.
                    throw RepositoryNotFoundException(
                        "${dotGit.value} does not point to a valid repository " +
                            "(gitdir: ${gitDir.value})"
                    )
                }
                return RepositoryLocation(gitDir, directory)
            }

            if (directory.isDirectory() && isGitDir(directory)) {
                val parent = directory.parent()
                return if (directory.fileName() == ".git" && parent != null) {
                    RepositoryLocation(directory, parent)
                } else {
                    RepositoryLocation(directory, null)
                }
            }
            candidate = directory.parent()
        }
        throw RepositoryNotFoundException(start.normalize().value)
    }

    /**
     * Opens [workTree] only when it directly contains a `.git` directory or
     * file, or when it is itself a bare Git directory.
     */
    fun locateAt(workTree: RepositoryPath): RepositoryLocation {
        val normalized = workTree.normalize()
        val dotGit = normalized.resolve(".git")
        return when {
            dotGit.isDirectory() -> requireGitDir(dotGit, normalized)
            dotGit.isRegularFile() -> requireGitDir(readGitDirFile(normalized), normalized)
            isGitDir(normalized) -> RepositoryLocation(normalized, null)
            else -> throw RepositoryNotFoundException(normalized.value)
        }
    }

    /** Validates [gitDir] and returns it as a bare location. */
    fun locateGitDir(gitDir: RepositoryPath): RepositoryLocation {
        val normalized = gitDir.normalize()
        if (!isGitDir(normalized)) throw RepositoryNotFoundException(normalized.value)
        return RepositoryLocation(normalized, null)
    }

    /** Returns true when [path] has the three entries that define a Git dir. */
    fun isGitDir(path: RepositoryPath): Boolean =
        path.isDirectory() &&
            path.resolve("HEAD").isRegularFile() &&
            ((path.resolve("objects").isDirectory() &&
                path.resolve("refs").isDirectory()) ||
                path.resolve("commondir").isRegularFile())

    private fun requireGitDir(
        gitDir: RepositoryPath,
        workTree: RepositoryPath
    ): RepositoryLocation {
        val normalized = gitDir.normalize()
        if (!isGitDir(normalized)) throw RepositoryNotFoundException(normalized.value)
        return RepositoryLocation(normalized, workTree)
    }

    private fun readGitDirFile(workTree: RepositoryPath): RepositoryPath {
        val dotGit = workTree.resolve(".git")
        val text = try {
            dotGit.readText()
        } catch (exception: Exception) {
            throw RepositoryNotFoundException("${dotGit.value}: unable to read gitfile")
        }
        val line = text.lineSequence().firstOrNull()?.trim()
            ?: throw RepositoryNotFoundException("${dotGit.value} is empty")
        if (!line.startsWith("gitdir:")) {
            throw RepositoryNotFoundException(
                "${dotGit.value} does not contain a gitdir line"
            )
        }
        val value = line.substring("gitdir:".length).trim()
        if (value.isEmpty()) {
            throw RepositoryNotFoundException(
                "${dotGit.value} has an empty gitdir value"
            )
        }
        return workTree.resolve(value).normalize()
    }
}
