package org.kgit.core.repo

import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.NioFileStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * JVM path-based helpers for creating, opening and discovering repositories.
 *
 * All paths are converted to absolute, normalized form. A `.git` file containing
 * `gitdir: <path>` (used by linked worktrees and submodules) is followed.
 */
object JvmRepository {
    /** Initializes a repository at [workTreeDir] (or a bare repository in it). */
    fun init(
        workTreeDir: Path,
        bare: Boolean = false,
        initialBranch: String = "main",
        reinitialize: Boolean = false,
        limits: RepositoryLimits? = null
    ): Repository {
        val workTree = workTreeDir.toAbsolutePath().normalize()
        if (bare) {
            return withHostFileReader(
                Repository.init(
                    NioFileStore(workTree),
                    null,
                    initialBranch,
                    reinitialize,
                    limits
                )
            )
        }

        val dotGit = workTree.resolve(".git")
        val gitDirPath = if (Files.isRegularFile(dotGit)) {
            readGitDirFile(workTree)
        } else {
            dotGit
        }
        return withHostFileReader(
            Repository.init(
                NioFileStore(gitDirPath),
                NioFileStore(workTree),
                initialBranch,
                reinitialize,
                limits
            )
        )
    }

    /**
     * Opens a repository whose working tree is [workTreeDir]. The directory must
     * directly contain a `.git` directory or file, or be a bare Git directory.
     */
    fun open(workTreeDir: Path, limits: RepositoryLimits? = null): Repository {
        val workTree = workTreeDir.toAbsolutePath().normalize()
        val dotGit = workTree.resolve(".git")
        when {
            Files.isDirectory(dotGit) -> {
                return openWithGitDir(dotGit, workTree, limits)
            }
            Files.isRegularFile(dotGit) -> {
                return openWithGitDir(readGitDirFile(workTree), workTree, limits)
            }
            isGitDir(workTree) -> return openGitDir(workTree, limits)
            else -> throw RepositoryNotFoundException(workTree.toString())
        }
    }

    /**
     * Opens the Git directory at [gitDirPath]. For non-bare repositories whose
     * directory is named `.git`, the parent is used as the working tree.
     */
    fun openGitDir(gitDirPath: Path, limits: RepositoryLimits? = null): Repository {
        val gitDir = gitDirPath.toAbsolutePath().normalize()
        if (!isGitDir(gitDir)) throw RepositoryNotFoundException(gitDir.toString())

        val config = GitConfig.load(NioFileStore(gitDir), "config", missingOk = true)
        val bare = config.getBoolean("core", null, "bare") ?: true
        if (bare) return openWithGitDir(gitDir, null, limits)

        val workTree = if (gitDir.fileName?.toString() == ".git") {
            gitDir.parent
        } else {
            // A separate Git directory without a .git name cannot reveal its
            // working tree; use the parent as the conventional fallback.
            gitDir.parent
        }
        return openWithGitDir(gitDir, workTree, limits)
    }

    /**
     * Walks up from [start] looking for a working tree (`.git` directory/file) or
     * a bare Git directory.
     *
     * @throws RepositoryNotFoundException when the filesystem root is reached
     * without finding a repository.
     */
    fun discover(start: Path, limits: RepositoryLimits? = null): Repository {
        if (!Files.exists(start)) throw RepositoryNotFoundException(start.toString())
        var candidate: Path? = if (Files.isDirectory(start)) {
            start.toAbsolutePath().normalize()
        } else {
            start.toAbsolutePath().normalize().parent
        }

        while (candidate != null) {
            val directory = candidate
            val dotGit = directory.resolve(".git")
            if (Files.isDirectory(dotGit)) {
                if (isGitDir(dotGit)) return openWithGitDir(dotGit, directory, limits)
            } else if (Files.isRegularFile(dotGit)) {
                val gitDir = readGitDirFile(directory)
                if (!isGitDir(gitDir)) {
                    // A .git file is an explicit pointer to the Git directory.
                    // A broken pointer is an error, not permission to keep
                    // searching and operate on some parent repository.
                    throw RepositoryNotFoundException(
                        "$dotGit does not point to a valid repository (gitdir: $gitDir)"
                    )
                }
                return openWithGitDir(gitDir, directory, limits)
            }

            if (Files.isDirectory(directory) && isGitDir(directory)) {
                return if (directory.fileName?.toString() == ".git" && directory.parent != null) {
                    openWithGitDir(directory, directory.parent, limits)
                } else {
                    openWithGitDir(directory, null, limits)
                }
            }
            candidate = directory.parent
        }
        throw RepositoryNotFoundException(start.toAbsolutePath().normalize().toString())
    }

    private fun openWithGitDir(
        gitDir: Path,
        workTree: Path?,
        limits: RepositoryLimits? = null
    ): Repository {
        val gitStore = NioFileStore(gitDir)
        if (!Repository.isGitDir(gitStore)) throw RepositoryNotFoundException(gitDir.toString())
        val workStore = workTree?.let { NioFileStore(it) }
        return withHostFileReader(Repository.open(gitStore, workStore, limits))
    }

    /**
     * Installs host-filesystem access used by configurations that point outside
     * the repository: the reader for absolute paths and the home directory for
     * `~` expansion in `core.excludesFile`.
     */
    fun withHostFileReader(repository: Repository): Repository {
        repository.externalFileReader = { path ->
            try {
                Files.readAllBytes(Path.of(path))
            } catch (_: Exception) {
                null
            }
        }
        repository.homeDirectory = System.getProperty("user.home")
            ?.takeIf { it.isNotEmpty() }
        return repository
    }

    private fun isGitDir(path: Path): Boolean =
        Files.isDirectory(path) && Repository.isGitDir(NioFileStore(path))

    private fun readGitDirFile(workTree: Path): Path {
        val dotGit = workTree.resolve(".git")
        val text = try {
            Files.readString(dotGit, StandardCharsets.UTF_8)
        } catch (exception: IOException) {
            throw RepositoryNotFoundException("$dotGit: unable to read gitfile")
        }
        val line = text.lineSequence().firstOrNull()?.trim()
            ?: throw RepositoryNotFoundException("$dotGit is empty")
        if (!line.startsWith("gitdir:")) {
            throw RepositoryNotFoundException("$dotGit does not contain a gitdir line")
        }
        val value = line.substring("gitdir:".length).trim()
        if (value.isEmpty()) {
            throw RepositoryNotFoundException("$dotGit has an empty gitdir value")
        }
        val referenced = Path.of(value)
        val resolved = if (referenced.isAbsolute) {
            referenced.normalize()
        } else {
            workTree.resolve(referenced).normalize()
        }
        return resolved
    }
}
