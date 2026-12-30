package org.kgit.cli.host

import org.kgit.core.fs.FileStore
import org.kgit.core.repo.GitConfigHostContext
import org.kgit.core.repo.HostGitConfigDefaults
import org.kgit.core.repo.Repository

/**
 * A binary-safe command output sink.
 *
 * Commands write object payloads and `-z` path records as raw bytes, so sinks
 * must never transcode or append a terminator on their own. Text helpers use
 * UTF-8, matching the rest of the CLI.
 */
interface CliOutput {
    fun writeBytes(data: ByteArray)

    fun writeText(text: String) {
        writeBytes(text.encodeToByteArray())
    }

    fun writeLine(text: String = "") {
        writeText(text)
        writeBytes(byteArrayOf('\n'.code.toByte()))
    }

    fun flush()
}

/**
 * Everything the common CLI needs from its host platform.
 *
 * Command implementations live in `commonMain` and use only this interface for
 * environment variables, standard streams, path handling, time, and repository
 * creation/opening. A host is therefore the single platform boundary:
 *
 * - JVM: `JvmCliHost` over `java.nio.file` and `JvmRepository`;
 * - JS: `JsCliHost`, Wasm: `WasmCliHost`, and Native: `NativeCliHost`
 *   (macOS, Linux and Windows), each providing its own path and filesystem
 *   bindings with a `FileStore` implementation for repository storage.
 *
 * Path values are opaque host strings. Command code may compare them only via
 * [isSamePath] and [pathStartsWith], and may inspect them only via the path
 * helpers below. The initial [cwd] is expected to be absolute and normalized;
 * [resolvePath] returns absolute normalized paths.
 */
interface CliHost {
    val env: Map<String, String>

    /** Initial working directory as a platform path string. */
    val cwd: String

    /** Reads all remaining standard input. */
    fun readStdin(): ByteArray

    /**
     * Reads standard input one record at a time.
     *
     * Records are separated by [terminator]. A trailing terminator does not
     * produce an empty final record, and a final unterminated record is still
     * delivered. The default implementation reads all input first; hosts that
     * can stream, such as the JVM host, override this so batch commands do not
     * buffer unbounded stdin.
     */
    fun readStdinRecords(terminator: Byte, block: (ByteArray) -> Unit) {
        val data = readStdin()
        if (data.isEmpty()) return
        var start = 0
        while (start < data.size) {
            var end = start
            while (end < data.size && data[end] != terminator) end++
            block(data.copyOfRange(start, end))
            if (end >= data.size) return
            start = end + 1
        }
    }

    val stdout: CliOutput
    val stderr: CliOutput

    /** Resolves [value] against [base]; absolute values are normalized. */
    fun resolvePath(base: String, value: String): String

    /** Returns an absolute, lexically normalized path. */
    fun normalizePath(path: String): String

    fun parentPath(path: String): String?

    fun fileName(path: String): String?

    fun isAbsolutePath(path: String): Boolean

    /** Resolves [name] as a sibling of [path] (same parent directory). */
    fun resolveSibling(path: String, name: String): String

    fun isSamePath(left: String, right: String): Boolean

    /** Component-aware `Path.startsWith`; `/a/bc` does not start with `/a/b`. */
    fun pathStartsWith(path: String, prefix: String): Boolean

    /** Returns [path] relative to [base], joined with `/`. */
    fun relativePath(base: String, path: String): String

    fun pathExists(path: String): Boolean

    fun isDirectory(path: String): Boolean

    fun isRegularFile(path: String): Boolean

    /** Returns the direct child names of [path]. */
    fun listDirectory(path: String): List<String>

    fun readFile(path: String): ByteArray

    /**
     * Reads the absolute host path [path], or returns `null` when it does not
     * exist or cannot be read as a regular file.
     *
     * This is the callback installed as `Repository.externalFileReader` for
     * settings such as `core.excludesFile` and external configuration files
     * that live outside the repository's rooted [FileStore].
     */
    fun readHostFile(path: String): ByteArray?

    /** True when the host operating system is Windows. */
    val isWindows: Boolean

    /**
     * The user's home directory, or `null` when the platform does not expose
     * one. JVM hosts include the `user.home` fallback used by Git config
     * loading when `HOME` is unset.
     */
    fun homeDirectory(): String? = HostGitConfigDefaults.homeDirectory(env)

    /**
     * `$XDG_CONFIG_HOME`, or `~/.config` when it is unset, or `null` without a
     * home directory. Shared by configuration layers and repository loading.
     */
    fun xdgConfigHome(): String? =
        HostGitConfigDefaults.xdgConfigHome(env, homeDirectory())

