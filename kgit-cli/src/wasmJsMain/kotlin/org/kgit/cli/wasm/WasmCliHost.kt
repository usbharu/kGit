@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package org.kgit.cli.wasm

import org.kgit.cli.fs.HostPath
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
 * Node.js implementation of the common [CliHost] for Kotlin/Wasm.
 *
 * The common CLI is compiled to WebAssembly; all operating-system access goes
 * through synchronous `process.getBuiltinModule('fs')` bindings in
 * [NodeInterop]. Standard input, output and error use file descriptors so
 * binary object payloads and `-z` records are never transcoded. There is no
 * browser or WASI backend: this host requires Node.js.
 */
class WasmCliHost(
    override val cwd: String = HostPath.normalize(nodeCwd(), nodePlatform() == "win32"),
    envOverrides: Map<String, String> = emptyMap(),
    private val stdinOverride: ByteArray? = null,
    override val stdout: CliOutput = NodeFdCliOutput(1),
    override val stderr: CliOutput = NodeFdCliOutput(2)
) : CliHost {
    private val windows: Boolean = nodePlatform() == "win32"
    override val isWindows: Boolean get() = windows

    override val env: Map<String, String> = NodeEnvironment(envOverrides)

    override fun readStdin(): ByteArray =
        stdinOverride ?: decodeNodeBytes("stdin", nodeReadStdin())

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

    override fun pathExists(path: String): Boolean = nodeFollowedMetadata(path) != null

    override fun isDirectory(path: String): Boolean =
        nodeFollowedMetadata(path)?.isDirectory == true

    override fun isRegularFile(path: String): Boolean =
        nodeFollowedMetadata(path)?.isFile == true

    override fun listDirectory(path: String): List<String> {
        val encoded = nodeListDirectory(path)
        if (encoded.startsWith(NODE_FS_ERROR_PREFIX)) throwNodeError(path, encoded)
        if (!encoded.startsWith("L|")) {
            throw NodeFileSystemException("unexpected Node list result: $encoded")
        }
        val body = encoded.substring(2)
        if (body.isEmpty()) return emptyList()
        return body.split('\n').map { record ->
            nodeNameFromBase64(record.substringBefore('|'))
        }.sorted()
    }

    override fun readFile(path: String): ByteArray =
        decodeNodeBytes(path, nodeReadFile(path))

    override fun readHostFile(path: String): ByteArray? = try {
        if (!isRegularFile(path)) null else decodeNodeBytes(path, nodeReadFile(path))
    } catch (_: Throwable) {
        null
    }

    override fun writeFile(path: String, data: ByteArray) {
        // Match the JVM/JS/Native hosts: write directly, following an existing
        // (or dangling) symbolic link and leaving parent creation to callers.
        decodeNodeUnit(path, nodeWriteFileDirect(path, encodeNodeBase64(data)))
    }

    override fun readText(path: String): String = readFile(path).decodeToString()

    override fun writeText(path: String, text: String) {
        writeFile(path, text.encodeToByteArray())
    }

    override fun createDirectories(path: String) {
        decodeNodeUnit(path, nodeMkdirs(path))
    }

    override fun createTempDirectory(parent: String, prefix: String): String {
        createDirectories(parent)
        // `mkdtemp` creates 0700, which would leak into a clone destination
        // renamed into place. Create a regular directory with the process
        // umask instead, matching `git clone`, the JVM and the other hosts.
        repeat(1000) {
            val candidate = HostPath.resolve(
                parent,
                prefix + Random.nextLong().toULong().toString(16),
                windows
            )
            val encoded = nodeMkdirOnce(candidate)
            if (encoded == "K") return candidate
            val error = nodeError(encoded)
            if (error?.code == "EEXIST") return@repeat
            throwNodeError(candidate, encoded)
        }
        throw NodeFileSystemException("unable to create a temporary directory under $parent")
    }

    override fun atomicMove(source: String, target: String, replaceExisting: Boolean) {
        var effectiveTarget = target
        if (decodeNodeMetadataOrNull(target, nodeLstat(target))?.isSymbolicLink == true) {
            // Resolve a symlink that points at an existing destination so the
            // move writes through the link like the JVM host does.
            val encoded = nodeRealpath(target)
            if (encoded.startsWith("P|")) {
                val resolved = HostPath.normalize(encoded.substring(2), windows)
                if (nodeFollowedMetadata(resolved) != null) {
                    effectiveTarget = resolved
                }
            }
        }
        if (replaceExisting && nodeFollowedMetadata(effectiveTarget) != null) {
            permissionBitsOf(effectiveTarget)?.let { setPermissionBits(source, it) }
        }
        decodeNodeUnit(
            target,
            nodeMove(source, effectiveTarget, replaceExisting)
        )
    }

    override fun deleteRecursively(path: String) {
        // Use lstat semantics so a dangling symbolic link is deleted instead
        // of being mistaken for a missing path.
        if (decodeNodeMetadataOrNull(path, nodeLstat(path)) == null) return
        decodeNodeUnit(path, nodeDeleteRecursively(path))
    }

    private fun permissionBitsOf(path: String): Int? = try {
        if (windows) null else decodeNodeMetadata(path, nodeStat(path)).mode and 0x1FF
    } catch (_: Throwable) {
        null
    }

    private fun setPermissionBits(path: String, bits: Int) {
        if (windows) return
        try {
            decodeNodeUnit(path, nodeChmod(path, bits and 0x1FF))
        } catch (_: Throwable) {
            // Best effort; a non-POSIX filesystem has no mode to preserve.
        }
    }

    override fun fileStore(path: String): FileStore = WasmNodeFileStore(path)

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
            ?: error("Wasm repository Git directory is not rooted")

    override fun workTreePath(repository: Repository): String? =
        (repository.workTree as? RootedFileStore)?.rootPath

    private fun repositoryPath(path: String): RepositoryPath =
        WasmRepositoryPath(HostPath.normalize(path, windows), windows)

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

    private fun canonicalizeConfigPath(path: String): String {
        val encoded = nodeRealpath(path)
        if (encoded.startsWith("P|")) {
            return HostPath.normalize(encoded.substring(2), windows)
        }
        return normalizePath(path)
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

    private class NodeEnvironment(
        private val overrides: Map<String, String>
    ) : Map<String, String> {
        override val size: Int get() = keys.size
        override val keys: Set<String> get() = buildSet {
            addAll(overrides.keys)
            // Enumerating process.env is unnecessary for command execution;
            // overrides are exposed and lookups fall through to Node.
        }
        override val values: Collection<String> get() = keys.mapNotNull { get(it) }
        override val entries: Set<Map.Entry<String, String>>
            get() = keys.mapNotNull { key -> get(key)?.let { key to it } }.toMap().entries

        override fun containsKey(key: String): Boolean = get(key) != null
        override fun containsValue(value: String): Boolean = values.contains(value)
        override fun get(key: String): String? = overrides[key] ?: nodeGetEnv(key)
        override fun isEmpty(): Boolean = keys.isEmpty()
    }
}

private class NodeFdCliOutput(private val fd: Int) : CliOutput {
    override fun writeBytes(data: ByteArray) {
        if (data.isEmpty()) return
        decodeNodeUnit(
            if (fd == 1) "stdout" else "stderr",
            nodeWriteFd(fd, encodeNodeBase64(data))
        )
    }

    override fun flush() {
        // fs.writeSync is unbuffered and completes before process.exit.
    }
}

/**
 * [RepositoryPath] over Node `fs` for repository discovery.
 *
 * Values are absolute, `/`-separated lexical paths. Queries follow symbolic
 * links like the operating system does for `.git` entries.
 */
internal class WasmRepositoryPath(
    override val value: String,
    private val windows: Boolean
) : RepositoryPath {
    override fun resolve(path: String): RepositoryPath =
        WasmRepositoryPath(HostPath.resolve(value, path, windows), windows)

    override fun normalize(): RepositoryPath =
        WasmRepositoryPath(HostPath.normalize(value, windows), windows)

    override fun parent(): RepositoryPath? =
        HostPath.parent(value, windows)?.let { WasmRepositoryPath(it, windows) }

    override fun fileName(): String? = HostPath.fileName(value, windows)

    override fun exists(): Boolean = nodeFollowedMetadata(value) != null

    override fun isDirectory(): Boolean = nodeFollowedMetadata(value)?.isDirectory == true

    override fun isRegularFile(): Boolean = nodeFollowedMetadata(value)?.isFile == true

    override fun readText(): String =
        decodeNodeBytes(value, nodeReadFile(value)).decodeToString()
}

@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
private fun encodeNodeBase64(data: ByteArray): String =
    kotlin.io.encoding.Base64.encode(data)

@JsFun(
    """(path, dataBase64) => {
        try {
            const fs = process.getBuiltinModule('fs');
            const { Buffer } = process.getBuiltinModule('buffer');
            fs.writeFileSync(path, Buffer.from(dataBase64, 'base64'));
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeWriteFileDirect(path: String, dataBase64: String): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            fs.mkdirSync(path);
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeMkdirOnce(path: String): String

@JsFun(
    """(path, mode) => {
        try {
            const fs = process.getBuiltinModule('fs');
            fs.chmodSync(path, mode);
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
internal external fun nodeChmod(path: String, mode: Int): String
