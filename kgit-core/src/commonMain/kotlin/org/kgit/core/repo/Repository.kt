package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.WorktreeFileStore
import org.kgit.core.index.DirCacheFile
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.storage.ObjectDirectory

/**
 * Evaluates `include` / `includeIf` directives for repository configuration
 * files. [forWorktreeConfig] derives the resolver for `config.worktree`, which
 * lives in the private worktree Git directory rather than the common config
 * directory.
 */
interface RepositoryConfigIncludeResolver {
    fun resolve(section: String, subsection: String?, value: String): GitConfig?

    fun forWorktreeConfig(): RepositoryConfigIncludeResolver

    /** Adapts this resolver to the lambda type consumed by [GitConfig]. */
    fun asGitConfigIncludeResolver(): GitConfigIncludeResolver =
        { section, subsection, value -> resolve(section, subsection, value) }
}

/**
 * Host-independent defaults for locating Git's configuration files.
 *
 * Platform hosts supply the environment and the platform home fallback (the
 * JVM uses `user.home`; JS/Native/Wasm only have environment variables).
 */
object HostGitConfigDefaults {
    fun homeDirectory(
        environment: Map<String, String>,
        platformHome: String? = null
    ): String? =
        environment["HOME"]?.takeIf { it.isNotEmpty() }
            ?: environment["USERPROFILE"]?.takeIf { it.isNotEmpty() }
            ?: platformHome?.takeIf { it.isNotEmpty() }

    fun xdgConfigHome(
        environment: Map<String, String>,
        homeDirectory: String?
    ): String? {
        environment["XDG_CONFIG_HOME"]?.takeIf { it.isNotEmpty() }?.let { return it }
        val home = homeDirectory?.takeIf { it.isNotEmpty() } ?: return null
        return home.trimEnd('/', '\\') + "/.config"
    }

    /**
     * Resolves Git's system configuration path for [environment] and
     * [isWindows], without applying `GIT_CONFIG_NOSYSTEM` (callers decide
     * whether the disabled default applies to their operation).
     */
    fun systemConfigPath(
        environment: Map<String, String>,
        isWindows: Boolean,
        basePath: String,
        resolvePath: (base: String, value: String) -> String,
        normalizePath: (path: String) -> String,
        isAbsolutePath: (path: String) -> Boolean
    ): String? {
        environment["GIT_CONFIG_SYSTEM"]?.let { value ->
            if (value.isEmpty()) return null
            return try {
                if (isAbsolutePath(value)) normalizePath(value) else resolvePath(basePath, value)
            } catch (_: Exception) {
                null
            }
        }
        if (isWindows) {
            val programFiles = environment["PROGRAMFILES"]
                ?: environment["ProgramFiles"]
                ?: return null
            return try {
                resolvePath(programFiles, "Git/etc/gitconfig")
            } catch (_: Exception) {
                null
            }
        }
        return "/etc/gitconfig"
    }
}

/**
 * Path and filesystem services a host provides for loading Git configuration
 * outside the repository (`system`, XDG and global files) and for resolving
 * `include.path` / `includeIf` directives in any configuration file.
 *
 * The implementation is shared by the JVM and the JS / Native / Wasm hosts so
 * precedence and include conditions match Git everywhere. Host paths remain
 * opaque strings; the callbacks own normalization, resolution, canonicalization
 * and absolute file reads.
 *
 * @property basePath directory used to resolve a relative `GIT_CONFIG_SYSTEM`
 * or `GIT_CONFIG_GLOBAL` value.
 * @property readFile reads an absolute host path, returning `null` when it is
 * missing or unreadable.
 */