    /**
     * Resolves Git's system configuration file, honoring `GIT_CONFIG_SYSTEM`
     * and the platform default (for example
     * `%PROGRAMFILES%/Git/etc/gitconfig` on Windows and `/etc/gitconfig`
     * elsewhere). Returns `null` when the platform has no default path.
     * `GIT_CONFIG_NOSYSTEM` is applied by callers so `--system` can still
     * address the default file explicitly.
     */
    fun systemConfigPath(baseDir: String = cwd): String? =
        HostGitConfigDefaults.systemConfigPath(
            environment = env,
            isWindows = isWindows,
            basePath = baseDir,
            resolvePath = { base, value -> resolvePath(base, value) },
            normalizePath = { path -> normalizePath(path) },
            isAbsolutePath = { path -> isAbsolutePath(path) }
        )

    fun writeFile(path: String, data: ByteArray)

    fun readText(path: String): String

    fun writeText(path: String, text: String)

    fun createDirectories(path: String)

    /** Creates a uniquely named directory under [parent] and returns its path. */
    fun createTempDirectory(parent: String, prefix: String): String

    /**
     * Moves [source] to [target], atomically when the platform supports it.
     * When [replaceExisting] is true an existing empty directory or file is
     * replaced; otherwise the move fails if [target] exists.
     */
    fun atomicMove(source: String, target: String, replaceExisting: Boolean)

    /** Deletes [path] recursively. A missing path is a no-op. */
    fun deleteRecursively(path: String)

    /** Opens a rooted file store for [path]. */
    fun fileStore(path: String): FileStore

    fun currentEpochSeconds(): Long

    /** Local timezone offset from UTC in minutes at the current instant. */
    fun currentOffsetMinutes(): Int

    /**
     * Opens the repository for command execution. When [gitDirOption] is given
     * it is used directly; otherwise discovery walks up from [workDir].
     */
    fun openRepository(workDir: String, gitDirOption: String?): Repository

    /** Opens a repository rooted directly at [path] (a work tree or Git dir). */
    fun openRepositoryAt(path: String): Repository

    /** Initializes a repository at [path], following `core.bare`. */
    fun initRepository(path: String, bare: Boolean, initialBranch: String): Repository

    /**
     * Initializes a repository with an explicit Git directory. A `null`
     * [workTree] creates a bare repository.
     */
    fun initRepository(
        gitDir: String,
        workTree: String?,
        bare: Boolean,
        initialBranch: String
    ): Repository

    /**
     * Installs host services on a repository opened outside a host factory,
     * such as the external `core.excludesFile` reader and home directory.
     */
    fun attachRepositoryHooks(repository: Repository)

    /** Host path of [repository]'s Git directory. */
    fun gitDirPath(repository: Repository): String

    /** Host path of [repository]'s working tree, or `null` for a bare repo. */
    fun workTreePath(repository: Repository): String?
}

/**
 * Builds the host configuration context shared by [CliHost.openRepository],
 * [CliHost.openRepositoryAt] and [CliHost.initRepository].
 *
 * Relative `GIT_CONFIG_SYSTEM` / `GIT_CONFIG_GLOBAL` values resolve against
 * [basePath], matching how command-line code resolves them against the working
 * directory.
 */
fun CliHost.gitConfigHost(
    basePath: String,
    isWindows: Boolean = this.isWindows,
    canonicalizePath: (String) -> String = { normalizePath(it) },
    readAbsoluteFile: (String) -> ByteArray? = { path -> readHostFile(path) }
): GitConfigHostContext {
    return GitConfigHostContext(
        environment = env,
        homeDirectory = homeDirectory(),
        xdgConfigHome = xdgConfigHome(),
        isWindows = isWindows,
        basePath = basePath,
        resolvePath = { base, value -> resolvePath(base, value) },
        normalizePath = { path -> normalizePath(path) },
        parentPath = { path -> parentPath(path) },
        isAbsolutePath = { path -> isAbsolutePath(path) },
        canonicalizePath = canonicalizePath,
        readFile = readAbsoluteFile
    )
}

/**
 * Installs the host's file reader, home directory, XDG config directory and
 * Windows flag on [repository]. Used by non-JVM hosts after opening or
 * initializing a repository.
 */
fun CliHost.attachHostConfiguration(repository: Repository) {
    val home = homeDirectory()
    val xdg = xdgConfigHome()
    repository.externalFileReader = { path -> readHostFile(path) }
    repository.homeDirectory = home
    repository.xdgConfigHome = xdg
    repository.isWindows = isWindows
    repository.config.xdgConfigHome = xdg
}
