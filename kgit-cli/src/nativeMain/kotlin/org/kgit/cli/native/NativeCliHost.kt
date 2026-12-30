@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package org.kgit.cli.native

import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import org.kgit.cli.fs.HostPath
import org.kgit.cli.fs.OkioFileStore
import org.kgit.cli.fs.OkioRepositoryPath
import org.kgit.cli.host.CliHost
import org.kgit.cli.host.CliOutput
import org.kgit.cli.host.attachHostConfiguration
import org.kgit.cli.host.gitConfigHost
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.repo.GitConfig
import org.kgit.core.repo.Repository
import org.kgit.core.repo.RepositoryLocation
import org.kgit.core.repo.RepositoryLocator
import org.kgit.core.repo.RepositoryPath
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.random.Random

/**
 * POSIX/Native implementation of the common [CliHost].
 *
 * Paths are absolute lexical strings so the same implementation works on
 * macOS and Linux. MinGW builds use the same code with Windows path rules
 * (`C:/...`), and executable-bit operations become no-ops there.
 *
 * Repository storage is Okio's [FileSystem.SYSTEM], wrapped in
 * [OkioFileStore]. Standard streams use the C `stdio`/`read(2)` APIs so binary
 * object payloads are never transcoded.
 */
class NativeCliHost(
    override val cwd: String = nativePlatformCwd(),
    envOverrides: Map<String, String> = emptyMap(),
    private val stdinOverride: ByteArray? = null,
    override val stdout: CliOutput = nativeStdoutOutput(),
    override val stderr: CliOutput = nativeStderrOutput()
) : CliHost {
    private val windows: Boolean = Platform.osFamily == OsFamily.WINDOWS
    override val isWindows: Boolean get() = windows
    private val fileSystem = FileSystem.SYSTEM

    override val env: Map<String, String> = NativeEnvironment(envOverrides)

    override fun readStdin(): ByteArray = stdinOverride ?: nativePlatformReadStdin()

    override fun resolvePath(base: String, value: String): String =
        HostPath.resolve(base, value, windows)

    override fun normalizePath(path: String): String =
        if (HostPath.isAbsolute(path, windows)) {
            HostPath.normalize(path, windows)
        } else {
            HostPath.resolve(cwd, path, windows)
        }

    override fun parentPath(path: String): String? = HostPath.parent(path, windows)

    override fun fileName(path: String): String? = HostPath.fileName(path, windows)

    override fun isAbsolutePath(path: String): Boolean = HostPath.isAbsolute(path, windows)

    override fun resolveSibling(path: String, name: String): String =
        HostPath.resolveSibling(path, name, windows)

    override fun isSamePath(left: String, right: String): Boolean =
        HostPath.isSamePath(left, right, windows)

    override fun pathStartsWith(path: String, prefix: String): Boolean =
        HostPath.pathStartsWith(path, prefix, windows)

    override fun relativePath(base: String, path: String): String =
        HostPath.relativePath(base, path, windows)

    override fun pathExists(path: String): Boolean =
        fileSystem.metadataOrNull(path.toPath()) != null

    override fun isDirectory(path: String): Boolean =
        followedMetadata(path)?.isDirectory == true

    override fun isRegularFile(path: String): Boolean =
        followedMetadata(path)?.isRegularFile == true

    override fun listDirectory(path: String): List<String> =
        fileSystem.list(path.toPath()).map { it.name }.sorted()

    override fun readFile(path: String): ByteArray =
        fileSystem.read(path.toPath()) { readByteArray() }

    override fun readHostFile(path: String): ByteArray? = try {
        if (!isRegularFile(path)) {
            null
        } else {
            fileSystem.read(path.toPath()) { readByteArray() }
        }
    } catch (_: Throwable) {
        null
    }

    override fun writeFile(path: String, data: ByteArray) {
        fileSystem.write(path.toPath()) { write(data) }
    }

    override fun readText(path: String): String =
        fileSystem.read(path.toPath()) { readUtf8() }

    override fun writeText(path: String, text: String) {
        writeFile(path, text.encodeToByteArray())
    }

    override fun createDirectories(path: String) {
        fileSystem.createDirectories(path.toPath())
    }

    override fun createTempDirectory(parent: String, prefix: String): String {
        fileSystem.createDirectories(parent.toPath())
        repeat(32) {
            val candidate = HostPath.resolve(
                parent,
                "$prefix${Random.nextLong().toULong().toString(16)}",
                windows
            )
            try {
                fileSystem.createDirectory(candidate.toPath(), mustCreate = true)
                return candidate
            } catch (exception: IOException) {
                if (fileSystem.metadataOrNull(candidate.toPath()) == null) {
                    throw exception
                }
            }
        }
        throw IOException("could not create a temporary directory under $parent")
    }

    override fun atomicMove(source: String, target: String, replaceExisting: Boolean) {
        val from = source.toPath()
        var to = target.toPath()

        // Writing through an existing symlink to a directory keeps the link,
        // matching `git clone <src> <symlink-to-dir>` and the JVM host.
        if (fileSystem.metadataOrNull(to)?.symlinkTarget != null) {
            try {
                val resolved = fileSystem.canonicalize(to)
                if (fileSystem.metadataOrNull(resolved) != null) {
                    to = resolved
                }
            } catch (_: Throwable) {
                // Dangling or unreadable link: keep the lexical target.
            }
        }
        if (!replaceExisting && fileSystem.metadataOrNull(to) != null) {
            throw IOException("target already exists: $target")
        }
        if (replaceExisting) {
            nativeHostPermissionBits(to.toString())?.let {
                nativeHostSetPermissionBits(from.toString(), it)
            }
        }
        try {
            fileSystem.atomicMove(from, to)
        } catch (first: IOException) {
            if (!replaceExisting || from.parent != to.parent) throw first
            val targetMetadata = try {
                fileSystem.metadataOrNull(to)
            } catch (_: IOException) {
                null
            } ?: throw first
            if (targetMetadata.isDirectory) throw first
            val sourceMetadata = try {
                fileSystem.metadataOrNull(from)
            } catch (_: IOException) {
                null
            } ?: throw first
            if (sourceMetadata.isDirectory) throw first
            if (!isReplaceConflict(first)) throw first
            fileSystem.delete(to, mustExist = false)
            try {
                fileSystem.atomicMove(from, to)
            } catch (_: IOException) {
                throw first
            }
        }
    }

    private fun isReplaceConflict(failure: IOException): Boolean {
        val message = buildString {
            append(failure.message ?: "")
            failure.cause?.let { append(' ').append(it.message ?: "") }
        }.lowercase()
        val notAConflict = listOf(
            "eacces", "eperm", "access is denied", "permission denied", "permission",
            "exdev", "cross-device", "cross device", "enoent", "no such file",
            "enotdir", "not a directory", "enotempty", "directory not empty",
            "eisdir", "is a directory", "enospc", "no space", "disk full",
            "input/output", "eio"
        )
        if (notAConflict.any { it in message }) return false
        return listOf(
            "eexist", "already exists", "file exists", "error_already_exists",
            "error_file_exists", "conflict", "target exists"
        ).any { it in message }
    }

    override fun deleteRecursively(path: String) {
        val target = path.toPath()
        if (fileSystem.metadataOrNull(target) == null) return
        fileSystem.deleteRecursively(target, mustExist = false)
    }

    override fun fileStore(path: String): FileStore = OkioFileStore(fileSystem, path)

    override fun currentEpochSeconds(): Long = nativePlatformEpochSeconds()

    override fun currentOffsetMinutes(): Int = nativePlatformOffsetMinutes()

    override fun openRepository(workDir: String, gitDirOption: String?): Repository {
        val location = if (gitDirOption != null) {
            RepositoryLocator.locateGitDir(repositoryPath(gitDirOption))
        } else {
            RepositoryLocator.locate(repositoryPath(workDir))
        }
        return openLocation(location, inferWorkTree = true)
    }

    override fun openRepositoryAt(path: String): Repository =
        openLocation(RepositoryLocator.locateAt(repositoryPath(path)), inferWorkTree = true)

    override fun initRepository(
        path: String,
        bare: Boolean,
        initialBranch: String
    ): Repository {
        val workTree = HostPath.normalize(path, windows)
        val gitDir = if (bare) workTree else resolveDotGitFile(workTree)
        val configHost = configHost(workTree)
        val repository = Repository.init(
            fileStore(gitDir),
            if (bare) null else fileStore(workTree),
            initialBranch,
            externalConfigs = configHost.loadExternalConfigs(gitDir),
            localConfigIncludeResolver = configHost.repositoryIncludeResolver(gitDir)
        )
        attachRepositoryHooks(repository)
        return repository
    }

    override fun initRepository(
        gitDir: String,
        workTree: String?,
        bare: Boolean,
        initialBranch: String
    ): Repository {
        val configHost = configHost(gitDir)
        val repository = Repository.init(
            fileStore(gitDir),
            if (bare) null else workTree?.let { fileStore(it) },
            initialBranch,
            externalConfigs = configHost.loadExternalConfigs(gitDir),
            localConfigIncludeResolver = configHost.repositoryIncludeResolver(gitDir)
        )
        attachRepositoryHooks(repository)
        return repository
    }

    override fun attachRepositoryHooks(repository: Repository) {
        attachHostConfiguration(repository)
    }

    override fun gitDirPath(repository: Repository): String =
        (repository.gitDir as? RootedFileStore)?.rootPath
            ?: error("Native repository Git directory is not rooted")

    override fun workTreePath(repository: Repository): String? =
        (repository.workTree as? RootedFileStore)?.rootPath

    private fun repositoryPath(path: String): RepositoryPath =
        OkioRepositoryPath(fileSystem, HostPath.normalize(path, windows), windows)

    private fun openLocation(location: RepositoryLocation, inferWorkTree: Boolean): Repository {
        val gitDirPath = location.gitDir.value
        val gitStore = fileStore(gitDirPath)
        var workTree = location.workTree
        if (workTree == null && inferWorkTree) {
            val config = GitConfig.load(gitStore, "config", missingOk = true)
            val bare = config.getBoolean("core", null, "bare") ?: true
            if (!bare) workTree = location.gitDir.parent()
        }
        val configHost = configHost(gitDirPath)
        val repository = Repository.open(
            gitStore,
            workTree?.let { fileStore(it.value) },
            externalConfigs = configHost.loadExternalConfigs(gitDirPath),
            localConfigIncludeResolver = configHost.repositoryIncludeResolver(gitDirPath)
        )
        attachRepositoryHooks(repository)
        return repository
    }

    private fun configHost(gitDir: String) = gitConfigHost(
        basePath = gitDir,
        isWindows = windows,
        canonicalizePath = ::canonicalizeConfigPath
    )

    private fun canonicalizeConfigPath(path: String): String = try {
        fileSystem.canonicalize(path.toPath()).toString()
    } catch (_: Throwable) {
        normalizePath(path)
    }

    private fun resolveDotGitFile(workTree: String): String {
        val dotGit = HostPath.resolve(workTree, ".git", windows)
        if (!isRegularFile(dotGit)) return dotGit
        val text = try {
            readText(dotGit)
        } catch (_: Exception) {
            return dotGit
        }
        val line = text.lineSequence().firstOrNull()?.trim() ?: return dotGit
        if (!line.startsWith("gitdir:")) return dotGit
        val value = line.substringAfter("gitdir:").trim()
        if (value.isEmpty()) return dotGit
        return if (HostPath.isAbsolute(value, windows)) {
            HostPath.normalize(value, windows)
        } else {
            HostPath.resolve(workTree, value, windows)
        }
    }

    private fun followedMetadata(path: String): okio.FileMetadata? {
        val resolved = try {
            fileSystem.canonicalize(path.toPath())
        } catch (_: IOException) {
            return null
        }
        return fileSystem.metadataOrNull(resolved)
    }

    private class NativeEnvironment(
        private val overrides: Map<String, String>
    ) : Map<String, String> {
        override val size: Int get() = overrides.size
        override val keys: Set<String> get() = overrides.keys
        override val values: Collection<String> get() = overrides.values
        override val entries: Set<Map.Entry<String, String>> get() = overrides.entries

        override fun containsKey(key: String): Boolean = get(key) != null
        override fun containsValue(value: String): Boolean = overrides.containsValue(value)
        override fun get(key: String): String? =
            overrides[key] ?: nativePlatformGetEnv(key)
        override fun isEmpty(): Boolean = overrides.isEmpty()
    }
}

/**
 * POSIX permission bits (0..0x1ff) for [path], or `null` on Windows and
 * platforms without mode bits. Implemented in `posixNativeMain` because
 * `nativeMain` is compiled as commonized metadata without C interop.
 */
internal expect fun nativeHostPermissionBits(path: String): Int?

/** Applies POSIX permission bits; a no-op on Windows and non-POSIX hosts. */
internal expect fun nativeHostSetPermissionBits(path: String, bits: Int)