class GitConfigHostContext(
    val environment: Map<String, String>,
    val homeDirectory: String?,
    val xdgConfigHome: String?,
    val isWindows: Boolean,
    private val basePath: String,
    private val resolvePath: (base: String, value: String) -> String,
    private val normalizePath: (path: String) -> String,
    private val parentPath: (path: String) -> String?,
    private val isAbsolutePath: (path: String) -> Boolean,
    private val canonicalizePath: (path: String) -> String,
    private val readFile: (path: String) -> ByteArray?
) {
    /**
     * Loads Git's system and global configuration layers, ordered from lowest
     * to highest priority, with each file's includes expanded inline.
     */
    fun loadExternalConfigs(gitDir: String): List<GitConfig> {
        val layers = ArrayList<GitConfig>()
        systemConfigPath()?.let { path ->
            loadExpandedConfig(path, gitDir, 0, HashSet())?.let(layers::add)
        }
        for (path in globalConfigPaths()) {
            loadExpandedConfig(path, gitDir, 0, HashSet())?.let(layers::add)
        }
        return layers
    }

    /**
     * Resolves Git's system configuration path, or `null` when it is disabled
     * (`GIT_CONFIG_NOSYSTEM`) or the platform has no default location.
     */
    fun systemConfigPath(): String? {
        if (isGitBooleanTrue(environment["GIT_CONFIG_NOSYSTEM"])) return null
        return HostGitConfigDefaults.systemConfigPath(
            environment = environment,
            isWindows = isWindows,
            basePath = basePath,
            resolvePath = { base, value -> resolvePath(base, value) },
            normalizePath = { path -> normalizePath(path) },
            isAbsolutePath = { path -> isAbsolutePath(path) }
        )
    }

    /** Global configuration files in Git's precedence order (low to high). */
    fun globalConfigPaths(): List<String> {
        environment["GIT_CONFIG_GLOBAL"]?.let { value ->
            if (value.isEmpty()) return emptyList()
            return listOfNotNull(resolveEnvironmentPath(value))
        }
        val paths = ArrayList<String>()
        xdgConfigHome?.takeIf { it.isNotEmpty() }?.let { configHome ->
            safeResolve(configHome, "git/config")?.let(paths::add)
        }
        homeDirectory?.takeIf { it.isNotEmpty() }?.let { home ->
            safeResolve(home, ".gitconfig")?.let(paths::add)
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
    fun repositoryIncludeResolver(gitDir: String): RepositoryConfigIncludeResolver {
        val normalizedGitDir = normalize(gitDir) ?: gitDir
        val commonDir = commonRepositoryDir(normalizedGitDir)
        val configPath = safeResolve(commonDir, "config") ?: "$commonDir/config"
        return ConfigIncludeResolver(normalizedGitDir, configPath)
    }

    /**
     * Resolver for one configuration file's `include`/`includeIf` directives.
     * The config file's own directory is used for relative include paths and
     * `gitdir:./...` conditions, while [normalizedGitDir] remains the worktree
     * Git directory matched by other `gitdir:` conditions.
     */
    private inner class ConfigIncludeResolver(
        private val normalizedGitDir: String,
        private val configPath: String
    ) : RepositoryConfigIncludeResolver {
        private val configDirectory = parentPath(absoluteOrSelf(configPath))
            ?: absoluteOrSelf(configPath)
        private val rootCanonical = canonical(configPath)

        override fun forWorktreeConfig(): RepositoryConfigIncludeResolver {
            val worktreePath = safeResolve(normalizedGitDir, "config.worktree")
                ?: "$normalizedGitDir/config.worktree"
            return ConfigIncludeResolver(normalizedGitDir, worktreePath)
        }

        override fun resolve(section: String, subsection: String?, value: String): GitConfig? {
            if (!includeConditionMatches(section, subsection, normalizedGitDir, configDirectory)) {
                return null
            }
            val includedPath = resolveIncludePath(value, configDirectory) ?: return null
            val active = HashSet<String>()
            active.add(rootCanonical)
            return try {
                loadExpandedConfig(includedPath, normalizedGitDir, 1, active)
            } finally {
                active.clear()
            }
        }
    }

    private fun resolveEnvironmentPath(value: String): String? =
        if (isAbsolute(value)) normalize(value) else safeResolve(basePath, value)

    /** Resolves the common Git directory path for a main or linked worktree. */
    fun commonRepositoryDir(gitDir: String): String {
        val marker = safeResolve(gitDir, "commondir") ?: return gitDir
        val bytes = try {
            readFile(marker)
        } catch (_: Exception) {
            null
        } ?: return gitDir
        val value = bytes.decodeToString().trim()
        if (value.isEmpty()) return gitDir
        return if (isAbsolute(value)) normalize(value) ?: gitDir
        else safeResolve(gitDir, value) ?: gitDir
    }

    private fun loadExpandedConfig(
        path: String,
        gitDir: String,
        depth: Int,
        active: MutableSet<String>
    ): GitConfig? {
        if (depth > MAX_INCLUDE_DEPTH) return null
        val absolute = normalize(path) ?: return null
        val canonical = canonical(absolute)
        if (!active.add(canonical)) return null
        val configDirectory = parentPath(absolute) ?: absolute
        try {
            val raw = loadRawConfig(absolute) ?: return null
            return raw.expandIncludes { section, subsection, value ->
                if (!includeConditionMatches(section, subsection, gitDir, configDirectory)) {
                    return@expandIncludes null
                }
                resolveIncludePath(value, configDirectory)?.let { includedPath ->
                    loadExpandedConfig(includedPath, gitDir, depth + 1, active)
                }
            }
        } finally {
            active.remove(canonical)
        }
    }

    private fun loadRawConfig(path: String): GitConfig? {
        val bytes = try {
            readFile(path)
        } catch (_: Exception) {
            null
        } ?: return null
        return GitConfig.parse(bytes.decodeToString())
    }

    private fun includeConditionMatches(
        section: String,
        subsection: String?,
        gitDir: String,
        configDirectory: String
    ): Boolean {
        if (section.equals("include", ignoreCase = true)) return true
        if (!section.equals("includeif", ignoreCase = true)) return false
        val condition = subsection ?: return false
        return gitDirConditionMatches(condition, gitDir, configDirectory)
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
        gitDir: String,
        configDirectory: String
    ): Boolean {
        val lower = condition.lowercase()
        val ignoreCaseFlag: Boolean
        val rawPattern: String
        when {
            lower.startsWith("gitdir/i:") -> {
                ignoreCaseFlag = true
                rawPattern = condition.substring("gitdir/i:".length)
            }
            lower.startsWith("gitdir:") -> {
                ignoreCaseFlag = false
                rawPattern = condition.substring("gitdir:".length)
            }
            else -> return false
        }

        var pattern = rawPattern.trim()
        if (pattern.isEmpty()) return false
        pattern = expandHomePath(pattern, homeDirectory) ?: return false
        pattern = when {
            pattern.startsWith("./") || pattern.startsWith(".\\") -> {
                // Git resolves relative patterns lexically against the config
                // file directory without collapsing `.` or a trailing slash.
                // The trailing slash is significant: `gitdir:./` becomes
                // `<configDir>/**` and matches entries below the config
                // directory, not the directory itself.
                val base = configDirectory.trimEnd('/', '\\')
                val relative = pattern.substring(2)
                if (relative.isEmpty()) "$base/" else "$base/$relative"
            }
            isAbsolutePattern(pattern) -> pattern
            else -> "**/$pattern"
        }
        pattern = pattern.replace('\\', '/')
        if (pattern.endsWith("/")) pattern += "**"

        val regex = globRegex(pattern, ignoreCaseFlag)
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

    private fun gitDirMatchTargets(gitDir: String): List<String> {
        val targets = LinkedHashSet<String>()
        normalize(gitDir)?.let { targets.add(it.replace('\\', '/')) }
        targets.add(gitDir.replace('\\', '/'))
        targets.add(canonical(gitDir).replace('\\', '/'))
        return targets.toList()
    }

    private fun resolveIncludePath(
        value: String,
        configDirectory: String
    ): String? {
        val expanded = expandHomePath(value.trim(), homeDirectory) ?: return null
        if (expanded.isEmpty()) return null
        return if (isAbsolute(expanded)) {
            normalize(expanded)
        } else {
            safeResolve(configDirectory, expanded)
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

    private fun normalize(path: String): String? = try {
        normalizePath(path)
    } catch (_: Exception) {
        null
    }

    private fun safeResolve(base: String, value: String): String? = try {
        resolvePath(base, value)
    } catch (_: Exception) {
        null
    }

    private fun isAbsolute(path: String): Boolean = try {
        isAbsolutePath(path)
    } catch (_: Exception) {
        false
    }

    private fun canonical(path: String): String = try {
        canonicalizePath(path)
    } catch (_: Exception) {
        normalize(path) ?: path
    }

    private fun absoluteOrSelf(path: String): String = normalize(path) ?: path

    private fun isGitBooleanTrue(value: String?): Boolean = when (value?.trim()?.lowercase()) {
        "true", "yes", "on", "1" -> true
        else -> value?.trim()?.toIntOrNull()?.let { it != 0 } ?: false
    }

    private companion object {
        const val MAX_INCLUDE_DEPTH = 10
    }
}

/**
 * The entry point to a Git repository: a Git directory and an optional working
 * tree.
 *
 * @property gitDir filesystem rooted at the Git directory. For a linked
 * worktree this is the private directory under `<common>/worktrees/<id>` and
 * paths are routed to [commonDir] where Git stores shared state.
 * @property commonDir shared Git directory holding objects, refs, config and
 * branch reflogs. It equals [gitDir] for a main repository.
 * @property workTree filesystem rooted at the working tree, or `null` for a bare
 * repository.
 * @property isBare true when there is no working tree.
 */
class Repository private constructor(
    val gitDir: FileStore,
    val commonDir: FileStore,
    val workTree: FileStore?,
    val isBare: Boolean,
    /** Limits applied to this repository's object database and pack writer. */
    val limits: RepositoryLimits,
    initialConfig: GitConfig
) {
    /**
     * True when paths are compared case-insensitively (`core.ignorecase`).
     *
     * Git sets this on case-insensitive filesystems (macOS, Windows). kGit
     * honours the configured value instead of probing the filesystem again, so
     * a repository that explicitly sets `core.ignorecase=false` keeps
     * case-sensitive path handling even on a case-insensitive volume.
     */
    val ignoreCase: Boolean
        get() = config.getBoolean("core", null, "ignorecase") ?: false

    /** The loose and packed object database. */
    val objectDatabase: ObjectDatabase = ObjectDatabase(
        gitDir = commonDir,
        maxObjectSizeBytes = limits.maxObjectSizeBytes,
        maxIndexSizeBytes = limits.maxIndexSizeBytes,
        maxDeltaDepth = limits.maxDeltaDepth,
        maxCumulativeDeltaBytes = limits.maxCumulativeDeltaBytes
    )

    /**
     * Alternate object directories named by `objects/info/alternates`,
     * recursively and in precedence order.
     *
     * Their loose objects and packs are readable through [objectDatabase], but
     * kGit never writes to or deletes from them.
     */
    val alternateObjectDirectories: List<ObjectDirectory>
        get() = objectDatabase.alternateObjectDirectories

    /** Non-fatal problems encountered while loading alternate object directories. */
    val alternateObjectDiagnostics: List<String>
        get() = objectDatabase.alternateDiagnostics

    /**
     * Commits recorded in `<gitDir>/shallow`, the boundary of a shallow
     * repository.
     *
     * A shallow commit's parents are not present in this repository; history
     * walks must treat the commit as a root instead of reading its parents.
     * Missing or empty `shallow` means the repository is complete, so this is
     * the empty set.
     */
    val shallowCommits: Set<ObjectId> = readShallowCommits(commonDir)

    /** Returns true when [id] is one of this repository's shallow boundaries. */
    fun isShallowBoundary(id: ObjectId): Boolean = id in shallowCommits

    /** Creates a pack writer that uses this repository's configured limits. */
    fun createPackWriter(
        maxObjectCount: Int = limits.maxPackObjects,
        maxPackSizeBytes: Long = limits.maxPackSizeBytes
    ): org.kgit.core.pack.PackWriter = org.kgit.core.pack.PackWriter(
        objectDatabase = objectDatabase,
        gitDir = commonDir,
        maxObjectCount = maxObjectCount,
        maxPackSizeBytes = maxPackSizeBytes,
        maxObjectSizeBytes = limits.maxObjectSizeBytes
    )

    /** The ref database. */
    val refDatabase: RefDatabase = RefDatabase(gitDir, initialConfig)

    /** Locked access to `<gitDir>/index`. */
    val indexFile: DirCacheFile = DirCacheFile(gitDir)

    /**
     * Optional reader for absolute paths outside the Git/working-tree stores,
     * used for `core.excludesFile`. Common code cannot open host paths itself;
     * the JVM repository factory installs a `java.nio.file`-backed reader, while
     * pure in-memory repositories leave this `null` (absolute exclude files are
     * then ignored).
     */
    var externalFileReader: ((String) -> ByteArray?)? = null

    /**
     * Host home directory used to expand `~` in configuration values such as
     * `core.excludesFile`, or `null` when the platform does not expose one.
     *
     * Platform-specific factories (for example `JvmRepository`) populate this
     * from the process environment. Common code and tests may assign a
     * temporary directory without touching the real user home.
     */
    var homeDirectory: String? = null

    /**
     * `$XDG_CONFIG_HOME` (or `~/.config` when unset) supplied by the platform
     * factory. Used for Git's default global ignore file.
     */
    var xdgConfigHome: String? = null

    /**
     * True when the host platform is Windows.
     *
     * Platform factories (for example `JvmRepository`) set this from the host
     * OS so `core.eol=native` can choose CRLF. Pure in-memory repositories and
     * hosts that do not expose platform information leave it `false`, making
     * LF the native line ending.
     */
    var isWindows: Boolean = false

    /**
     * The repository configuration, loaded during [open] and [init].
     *
     * When [open] receives external configurations, this object reads them as
     * lower-priority fallbacks while [render] and [save] only contain values
     * belonging to `<gitDir>/config`. Mutating the returned object does not
     * write it back automatically; call [saveConfig] when persistence is
     * required. Assigning a new [GitConfig] instance does persist it immediately.
     */
    var config: GitConfig = initialConfig
        set(value) {
            field = value
            value.save(commonDir, CONFIG)
        }

    /** Writes [config] back to `<commonDir>/config`. */
    fun saveConfig() {
        config.save(commonDir, CONFIG)
    }

    /** Resolves `HEAD` to a commit id, or `null` for an unborn/detached-missing HEAD. */
    fun headCommitId(): ObjectId? = refDatabase.resolve("HEAD")

    /**
     * Returns the short branch name `HEAD` points at, or `null` when `HEAD` is
     * detached or missing. Unborn branches still return their name.
     */
    fun headBranchName(): String? {
        val head = refDatabase.head() as? SymbolicRef ?: return null
        return if (head.target.startsWith("refs/heads/")) {
            head.target.removePrefix("refs/heads/")
        } else {
            head.target
        }
    }

    /** Appends a reflog line for [refName] (`HEAD` or a full ref name). */
    fun writeReflog(
        refName: String,
        oldId: ObjectId,
        newId: ObjectId,
        ident: org.kgit.core.objects.PersonIdent,
        message: String
    ) {
        ReflogWriter(gitDir, config).append(refName, oldId, newId, ident, message)
    }

    /** Releases resources. Pack readers open files per access and retain no
     * handles, so this is currently a no-op. */
    fun close() {
        // Nothing to release.
    }

    companion object {
        private const val CONFIG = "config"
        private const val SHALLOW = "shallow"
        private const val EXTENSIONS_SECTION = "extensions"

        /**
         * Extension names Git defines. kGit does not implement every one of
         * them, but a version 1 repository that uses them is not malformed and
         * must remain readable. Unknown names are fatal, as in Git.
         */
        private val KNOWN_EXTENSIONS = setOf(
            "noop",
            "worktreeconfig",
            "preciousobjects",
            "partialclone",
            "refstorage",
            "relativeworktrees",
            "compatobjectformat",
            "objectformat"
        )

        /**
         * Reads the shallow boundary file.
         *
         * Git writes one 40-character object id per line. A trailing line break
         * is optional, and CRLF is accepted because the file may have been
         * produced on another platform. Anything else is a corrupt boundary and
         * is reported with its line number rather than silently ignored: a lost
         * boundary makes parents look present-or-missing at random.
         */
        private fun readShallowCommits(gitDir: FileStore): Set<ObjectId> {
            if (!gitDir.isFile(SHALLOW)) return emptySet()
            val text = gitDir.read(SHALLOW).decodeToString()
            if (text.isBlank()) return emptySet()

            val result = LinkedHashSet<ObjectId>()
            val lines = text.split('\n')
            for ((index, rawLine) in lines.withIndex()) {
                val line = rawLine.trim()
                if (line.isEmpty() && index == lines.lastIndex) continue
                if (line.isEmpty()) {
                    throw IllegalStateException(
                        "malformed shallow file at line ${index + 1}: empty line"
                    )
                }
                val id = ObjectId.fromHexOrNull(line)
                if (id == null) {
                    throw IllegalStateException(
                        "malformed shallow file at line ${index + 1}: " +
                            "expected a 40-character object id, got '$line'"
                    )
                }
                result.add(id)
            }
            return result
        }

        /**
         * Creates or reopens a repository in [gitDir].
         *
         * A newly created repository gets `HEAD`, a minimal config, and the
         * standard directory layout. Reopening an existing repository preserves
         * `HEAD` and the config unless [reinitialize] is true.
         */
        fun init(
            gitDir: FileStore,
            workTree: FileStore?,
            initialBranch: String = "main",
            reinitialize: Boolean = false,
            limits: RepositoryLimits? = null,
            externalConfigs: List<GitConfig> = emptyList(),
            ignoreCase: Boolean? = null,
            precomposeUnicode: Boolean? = null,
            localConfigIncludeResolver: RepositoryConfigIncludeResolver? = null
        ): Repository {
            val bare = workTree == null
            if (!RefDatabase(gitDir).isValidRefName("refs/heads/$initialBranch")) {
                throw IllegalArgumentException("invalid initial branch name: $initialBranch")
            }

            val headExisted = gitDir.isFile("HEAD")
            val configExisted = gitDir.exists(CONFIG)
            if (!configExisted) {
                writeInitialConfig(gitDir, bare, ignoreCase, precomposeUnicode)
            } else if (reinitialize) {
                fillMissingInitialConfig(gitDir, bare, ignoreCase, precomposeUnicode)
            }
            if (!headExisted) {
                gitDir.write("HEAD", "ref: refs/heads/$initialBranch\n".encodeToByteArray())
            }

            ensureLayout(gitDir)
            return open(
                gitDir,
                workTree,
                limits,
                externalConfigs,
                localConfigIncludeResolver
            )
        }

        /**
         * Opens an existing repository.
         *
         * @param limits explicit limits, or `null` to read `kgit.*` overrides
         * from the repository configuration.
         * @param externalConfigs lower-priority configurations (system, global)
         * read by the platform factory. They are consulted for values the
         * repository configuration does not set, matching Git's precedence.
         * @param localConfigIncludeResolver optional resolver for `include` /
         * `includeIf` directives in the repository's own config file. Directives
         * are evaluated inline at their file position while mutations, [render]
         * and save continue to target only the repository file itself.
         * @throws RepositoryNotFoundException when [gitDir] does not contain a
         * Git directory.
         * @throws IllegalStateException when the repository format version is
         * not supported.
         */
        fun open(
            gitDir: FileStore,
            workTree: FileStore? = null,
            limits: RepositoryLimits? = null,
            externalConfigs: List<GitConfig> = emptyList(),
            localConfigIncludeResolver: RepositoryConfigIncludeResolver? = null
        ): Repository {
            if (!isGitDir(gitDir)) {
                throw RepositoryNotFoundException("not a git repository: missing HEAD, objects or refs")
            }
            val commonDir = LinkedWorktree.commonDir(gitDir) ?: gitDir
            val linked = commonDir !== gitDir
            val inferredWorkTree = workTree ?: if (linked) {
                LinkedWorktree.workTree(gitDir)
            } else {
                null
            }
            val localConfig = GitConfig.load(commonDir, CONFIG, missingOk = true)
            if (localConfigIncludeResolver != null) {
                localConfig.withInlineIncludes(
                    localConfigIncludeResolver.asGitConfigIncludeResolver()
                )
            }
            if (localConfig.getBoolean(EXTENSIONS_SECTION, null, "worktreeConfig") == true) {
                val worktreeConfig = GitConfig.load(
                    gitDir,
                    "config.worktree",
                    missingOk = true
                )
                localConfigIncludeResolver?.forWorktreeConfig()?.let { resolver ->
                    worktreeConfig.withInlineIncludes(
                        resolver.asGitConfigIncludeResolver()
                    )
                }
                localConfig.withOverrides(listOf(worktreeConfig))
            }
            val config = if (externalConfigs.isEmpty()) {
                localConfig
            } else {
                localConfig.withFallbacks(externalConfigs)
            }
            validateRepositoryFormat(config)
            // `core.bare=true` wins over the caller's notion of a working tree:
            // Git refuses worktree operations for such a repository even when
            // they were started from inside the directory. A linked worktree is
            // never bare, even when its common repository is.
            val configuredBare = config.getBoolean("core", null, "bare")
            val effectiveWorkTree = if (!linked && configuredBare == true) {
                null
            } else {
                inferredWorkTree
            }
            val routedGitDir = if (linked) {
                WorktreeFileStore(gitDir, commonDir)
            } else {
                gitDir
            }
            return Repository(
                routedGitDir,
                commonDir,
                effectiveWorkTree,
                effectiveWorkTree == null,
                limits ?: RepositoryLimits.fromConfig(config),
                config
            )
        }

        /**
         * Validates `core.repositoryformatversion` and, for version 1, the
         * `extensions` section.
         *
         * Git accepts versions 0 and 1. Extensions are only meaningful at
         * version 1; unknown extension names fail hard there, while version 0
         * ignores the section entirely (matching Git). SHA-256 repositories are
         * rejected because kGit only implements SHA-1 object names.
         */
        private fun validateRepositoryFormat(config: GitConfig) {
            val version = config.getInt("core", null, "repositoryformatversion") ?: 0
            when (version) {
                0 -> Unit
                1 -> validateRepositoryExtensions(GitConfig.parse(config.render()))
                else -> throw IllegalStateException(
                    "unsupported repository format version: $version " +
                        "(only 0 and 1 are supported)"
                )
            }
        }

        private fun validateRepositoryExtensions(localConfig: GitConfig) {
            var inExtensions = false
            for (line in localConfig.render().lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    val header = trimmed.substring(1, trimmed.length - 1).trim()
                    inExtensions = header.equals(EXTENSIONS_SECTION, ignoreCase = true)
                    continue
                }
                if (!inExtensions || trimmed.isEmpty()) continue
                val key = trimmed.substringBefore('=').trim()
                if (key.isEmpty()) continue
                if (key.lowercase() !in KNOWN_EXTENSIONS) {
                    throw IllegalStateException("unknown repository extension: $key")
                }
            }
            val objectFormat = localConfig.getString(EXTENSIONS_SECTION, null, "objectFormat")
            if (objectFormat != null && !objectFormat.equals("sha1", ignoreCase = true)) {
                throw IllegalStateException(
                    "unsupported object format: $objectFormat (only sha1 is supported)"
                )
            }
            val refStorage = localConfig.getString(EXTENSIONS_SECTION, null, "refStorage")
            if (refStorage != null && !refStorage.equals("files", ignoreCase = true)) {
                throw IllegalStateException(
                    "unsupported ref storage: $refStorage (only files is supported)"
                )
            }
        }

        /** Returns true when [store] looks like a Git directory. */
        fun isGitDir(store: FileStore): Boolean =
            store.isFile("HEAD") &&
                ((store.isDirectory("objects") && store.isDirectory("refs")) ||
                    store.isFile("commondir"))

        private fun writeInitialConfig(
            gitDir: FileStore,
            bare: Boolean,
            ignoreCase: Boolean?,
            precomposeUnicode: Boolean?
        ) {
            val probe = if (ignoreCase == null || precomposeUnicode == null) {
                probeCaseSettings(gitDir)
            } else {
                null
            }
            val config = GitConfig()
            config.setString("core", null, "repositoryformatversion", "0")
            config.setString("core", null, "filemode", "true")
            config.setString("core", null, "bare", if (bare) "true" else "false")
            if (!bare) {
                config.setString("core", null, "logallrefupdates", "true")
            }
            // An explicitly supplied value is always written, including false.
            // A probed value is only written when true so filesystems that are
            // case-sensitive (and do not normalize Unicode) keep Git's default
            // config shape instead of gaining explicit `false` settings.
            if (ignoreCase != null || probe?.first == true) {
                config.setString(
                    "core",
                    null,
                    "ignorecase",
                    (ignoreCase ?: true).toString()
                )
            }
            if (precomposeUnicode != null || probe?.second == true) {
                config.setString(
                    "core",
                    null,
                    "precomposeunicode",
                    (precomposeUnicode ?: true).toString()
                )
            }
            config.save(gitDir, CONFIG)
        }

        /**
         * Re-initializing an existing repository must not discard user
         * configuration or HEAD. Like Git's re-init, only missing default keys
         * are added, leaving existing values, comments and formatting intact.
         */
        private fun fillMissingInitialConfig(
            gitDir: FileStore,
            bare: Boolean,
            ignoreCase: Boolean?,
            precomposeUnicode: Boolean?
        ) {
            val config = GitConfig.load(gitDir, CONFIG, missingOk = true)
            var changed = false
            fun ensureDefault(key: String, value: String) {
                if (config.getString("core", null, key) == null) {
                    config.setString("core", null, key, value)
                    changed = true
                }
            }
            ensureDefault("repositoryformatversion", "0")
            ensureDefault("filemode", "true")
            ensureDefault("bare", if (bare) "true" else "false")
            if (!bare) {
                ensureDefault("logallrefupdates", "true")
            }
            if (ignoreCase != null) {
                ensureDefault("ignorecase", ignoreCase.toString())
            }
            if (precomposeUnicode != null) {
                ensureDefault("precomposeunicode", precomposeUnicode.toString())
            }
            if (changed) config.save(gitDir, CONFIG)
        }

        /**
         * Probes the Git directory's filesystem for case-insensitivity and
         * Unicode normalization. This mirrors what Git does during `init`, and
         * lets the common `init` path (including clone) write the macOS/Windows
         * settings without a platform API. Failures are treated as negative so
         * a read-only or unusual filesystem never prevents initialization.
         */
        private fun probeCaseSettings(gitDir: FileStore): Pair<Boolean, Boolean> {
            // The name must contain upper-case letters; a lower-case-only probe
            // makes `exists(lowercase())` true on every filesystem.
            var caseFile = "kgit-init-case-probe-A"
            var unicodeFile = "kgit-init-unicode-probe-e\u0301"
            var attempt = 0
            while (attempt < 20 && (
                gitDir.exists(caseFile) ||
                    gitDir.exists(caseFile.lowercase()) ||
                    gitDir.exists(unicodeFile) ||
                    gitDir.exists(composedProbeName(unicodeFile))
                )
            ) {
                attempt++
                caseFile = "kgit-init-case-probe-$attempt-A"
                unicodeFile = "kgit-init-unicode-probe-$attempt-e\u0301"
            }
            if (attempt >= 20) return false to false

            var caseWritten = false
            var unicodeWritten = false
            try {
                gitDir.write(caseFile, ByteArray(0))
                caseWritten = true
                val ignoreCase = gitDir.exists(caseFile.lowercase())

                var precomposeUnicode = false
                try {
                    gitDir.write(unicodeFile, ByteArray(0))
                    unicodeWritten = true
                    precomposeUnicode = gitDir.exists(composedProbeName(unicodeFile))
                } catch (_: Exception) {
                    // Filesystems without Unicode semantics simply report false.
                }
                return ignoreCase to precomposeUnicode
            } catch (_: Exception) {
                return false to false
            } finally {
                if (caseWritten) {
                    try {
                        gitDir.delete(caseFile)
                    } catch (_: Exception) {
                        // Best effort; the probe name is reserved for this check.
                    }
                }
                if (unicodeWritten) {
                    try {
                        gitDir.delete(unicodeFile)
                    } catch (_: Exception) {
                        // Best effort.
                    }
                }
            }
        }

        private fun composedProbeName(name: String): String = name.replace("e\u0301", "\u00e9")

        private fun ensureLayout(gitDir: FileStore) {
            gitDir.mkdirs("objects/info")
            gitDir.mkdirs("objects/pack")
            gitDir.mkdirs("refs/heads")
            gitDir.mkdirs("refs/tags")
            gitDir.mkdirs("info")
            gitDir.mkdirs("hooks")

            if (!gitDir.exists("description")) {
                gitDir.write(
                    "description",
                    "Unnamed repository; edit this file 'description' to name the repository.\n"
                        .encodeToByteArray()
                )
            }
            if (!gitDir.exists("info/exclude")) {
                gitDir.write(
                    "info/exclude",
                    "# Exclude patterns for kGit, one per line.\n".encodeToByteArray()
                )
            }
        }
    }
}
