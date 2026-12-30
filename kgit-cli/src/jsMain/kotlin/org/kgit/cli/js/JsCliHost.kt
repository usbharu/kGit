package org.kgit.cli.js

import okio.NodeJsFileSystem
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
import kotlin.random.Random

/**
 * Node.js implementation of the common [CliHost].
 *
 * Filesystem work goes through Okio's `NodeJsFileSystem`, so repository code
 * uses the same rooted [FileStore] abstraction as the JVM. Standard output is
 * written synchronously to file descriptors 1 and 2; Node's stream API is
 * deliberately avoided because it can buffer output past `process.exit()`.
 */
class JsCliHost(
    override val cwd: String = NodeProcess.cwd(),
    envOverrides: Map<String, String> = emptyMap(),
    private val stdinOverride: ByteArray? = null,
    override val stdout: CliOutput = NodeFdCliOutput(1),
    override val stderr: CliOutput = NodeFdCliOutput(2)
) : CliHost {
    private val windows: Boolean = NodeProcess.platform == "win32"
    override val isWindows: Boolean get() = windows
    private val fileSystem = NodeJsFileSystem

    override val env: Map<String, String> = NodeEnvironment(envOverrides)

    override fun readStdin(): ByteArray = stdinOverride ?: NodeFs.readStdinBase64()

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

    override fun readFile(path: String): ByteArray = NodeFs.readBase64(path).fromNodeBase64()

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
        NodeFs.writeBase64(path, data)
    }

    override fun readText(path: String): String = readFile(path).decodeToString()

    override fun writeText(path: String, text: String) {
        writeFile(path, text.encodeToByteArray())
    }

    override fun createDirectories(path: String) {
        fileSystem.createDirectories(path.toPath())
    }

    override fun createTempDirectory(parent: String, prefix: String): String {
        // Node's `mkdtemp` creates a 0700 directory. A clone staging directory
        // is renamed into place unchanged, so create a regular directory with
        // the process umask instead, matching `git clone` and the JVM host.
        repeat(1000) {
            val candidate = HostPath.resolve(
                parent,
                prefix + Random.nextLong().toULong().toString(16),
                windows
            )
            try {
                fileSystem.createDirectory(candidate.toPath(), mustCreate = true)
                return candidate
            } catch (error: okio.IOException) {
                if (fileSystem.metadataOrNull(candidate.toPath()) == null) throw error
            }
        }
        throw okio.IOException("unable to create a unique temporary directory in $parent")
    }

    override fun atomicMove(source: String, target: String, replaceExisting: Boolean) {
        val from = source.toPath()
        var to = target.toPath()

        // Writing through an existing symlink to a directory keeps the link,
        // exactly like `git clone <src> <symlink-to-dir>` and the JVM host.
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
            throw okio.IOException("target already exists: $target")
        }
        if (replaceExisting) {
            permissionBits(to.toString())?.let { setPermissionBits(from.toString(), it) }
        }
        try {
            fileSystem.atomicMove(from, to)
        } catch (first: okio.IOException) {
            if (!replaceExisting || from.parent != to.parent) throw first
            val targetMetadata = try {
                fileSystem.metadataOrNull(to)
            } catch (_: okio.IOException) {
                null
            } ?: throw first
            if (targetMetadata.isDirectory) throw first
            val sourceMetadata = try {
                fileSystem.metadataOrNull(from)
            } catch (_: okio.IOException) {
                null
            } ?: throw first
            if (sourceMetadata.isDirectory) throw first
            if (!isReplaceConflict(first)) throw first
            fileSystem.delete(to, mustExist = false)
            try {
                fileSystem.atomicMove(from, to)
            } catch (_: okio.IOException) {
                throw first
            }
        }
    }

    private fun isReplaceConflict(failure: okio.IOException): Boolean {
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

    private fun permissionBits(path: String): Int? = try {
        if (windows) null else NodeFs.statSync(path).mode and 0x1FF
    } catch (_: Throwable) {
        null
    }

    private fun setPermissionBits(path: String, bits: Int) {
        if (windows) return
        try {
            NodeFs.chmodSync(path, bits and 0x1FF)
        } catch (_: Throwable) {
            // Best effort; a non-POSIX filesystem has no mode to preserve.
        }
    }

    override fun deleteRecursively(path: String) {
        val target = path.toPath()
        if (fileSystem.metadataOrNull(target) == null) return
        fileSystem.deleteRecursively(target, mustExist = false)
    }

    override fun fileStore(path: String): FileStore = OkioFileStore(fileSystem, path)

    override fun currentEpochSeconds(): Long = (nodeNowMillis() / 1000.0).toLong()

    override fun currentOffsetMinutes(): Int = nodeOffsetMinutes()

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
        val gitDir = if (bare) {
            workTree
        } else {
            resolveDotGitFile(workTree)
        }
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
            ?: error("JS repository Git directory is not rooted")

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
        } catch (_: okio.IOException) {
            return null
        }
        return fileSystem.metadataOrNull(resolved)
    }

    private class NodeEnvironment(
        private val overrides: Map<String, String>
    ) : Map<String, String> {
        override val size: Int get() = overrides.size
        override val keys: Set<String> get() = overrides.keys
        override val values: Collection<String> get() = overrides.values
        override val entries: Set<Map.Entry<String, String>> get() = overrides.entries

        override fun containsKey(key: String): Boolean = get(key) != null
        override fun containsValue(value: String): Boolean = overrides.containsValue(value)
        override fun get(key: String): String? = overrides[key] ?: nodeGetEnv(key)
        override fun isEmpty(): Boolean = overrides.isEmpty()
    }
}

private class NodeFdCliOutput(private val fd: Int) : CliOutput {
    override fun writeBytes(data: ByteArray) {
        NodeFs.writeToFd(fd, data)
    }

    override fun flush() {
        // fs.writeSync is unbuffered for CLI-sized output.
    }
}

@JsFun("() => Date.now()")
private external fun nodeNowMillis(): Double

/**
 * Kotlin/JS does not pass `process.argv` into a `main(args)` wrapper here, so
 * the entry point reads Node's command line directly. A no-argument `main` is
 * also what the executable launcher expects.
 */
fun main() {
    NodeProcess.exit(org.kgit.cli.runCli(nodeCommandLineArgs().toList(), JsCliHost()))
}
