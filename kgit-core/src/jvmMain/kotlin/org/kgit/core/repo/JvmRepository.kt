package org.kgit.core.repo

import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.NioFileStore
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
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
    val homeDirectory: String? = homeDirectoryFrom(environment),
    val xdgConfigHome: String? = xdgConfigHomeFrom(environment, homeDirectory)
) {
    /** True on Windows, where `core.ignorecase` defaults to true. */
    val isWindows: Boolean
        get() = osName.startsWith("Windows", ignoreCase = true)

    /** True on macOS, where Git also writes `core.precomposeunicode`. */
    val isMac: Boolean
        get() = osName.startsWith("Mac", ignoreCase = true) ||
            osName.contains("Darwin", ignoreCase = true)
}

private fun homeDirectoryFrom(environment: Map<String, String>): String? =
    environment["HOME"]?.takeIf { it.isNotEmpty() }
        ?: environment["USERPROFILE"]?.takeIf { it.isNotEmpty() }
        ?: System.getProperty("user.home")?.takeIf { it.isNotEmpty() }

private fun xdgConfigHomeFrom(
    environment: Map<String, String>,
    homeDirectory: String?
): String? {
    environment["XDG_CONFIG_HOME"]?.takeIf { it.isNotEmpty() }?.let { return it }
    val home = homeDirectory?.takeIf { it.isNotEmpty() } ?: return null
    return home.trimEnd('/', '\\') + "/.config"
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

        val commonDir = commonRepositoryDir(gitDir)
        val config = GitConfig.load(NioFileStore(commonDir), "config", missingOk = true)
            .withInlineIncludes(repositoryIncludeResolver(gitDir, host))
            .withFallbacks(loadExternalConfigs(gitDir, host))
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
    ): List<GitConfig> {
        val layers = ArrayList<GitConfig>()

        host.systemConfigPath()?.let { path ->
            loadExpandedConfig(path, gitDir, host, 0, HashSet())?.let(layers::add)
        }
        for (path in host.globalConfigPaths()) {
            loadExpandedConfig(path, gitDir, host, 0, HashSet())?.let(layers::add)
        }

        return layers
    }

    private fun JvmHostEnvironment.systemConfigPath(): Path? {
        if (isGitBooleanTrue(environment["GIT_CONFIG_NOSYSTEM"])) return null
        environment["GIT_CONFIG_SYSTEM"]?.takeIf { it.isNotEmpty() }?.let { value ->
            return pathOrNull(value)
        }
        if (isWindows) {
            val programFiles = environment["PROGRAMFILES"]
                ?: environment["ProgramFiles"]
                ?: return null
            return pathOrNull("$programFiles/Git/etc/gitconfig")
        }
        return Path.of("/etc/gitconfig")
    }

    private fun JvmHostEnvironment.globalConfigPaths(): List<Path> {
        environment["GIT_CONFIG_GLOBAL"]?.takeIf { it.isNotEmpty() }?.let { value ->
            return listOfNotNull(pathOrNull(value))
        }
        val paths = ArrayList<Path>()
        xdgConfigHome?.takeIf { it.isNotEmpty() }?.let { configHome ->
            pathOrNull("$configHome/git/config")?.let(paths::add)
        }
        homeDirectory?.takeIf { it.isNotEmpty() }?.let { home ->
            pathOrNull("$home/.gitconfig")?.let(paths::add)
        }
        return paths
    }

    /**
     * Builds the resolver for `include`/`includeIf` directives in the
     * repository's own config. The config file lives in the common Git
     * directory (which differs from the private directory for a linked
     * worktree), so relative include paths and `./` conditions resolve there,
     * while `gitdir:` conditions still match the worktree's actual Git
     * directory.
     */
    private fun repositoryIncludeResolver(
        gitDir: Path,
        host: JvmHostEnvironment
    ): GitConfigIncludeResolver {
        val configPath = commonRepositoryDir(gitDir).resolve("config")
        val configDirectory = configPath.parent ?: configPath
        return { section, subsection, value ->
            if (!includeConditionMatches(section, subsection, gitDir, configDirectory, host)) {
                null
            } else {
                val includedPath = resolveIncludePath(value, configDirectory, host)
                if (includedPath == null) {
                    null
                } else {
                    val active = HashSet<Path>()
                    active.add(canonicalPath(configPath))
                    try {
                        loadExpandedConfig(includedPath, gitDir, host, 1, active)
                    } finally {
                        active.clear()
                    }
                }
            }
        }
    }

    /** Resolves the common Git directory path for a main or linked worktree. */
    private fun commonRepositoryDir(gitDir: Path): Path {
        val marker = gitDir.resolve("commondir")
        if (!Files.isRegularFile(marker)) return gitDir
        val value = try {
            Files.readAllBytes(marker).decodeToString().trim()
        } catch (_: Exception) {
            return gitDir
        }
        if (value.isEmpty()) return gitDir
        return try {
            val path = Path.of(value)
            (if (path.isAbsolute) path else gitDir.resolve(path)).normalize()
        } catch (_: InvalidPathException) {
            gitDir
        }
    }

    private fun loadExpandedConfig(
        path: Path,
        gitDir: Path,
        host: JvmHostEnvironment,
        depth: Int,
        active: MutableSet<Path>
    ): GitConfig? {
        if (depth > MAX_INCLUDE_DEPTH) return null
        val canonical = canonicalPath(path)
        if (!active.add(canonical)) return null
        val absolute = path.toAbsolutePath().normalize()
        val configDirectory = absolute.parent ?: absolute
        try {
            val raw = loadRawConfig(absolute) ?: return null
            return raw.expandIncludes { section, subsection, value ->
                if (!includeConditionMatches(section, subsection, gitDir, configDirectory, host)) {
                    return@expandIncludes null
                }
                resolveIncludePath(value, configDirectory, host)?.let { includedPath ->
                    loadExpandedConfig(includedPath, gitDir, host, depth + 1, active)
                }
            }
        } finally {
            active.remove(canonical)
        }
    }

    private fun loadRawConfig(path: Path): GitConfig? {
        if (!Files.isRegularFile(path)) return null
        val bytes = try {
            Files.readAllBytes(path)
        } catch (_: Exception) {
            return null
        }
        return GitConfig.parse(bytes.decodeToString())
    }

    private fun includeConditionMatches(
        section: String,
        subsection: String?,
        gitDir: Path,
        configDirectory: Path,
        host: JvmHostEnvironment
    ): Boolean {
        if (section.equals("include", ignoreCase = true)) return true
        if (!section.equals("includeif", ignoreCase = true)) return false
        val condition = subsection ?: return false
        return gitDirConditionMatches(condition, gitDir, configDirectory, host)
    }

    /**
     * Matches `gitdir:` and `gitdir/i:` include conditions.
     *
     * The glob support is intentionally small but anchored. Conditions whose
     * prefix is not understood return false, so kGit never reads an
     * `onbranch:`/`hasconfig:` include it cannot evaluate.
     */
    private fun gitDirConditionMatches(
        condition: String,
        gitDir: Path,
        configDirectory: Path,
        host: JvmHostEnvironment
    ): Boolean {
        val lower = condition.lowercase()
        val ignoreCase: Boolean
        val rawPattern: String
        when {
            lower.startsWith("gitdir/i:") -> {
                ignoreCase = true
                rawPattern = condition.substring("gitdir/i:".length)
            }
            lower.startsWith("gitdir:") -> {
                ignoreCase = false
                rawPattern = condition.substring("gitdir:".length)
            }
            else -> return false
        }

        var pattern = rawPattern.trim()
        if (pattern.isEmpty()) return false
        pattern = expandHomePath(pattern, host.homeDirectory) ?: return false
        pattern = when {
            pattern.startsWith("./") || pattern.startsWith(".\\") -> try {
                configDirectory.resolve(pattern.substring(2)).normalize().toString()
            } catch (_: InvalidPathException) {
                return false
            }
            isAbsolutePattern(pattern) -> pattern
            else -> "**/$pattern"
        }
        pattern = pattern.replace('\\', '/')
        if (pattern.endsWith("/")) pattern += "**"

        val regex = globRegex(pattern, ignoreCase)
        return gitDirMatchTargets(gitDir).any { regex.matches(it) }
    }

    private fun expandHomePath(value: String, homeDirectory: String?): String? {
        if (!value.startsWith("~")) return value
        if (value != "~" && !value.startsWith("~/")) return null
        val home = homeDirectory?.takeIf { it.isNotEmpty() } ?: return null
        if (value == "~") return home
        return home.trimEnd('/', '\\') + "/" + value.substring(2)
    }

    private fun isAbsolutePattern(value: String): Boolean =
        value.startsWith("/") || value.startsWith("\\") ||
            (value.length >= 3 && value[1] == ':' &&
                (value[2] == '/' || value[2] == '\\') && value[0].isLetter())

    private fun gitDirMatchTargets(gitDir: Path): List<String> {
        val targets = LinkedHashSet<String>()
        targets.add(gitDir.toAbsolutePath().normalize().toString())
        try {
            targets.add(gitDir.toRealPath().toString())
        } catch (_: IOException) {
            // The lexical path above is still a useful match target.
        }
        return targets.map { it.replace('\\', '/') }
    }

    private fun resolveIncludePath(
        value: String,
        configDirectory: Path,
        host: JvmHostEnvironment
    ): Path? {
        val expanded = expandHomePath(value.trim(), host.homeDirectory) ?: return null
        if (expanded.isEmpty()) return null
        return try {
            val path = Path.of(expanded)
            if (path.isAbsolute) path.normalize() else configDirectory.resolve(path).normalize()
        } catch (_: InvalidPathException) {
            null
        }
    }

    private fun globRegex(pattern: String, ignoreCase: Boolean): Regex {
        val regex = StringBuilder("^")
        var index = 0
        while (index < pattern.length) {
            when (val character = pattern[index]) {
                '*' -> {
                    var end = index
                    while (end < pattern.length && pattern[end] == '*') end++
                    if (end - index >= 2) {
                        if (end < pattern.length && pattern[end] == '/') {
                            regex.append("(?:.*/)?")
                            end++
                        } else {
                            regex.append(".*")
                        }
                    } else {
                        regex.append("[^/]*")
                    }
                    index = end
                }
                '?' -> {
                    regex.append("[^/]")
                    index++
                }
                '[' -> {
                    val closing = characterClassEnd(pattern, index + 1)
                    if (closing < 0) {
                        regex.append("\\[")
                        index++
                    } else {
                        val content = pattern.substring(index + 1, closing)
                        val negated = content.startsWith("!") || content.startsWith("^")
                        regex.append('[')
                        if (negated) regex.append('^')
                        val body = if (negated) content.substring(1) else content
                        for (part in body) {
                            if (part == '\\' || part == ']' || part == '[') regex.append('\\')
                            regex.append(part)
                        }
                        regex.append(']')
                        index = closing + 1
                    }
                }
                else -> {
                    if (character in "\\.^$|+(){}") regex.append('\\')
                    regex.append(character)
                    index++
                }
            }
        }
        regex.append('$')
        return if (ignoreCase) {
            Regex(regex.toString(), RegexOption.IGNORE_CASE)
        } else {
            Regex(regex.toString())
        }
    }

    private fun characterClassEnd(pattern: String, start: Int): Int {
        var index = start
        if (index < pattern.length && (pattern[index] == '!' || pattern[index] == '^')) index++
        if (index < pattern.length && pattern[index] == ']') index++
        while (index < pattern.length) {
            if (pattern[index] == ']') return index
            index++
        }
        return -1
    }

    private fun canonicalPath(path: Path): Path = try {
        path.toRealPath()
    } catch (_: IOException) {
        path.toAbsolutePath().normalize()
    }

    private fun pathOrNull(value: String): Path? = try {
        Path.of(value)
    } catch (_: InvalidPathException) {
        null
    }

    private fun isGitBooleanTrue(value: String?): Boolean = when (value?.trim()?.lowercase()) {
        "true", "yes", "on", "1" -> true
        else -> value?.trim()?.toIntOrNull()?.let { it != 0 } ?: false
    }

    private const val MAX_INCLUDE_DEPTH = 10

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
