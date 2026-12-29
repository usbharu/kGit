package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.WorktreeFileStore
import org.kgit.core.index.DirCacheFile
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.storage.ObjectDirectory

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
            localConfigIncludeResolver: GitConfigIncludeResolver? = null
        ): Repository {
            val bare = workTree == null
            if (!RefDatabase(gitDir).isValidRefName("refs/heads/$initialBranch")) {
                throw IllegalArgumentException("invalid initial branch name: $initialBranch")
            }

            val existed = gitDir.isFile("HEAD")
            if (!existed || reinitialize) {
                writeInitialConfig(gitDir, bare, ignoreCase, precomposeUnicode)
                gitDir.write("HEAD", "ref: refs/heads/$initialBranch\n".encodeToByteArray())
            } else if (!gitDir.exists(CONFIG)) {
                writeInitialConfig(gitDir, bare, ignoreCase, precomposeUnicode)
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
            localConfigIncludeResolver: GitConfigIncludeResolver? = null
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
                localConfig.withInlineIncludes(localConfigIncludeResolver)
            }
            if (localConfig.getBoolean(EXTENSIONS_SECTION, null, "worktreeConfig") == true) {
                val worktreeConfig = GitConfig.load(
                    gitDir,
                    "config.worktree",
                    missingOk = true
                )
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
