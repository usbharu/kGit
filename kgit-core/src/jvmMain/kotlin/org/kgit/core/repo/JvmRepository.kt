package org.kgit.core.repo

import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.NioFileStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Host environment used to locate Git's system/global configuration.
 *
 * The defaults reflect the running JVM. Tests and embedders can pass an
 * explicit environment and home directory so that a temporary HOME is used
 * without changing the process environment.
 *
 * @property environment process environment (`HOME`, `XDG_CONFIG_HOME`,
 * `GIT_CONFIG_*`, ...).
 * @property osName value of the `os.name` system property.
 * @property homeDirectory the user's home directory, or `null` when unknown.
 * @property xdgConfigHome `$XDG_CONFIG_HOME`, falling back to
 * `$HOME/.config` when the variable is unset, or `null` without a home.
 */
data class JvmHostEnvironment(
    val environment: Map<String, String> = System.getenv(),
    val osName: String = System.getProperty("os.name").orEmpty(),
    val homeDirectory: String? = HostGitConfigDefaults.homeDirectory(
        environment,
        System.getProperty("user.home")
    ),
    val xdgConfigHome: String? = HostGitConfigDefaults.xdgConfigHome(
        environment,
        homeDirectory
    )
) {
    /** True on Windows, where `core.ignorecase` defaults to true. */
    val isWindows: Boolean
        get() = osName.startsWith("Windows", ignoreCase = true)

    /** True on macOS, where Git also writes `core.precomposeunicode`. */
    val isMac: Boolean
        get() = osName.startsWith("Mac", ignoreCase = true) ||
            osName.contains("Darwin", ignoreCase = true)
}

/**
 * JVM path-based helpers for creating, opening and discovering repositories.
 *
 * All paths are converted to absolute, normalized form. A `.git` file containing
 * `gitdir: <path>` (used by linked worktrees and submodules) is followed.
 *
 * Opening a repository also reads Git's system and global configuration
 * (`/etc/gitconfig`, `$XDG_CONFIG_HOME/git/config`, `~/.gitconfig`) with
 * `include.path` / `includeIf` expansion. Those files are exposed as read-only
 * fallbacks of [Repository.config], so repository-local values keep priority
 * and `saveConfig` never copies global settings into `<gitDir>/config`.
 */
object JvmRepository {
    /** Initializes a repository at [workTreeDir] (or a bare repository in it). */
    fun init(
        workTreeDir: Path,
        bare: Boolean = false,
        initialBranch: String = "main",
        reinitialize: Boolean = false,
        limits: RepositoryLimits? = null,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): Repository {
        val workTree = workTreeDir.toAbsolutePath().normalize()
        if (bare) {
            return withHostFileReader(
                Repository.init(
                    NioFileStore(workTree),
                    null,
                    initialBranch,
                    reinitialize,
                    limits,
                    externalConfigs = loadExternalConfigs(workTree, host),
                    ignoreCase = if (host.isMac || host.isWindows) true else null,
                    precomposeUnicode = if (host.isMac) true else null,
                    localConfigIncludeResolver = repositoryIncludeResolver(workTree, host)
                ),
                host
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
                limits,
                externalConfigs = loadExternalConfigs(gitDirPath, host),
                ignoreCase = if (host.isMac || host.isWindows) true else null,
                precomposeUnicode = if (host.isMac) true else null,
                localConfigIncludeResolver = repositoryIncludeResolver(gitDirPath, host)
            ),
            host
        )
    }

    /**
     * Initializes a repository whose Git directory is separate from its working
     * tree (Git's `--separate-git-dir`). Platform case settings and external
     * configuration are applied exactly as in [init].
     */
    fun initWithSeparateGitDir(
        gitDirPath: Path,
        workTreeDir: Path?,
        bare: Boolean = false,
        initialBranch: String = "main",
        reinitialize: Boolean = false,
        limits: RepositoryLimits? = null,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): Repository {
        val gitDir = gitDirPath.toAbsolutePath().normalize()
        val workTree = if (bare) null else workTreeDir?.toAbsolutePath()?.normalize()
        return withHostFileReader(
            Repository.init(
                NioFileStore(gitDir),
                workTree?.let(::NioFileStore),
                initialBranch,
                reinitialize,
                limits,
                externalConfigs = loadExternalConfigs(gitDir, host),
                ignoreCase = if (host.isMac || host.isWindows) true else null,
                precomposeUnicode = if (host.isMac) true else null,
                localConfigIncludeResolver = repositoryIncludeResolver(gitDir, host)
            ),
            host
        )
    }

    /**
     * Opens a repository whose working tree is [workTreeDir]. The directory must
     * directly contain a `.git` directory or file, or be a bare Git directory.
     */
    fun open(
        workTreeDir: Path,
        limits: RepositoryLimits? = null,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): Repository {
        val workTree = workTreeDir.toAbsolutePath().normalize()
        val dotGit = workTree.resolve(".git")
        when {
            Files.isDirectory(dotGit) -> {
                return openWithGitDir(dotGit, workTree, limits, host)
            }
            Files.isRegularFile(dotGit) -> {
                return openWithGitDir(readGitDirFile(workTree), workTree, limits, host)
            }
            isGitDir(workTree) -> return openGitDir(workTree, limits, host)
            else -> throw RepositoryNotFoundException(workTree.toString())
        }
    }

