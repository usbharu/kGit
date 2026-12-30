package org.kgit.cli

import org.kgit.cli.host.CliHost
import org.kgit.cli.host.CliOutput
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.NioFileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.repo.JvmHostEnvironment
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.Repository
import org.kgit.core.util.ByteArrayBuilder
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.TimeZone
import java.util.UUID

/**
 * JVM implementation of the common [CliHost] boundary.
 *
 * Paths are `java.nio.file.Path` values converted to absolute strings at the
 * interface. Repository creation, discovery and host hooks delegate to
 * [JvmRepository], so JVM behavior (including `.git` files and bare discovery)
 * stays in one place.
 */
class JvmCliHost(
    cwd: String,
    override val env: Map<String, String> = System.getenv(),
    private val stdin: InputStream = System.`in`,
    stdout: OutputStream = System.out,
    stderr: OutputStream = System.err,
    hostEnvironment: JvmHostEnvironment? = null
) : CliHost {
    override val cwd: String = Path.of(cwd).toAbsolutePath().normalize().toString()
    override val stdout: CliOutput = StreamCliOutput(stdout)
    override val stderr: CliOutput = StreamCliOutput(stderr)
    override val isWindows: Boolean
        get() = configHostEnvironment.isWindows

    /**
     * The injected environment also drives Git config discovery, so tests and
     * embedders can point HOME/XDG_CONFIG_HOME/GIT_CONFIG_* at a temporary
     * directory instead of the process environment.
     */
    private val configHostEnvironment: JvmHostEnvironment =
        hostEnvironment ?: JvmHostEnvironment(environment = env)

    override fun homeDirectory(): String? = configHostEnvironment.homeDirectory

    override fun xdgConfigHome(): String? = configHostEnvironment.xdgConfigHome

    override fun readStdin(): ByteArray = stdin.readBytes()

    override fun readStdinRecords(terminator: Byte, block: (ByteArray) -> Unit) {
        var record = ByteArrayBuilder()
        val chunk = ByteArray(8192)
        while (true) {
            val count = stdin.read(chunk)
            if (count < 0) break
            var start = 0
            for (index in 0 until count) {
                if (chunk[index] != terminator) continue
                record.write(chunk, start, index - start)
                block(record.toByteArray())
                record = ByteArrayBuilder()
                start = index + 1
            }
            if (start < count) record.write(chunk, start, count - start)
        }
        if (record.size > 0) block(record.toByteArray())
    }

    override fun resolvePath(base: String, value: String): String {
        val path = Path.of(value)
        return if (path.isAbsolute) {
            path.normalize().toString()
        } else {
            Path.of(base).resolve(path).normalize().toString()
        }
    }

    override fun normalizePath(path: String): String =
        Path.of(path).toAbsolutePath().normalize().toString()

    override fun parentPath(path: String): String? =
        Path.of(path).parent?.toString()

    override fun fileName(path: String): String? =
        Path.of(path).fileName?.toString()

    override fun isAbsolutePath(path: String): Boolean =
        Path.of(path).isAbsolute

    override fun resolveSibling(path: String, name: String): String =
        Path.of(path).resolveSibling(name).toString()

    override fun isSamePath(left: String, right: String): Boolean =
        Path.of(left) == Path.of(right)

    override fun pathStartsWith(path: String, prefix: String): Boolean =
        Path.of(path).startsWith(Path.of(prefix))

    override fun relativePath(base: String, path: String): String =
        Path.of(base).relativize(Path.of(path)).joinToString("/") { it.toString() }

    override fun pathExists(path: String): Boolean =
        Files.exists(Path.of(path))

    override fun isDirectory(path: String): Boolean =
        Files.isDirectory(Path.of(path))

    override fun isRegularFile(path: String): Boolean =
        Files.isRegularFile(Path.of(path))

    override fun listDirectory(path: String): List<String> =
        Files.list(Path.of(path)).use { stream ->
            stream.map { it.fileName.toString() }.sorted().toList()
        }

    override fun readFile(path: String): ByteArray =
        Files.readAllBytes(Path.of(path))

    override fun readHostFile(path: String): ByteArray? = try {
        val file = Path.of(path)
        if (Files.isRegularFile(file)) Files.readAllBytes(file) else null
    } catch (_: Exception) {
        null
    }

    override fun writeFile(path: String, data: ByteArray) {
        Files.write(Path.of(path), data)
    }

    override fun readText(path: String): String =
        Files.readString(Path.of(path))

    override fun writeText(path: String, text: String) {
        Files.writeString(Path.of(path), text)
    }

    override fun createDirectories(path: String) {
        Files.createDirectories(Path.of(path))
    }

    override fun createTempDirectory(parent: String, prefix: String): String {
        // Files.createTempDirectory always requests 0700. A clone staging
        // directory is renamed into place unchanged, so use an ordinary
        // directory creation instead: the operating system applies the user's
        // umask, exactly like `git clone` and `mkdir`.
        val parentPath = Path.of(parent)
        repeat(1000) {
            val candidate = parentPath.resolve(prefix + UUID.randomUUID())
            try {
                Files.createDirectory(candidate)
                return candidate.toString()
            } catch (_: FileAlreadyExistsException) {
                // Extremely unlikely; try another name.
            }
        }
        throw java.io.IOException("unable to create a unique temporary directory in $parent")
    }

    override fun atomicMove(source: String, target: String, replaceExisting: Boolean) {
        val from = Path.of(source)
        var to = Path.of(target)

        // `git clone <src> <existing symlink to a directory>` writes through the
        // link and leaves the link itself in place. Moving onto the link would
        // replace the link instead, so resolve it to the directory it names.
        if (Files.isSymbolicLink(to) && Files.exists(to)) {
            to = to.toRealPath()
        }

        // A pre-existing empty destination keeps its own permissions. The
        // staging directory replaces its inode, so carry the mode across.
        val existingPermissions = if (replaceExisting && Files.exists(to)) {
            try {
                Files.getPosixFilePermissions(to)
            } catch (_: UnsupportedOperationException) {
                null
            } catch (_: java.io.IOException) {
                null
            }
        } else {
            null
        }
        if (existingPermissions != null) {
            try {
                Files.setPosixFilePermissions(from, existingPermissions)
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystem: there is no mode to preserve.
            } catch (_: java.io.IOException) {
                // Best effort; the clone itself must still be published.
            }
        }

        val atomicOptions = if (replaceExisting) {
            arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            arrayOf(StandardCopyOption.ATOMIC_MOVE)
        }
        try {
            Files.move(from, to, *atomicOptions)
        } catch (_: AtomicMoveNotSupportedException) {
            if (replaceExisting) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(from, to)
            }
        }
    }

    override fun deleteRecursively(path: String) {
        val target = Path.of(path)
        // NOFOLLOW_LINKS makes a dangling symbolic link itself deletable
        // instead of being mistaken for a missing path.
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return
        Files.walk(target).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    override fun fileStore(path: String): FileStore = NioFileStore(Path.of(path))

    override fun currentEpochSeconds(): Long = System.currentTimeMillis() / 1000L

    override fun currentOffsetMinutes(): Int =
        TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000

    override fun openRepository(workDir: String, gitDirOption: String?): Repository {
        val repository = if (gitDirOption != null) {
            JvmRepository.openGitDir(Path.of(gitDirOption), host = configHostEnvironment)
        } else {
            JvmRepository.discover(Path.of(workDir), host = configHostEnvironment)
        }
        attachRepositoryHooks(repository)
        return repository
    }

    override fun openRepositoryAt(path: String): Repository {
        val repository = JvmRepository.open(Path.of(path), host = configHostEnvironment)
        attachRepositoryHooks(repository)
        return repository
    }

    override fun initRepository(
        path: String,
        bare: Boolean,
        initialBranch: String
    ): Repository {
        val repository = JvmRepository.init(
            Path.of(path),
            bare,
            initialBranch,
            host = configHostEnvironment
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
        val repository = JvmRepository.initWithSeparateGitDir(
            Path.of(gitDir),
            workTree?.let(Path::of),
            bare,
            initialBranch,
            host = configHostEnvironment
        )
        attachRepositoryHooks(repository)
        return repository
    }

    override fun attachRepositoryHooks(repository: Repository) {
        JvmRepository.withHostFileReader(repository, configHostEnvironment)
    }

    override fun gitDirPath(repository: Repository): String =
        (repository.gitDir as? RootedFileStore)?.rootPath
            ?: error("JVM repository Git directory is not rooted")

    override fun workTreePath(repository: Repository): String? =
        (repository.workTree as? RootedFileStore)?.rootPath

    private class StreamCliOutput(private val stream: OutputStream) : CliOutput {
        override fun writeBytes(data: ByteArray) {
            stream.write(data)
        }

        override fun flush() {
            stream.flush()
        }
    }
}