    /**
     * Opens the Git directory at [gitDirPath]. For non-bare repositories whose
     * directory is named `.git`, the parent is used as the working tree.
     */
    fun openGitDir(
        gitDirPath: Path,
        limits: RepositoryLimits? = null,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): Repository {
        val gitDir = gitDirPath.toAbsolutePath().normalize()
        if (!isGitDir(gitDir)) throw RepositoryNotFoundException(gitDir.toString())

        val configHost = configHost(host)
        val commonDir = Path.of(configHost.commonRepositoryDir(gitDir.toString()))
        val config = GitConfig.load(NioFileStore(commonDir), "config", missingOk = true)
            .withInlineIncludes(configHost.repositoryIncludeResolver(gitDir.toString()))
            .withFallbacks(configHost.loadExternalConfigs(gitDir.toString()))
        val bare = config.getBoolean("core", null, "bare") ?: true
        if (bare) return openWithGitDir(gitDir, null, limits, host)

        val workTree = if (gitDir.fileName?.toString() == ".git") {
            gitDir.parent
        } else {
            // A separate Git directory without a .git name cannot reveal its
            // working tree; use the parent as the conventional fallback.
            gitDir.parent
        }
        return openWithGitDir(gitDir, workTree, limits, host)
    }

    /**
     * Walks up from [start] looking for a working tree (`.git` directory/file) or
     * a bare Git directory.
     *
     * @throws RepositoryNotFoundException when the filesystem root is reached
     * without finding a repository.
     */
    fun discover(
        start: Path,
        limits: RepositoryLimits? = null,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): Repository {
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
                if (isGitDir(dotGit)) return openWithGitDir(dotGit, directory, limits, host)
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
                return openWithGitDir(gitDir, directory, limits, host)
            }

            if (Files.isDirectory(directory) && isGitDir(directory)) {
                return if (directory.fileName?.toString() == ".git" && directory.parent != null) {
                    openWithGitDir(directory, directory.parent, limits, host)
                } else {
                    openWithGitDir(directory, null, limits, host)
                }
            }
            candidate = directory.parent
        }
        throw RepositoryNotFoundException(start.toAbsolutePath().normalize().toString())
    }

    private fun openWithGitDir(
        gitDir: Path,
        workTree: Path?,
        limits: RepositoryLimits?,
        host: JvmHostEnvironment
    ): Repository {
        val gitStore = NioFileStore(gitDir)
        if (!Repository.isGitDir(gitStore)) throw RepositoryNotFoundException(gitDir.toString())
        val workStore = workTree?.let { NioFileStore(it) }
        return withHostFileReader(
            Repository.open(
                gitStore,
                workStore,
                limits,
                externalConfigs = loadExternalConfigs(gitDir, host),
                localConfigIncludeResolver = repositoryIncludeResolver(gitDir, host)
            ),
            host
        )
    }

    /**
     * Installs host-filesystem access used by configurations that point outside
     * the repository: the reader for absolute paths, the home directory for
     * `~` expansion in `core.excludesFile`, and the XDG config directory for
     * Git's default global ignore file.
     */
    fun withHostFileReader(
        repository: Repository,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): Repository {
        repository.externalFileReader = { path ->
            try {
                Files.readAllBytes(Path.of(path))
            } catch (_: Exception) {
                null
            }
        }
        repository.homeDirectory = host.homeDirectory
        repository.xdgConfigHome = host.xdgConfigHome
        repository.isWindows = host.isWindows
        repository.config.xdgConfigHome = host.xdgConfigHome
        return repository
    }

    /**
     * Loads Git's configuration layers that live outside `<commonDir>/config`.
     *
     * The returned list is ordered from lowest to highest priority: system and
     * global files, each with their own includes expanded inline. Repository
     * local config includes are evaluated inline by [Repository.open] through
     * [repositoryIncludeResolver], so local values keep their file-order
     * precedence over both these layers and their own included files.
     */
    internal fun loadExternalConfigs(
        gitDir: Path,
        host: JvmHostEnvironment = JvmHostEnvironment()
    ): List<GitConfig> = configHost(host).loadExternalConfigs(gitDir.toString())

    private fun repositoryIncludeResolver(
        gitDir: Path,
        host: JvmHostEnvironment
    ): GitConfigIncludeResolver =
        configHost(host).repositoryIncludeResolver(gitDir.toString())

    private fun configHost(host: JvmHostEnvironment): GitConfigHostContext =
        GitConfigHostContext(
            environment = host.environment,
            homeDirectory = host.homeDirectory,
            xdgConfigHome = host.xdgConfigHome,
            isWindows = host.isWindows,
            basePath = Path.of("").toAbsolutePath().normalize().toString(),
            resolvePath = { base, value ->
                val path = Path.of(value)
                if (path.isAbsolute) {
                    path.normalize().toString()
                } else {
                    Path.of(base).resolve(path).normalize().toString()
                }
            },
            normalizePath = { path ->
                Path.of(path).toAbsolutePath().normalize().toString()
            },
            parentPath = { path -> Path.of(path).parent?.toString() },
            isAbsolutePath = { path -> Path.of(path).isAbsolute },
            canonicalizePath = { path ->
                try {
                    Path.of(path).toRealPath().toString()
                } catch (_: IOException) {
                    Path.of(path).toAbsolutePath().normalize().toString()
                }
            },
            readFile = { path ->
                try {
                    val file = Path.of(path)
                    if (Files.isRegularFile(file)) Files.readAllBytes(file) else null
                } catch (_: Exception) {
                    null
                }
            }
        )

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
