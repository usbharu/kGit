package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.repo.GitConfig
import org.kgit.core.repo.LinkedWorktree
import org.kgit.core.repo.Repository

/** One file, symlink or embedded-repository boundary discovered in the working tree. */
data class WorkTreeFile(
    val path: String,
    val mode: FileMode,
    val size: Long,
    val lastModifiedMillis: Long,
    /**
     * True when [path] names a directory that contains its own `.git` entry.
     * Such a directory is another repository, so its contents are never
     * untracked files of the superproject. [path] then ends in `/`.
     */
    val nestedRepository: Boolean = false
)

/**
 * Scans a working tree without following symbolic links.
 *
 * `.git` files and directories are skipped at every depth, ignored paths are
 * omitted (unless explicitly requested), and symlinks are reported as
 * [FileMode.SYMLINK] with their target length. When the caller asks for
 * nested-repository boundaries, a directory containing its own `.git` entry is
 * reported as one entry instead of being descended into. FIFOs, sockets and device nodes
 * are skipped entirely, as Git does; reading one would block. Directories
 * containing only ignored or non-regular entries are not represented at all
 * because Git's index has no directory entries.
 */
class WorkingTree(
    private val workTree: FileStore,
    private val ignore: IgnoreRules,
    /** Honours `core.ignorecase` when resolving an index path on disk. */
    private val ignoreCase: Boolean = false,
    /**
     * Attributes used to clean working-tree content before hashing. When
     * `null`, a [GitAttributes] built from the repository configuration is used
     * (falling back to the work tree's `.git` directory or `gitdir:` file for
     * callers that only have a work tree).
     */
    private val attributes: GitAttributes? = null,
    /** Repository supplying configuration, attributes and `core.filemode`. */
    private val repository: Repository? = null,
    /** When null, resolved from `core.filemode` (default true). */
    private val fileModeTrusted: Boolean? = null
) {
    private var caseFoldIndex: Map<String, String>? = null

    private val fallbackGitLocations: FallbackGitLocations by lazy {
        resolveFallbackGitLocations()
    }

    private val fallbackConfig: GitConfig by lazy {
        try {
            val commonDir = fallbackGitLocations.commonDir
            if (commonDir == null) {
                GitConfig()
            } else {
                val config = GitConfig.load(commonDir, CONFIG, missingOk = true)
                if (config.getBoolean("extensions", null, "worktreeConfig") == true) {
                    fallbackGitLocations.gitDir?.let { gitDir ->
                        val worktreeConfig = GitConfig.load(
                            gitDir,
                            "config.worktree",
                            missingOk = true
                        )
                        config.withOverrides(listOf(worktreeConfig))
                    }
                }
                config
            }
        } catch (_: Exception) {
            GitConfig()
        }
    }

    private val resolvedAttributes: GitAttributes by lazy {
        attributes ?: repository?.let {
            GitAttributes(workTree, it.config, it.isWindows, gitDir = it.gitDir)
        } ?: GitAttributes(
            workTree,
            fallbackConfig,
            gitDir = fallbackGitLocations.commonDir
        )
    }

    private val resolvedFileModeTrusted: Boolean by lazy {
        fileModeTrusted ?: repository?.config?.getBoolean("core", null, "filemode") ?: try {
            fallbackConfig.getBoolean("core", null, "filemode") ?: true
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Resolves [path] to its actual worktree spelling.
     *
     * The exact spelling always wins. With [ignoreCase] enabled, a missing
     * exact path falls back to the first case-insensitive match in the worktree;
     * otherwise `null` is returned. The returned path is safe to pass back to
     * the underlying [FileStore] even when it uses case-sensitive lookup.
     */
    fun resolvePath(path: String): String? {
        if (workTree.exists(path)) return path
        if (!ignoreCase) return null
        return caseFoldPaths()[foldPath(path)]
    }

    /** Drops the cached case-insensitive path index after worktree changes. */
    fun invalidatePathIndex() {
        caseFoldIndex = null
    }

    private fun foldPath(path: String): String =
        if (ignoreCase) path.lowercase() else path

    private fun caseFoldPaths(): Map<String, String> {
        caseFoldIndex?.let { return it }
        val result = HashMap<String, String>()

        fun visit(directory: String) {
            val children = try {
                workTree.list(directory)
            } catch (_: NoSuchFileException) {
                return
            } catch (_: Exception) {
                return
            }
            for (info in children) {
                if (info.name == DOT_GIT) continue
                val path = if (directory.isEmpty()) info.name else "$directory/${info.name}"
                val key = foldPath(path)
                if (!result.containsKey(key)) result[key] = path
                if (info.isDirectory) visit(path)
            }
        }

        visit("")
        caseFoldIndex = result
        return result
    }

    /**
     * Returns matching files sorted by path.
     *
     * @param pathspecs `.` for everything, or Git-style pathspecs
     * (literal prefixes, `*`, `?`, `[...]`, `**`, and backslash escapes).
     * Absolute paths and `..` components are rejected.
     * @param includeIgnored when true, ignore rules are not applied (used by
     * `git add -f`).
     * @param includeNestedRepositories when true, a directory containing a
     * `.git` entry is reported as a single [WorkTreeFile] whose path ends in
     * `/` instead of being descended into. `git status` and `git ls-files -o`
     * collapse embedded repositories this way.
     */
    fun walk(
        pathspecs: List<String> = listOf("."),
        includeIgnored: Boolean = false,
        includeNestedRepositories: Boolean = false
    ): List<WorkTreeFile> {
        val specs = pathspecs.map { Pathspec.compile(Pathspec.normalize(it)) }
        val all = specs.isEmpty() || specs.any { it.matchesEverything }
        val result = ArrayList<WorkTreeFile>()

        fun walkDirectory(directory: String) {
            val children = try {
                workTree.list(directory)
            } catch (_: NoSuchFileException) {
                return
            } catch (_: Exception) {
                // Git warns about unreadable directories and keeps scanning the
                // rest of the work tree instead of aborting status/add.
                return
            }
            for (info in children) {
                if (info.name == DOT_GIT) continue
                val path = if (directory.isEmpty()) info.name else "$directory/${info.name}"
                if (!couldContain(path, specs, all)) continue

                when {
                    info.isSymbolicLink -> {
                        if (!matchesAny(path, specs, all)) continue
                        if (!includeIgnored && ignore.isIgnored(path, isDirectory = false)) continue
                        result.add(
                            WorkTreeFile(
                                path = path,
                                mode = FileMode.SYMLINK,
                                // FileInfo.size is the raw target length, which
                                // avoids decoding an invalid-UTF-8 target here.
                                size = info.size,
                                lastModifiedMillis = info.lastModified
                            )
                        )
                    }
                    info.isDirectory -> {
                        if (!includeIgnored && ignore.isIgnored(path, isDirectory = true)) continue
                        if (includeNestedRepositories && hasNestedRepository(path)) {
                            val directoryPath = "$path/"
                            if (matchesAny(directoryPath, specs, all)) {
                                result.add(
                                    WorkTreeFile(
                                        path = directoryPath,
                                        mode = FileMode.GITLINK,
                                        size = 0,
                                        lastModifiedMillis = info.lastModified,
                                        nestedRepository = true
                                    )
                                )
                            }
                            continue
                        }
                        walkDirectory(path)
                    }
                    info.isRegularFile -> {
                        if (!matchesAny(path, specs, all)) continue
                        if (!includeIgnored && ignore.isIgnored(path, isDirectory = false)) continue
                        val mode = if (isExecutable(path)) {
                            FileMode.EXECUTABLE_FILE
                        } else {
                            FileMode.REGULAR_FILE
                        }
                        result.add(
                            WorkTreeFile(
                                path = path,
                                mode = mode,
                                size = info.size,
                                lastModifiedMillis = info.lastModified
                            )
                        )
                    }
                    // FIFOs, sockets and device nodes are invisible to Git's
                    // work-tree traversal. Reading one would block forever.
                    else -> Unit
                }
            }
        }

        walkDirectory("")
        result.sortBy { it.path }
        return result
    }

    /**
     * Reads a regular file's bytes, or a symlink's raw target bytes.
     *
     * Non-regular entries are rejected before a read so a FIFO or socket can
     * never block the caller.
     */
    fun readContent(file: WorkTreeFile): ByteArray =
        if (file.mode.isSymlink) {
            workTree.readSymbolicLinkBytes(file.path)
        } else {
            require(workTree.isRegularFile(file.path)) {
                "not a regular file: ${file.path}"
            }
            workTree.read(file.path)
        }

    /** Returns whether the worktree entry itself exists (dangling links count). */
    fun exists(file: WorkTreeFile): Boolean = workTree.exists(file.path)

    /**
     * Returns true when the worktree still has the content and mode recorded in
     * [entry]. Content is always hashed; stat data is only used as a cheap
     * pre-check because a same-second rewrite can hide behind an unchanged
     * mtime.
     */
    fun isUpToDate(entry: DirCacheEntry): Boolean {
        val path = resolvePath(entry.path) ?: return false
        if (entry.mode.isGitlink) return workTree.isDirectory(path)
        if (workTree.isDirectory(path)) return false

        val symbolicLink = workTree.isSymbolicLink(path)
        if (entry.mode.isSymlink != symbolicLink) return false
        if (!symbolicLink) {
            if (!workTree.isRegularFile(path)) return false
            if (resolvedFileModeTrusted && entry.mode.isExecutableFile != isExecutable(path)) {
                return false
            }
            // Do not compare raw byte sizes: `.gitattributes` clean conversion
            // can change the size (for example CRLF in the worktree vs LF in
            // the index), and contentEquals compares the cleaned bytes.
        }
        return contentEquals(entry)
    }

    /** Returns true when the worktree content hashes to the entry's blob id. */
    fun contentEquals(entry: DirCacheEntry): Boolean {
        if (entry.mode.isGitlink) return false
        val path = resolvePath(entry.path) ?: return false
        if (!entry.mode.isSymlink && !workTree.isRegularFile(path)) return false
        val data = try {
            if (entry.mode.isSymlink) {
                workTree.readSymbolicLinkBytes(path)
            } else {
                workTree.read(path)
            }
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: Exception) {
            // An unreadable file is not up to date; Git reports it as modified
            // instead of aborting the whole status/checkout.
            return false
        }
        val cleaned = if (entry.mode.isSymlink) {
            data
        } else {
            resolvedAttributes.clean(entry.path, data)
        }
        return GitObjectCodec.hashObject(ObjectType.BLOB, cleaned) == entry.objectId
    }

    private fun isExecutable(path: String): Boolean = try {
        workTree.isExecutable(path)
    } catch (_: Exception) {
        false
    }

    /**
     * True when [directory] belongs to an embedded repository (a `.git`
     * directory) or a submodule worktree (a `.git` file).
     */
    private fun hasNestedRepository(directory: String): Boolean = try {
        workTree.exists("$directory/.git")
    } catch (_: Exception) {
        false
    }

    private fun couldContain(path: String, specs: List<Pathspec>, all: Boolean): Boolean {
        if (all) return true
        return specs.any { spec ->
            if (spec.hasWildcard) return@any true
            // A backslash may be a literal file-name character, so both the
            // raw pattern spelling and the unescaped literal can name a path.
            literalSpellings(spec).any { literal ->
                val visible = foldPath(path)
                val candidate = foldPath(literal)
                candidate == visible ||
                    candidate.startsWith("$visible/") ||
                    visible.startsWith("$candidate/")
            }
        }
    }

    private fun literalSpellings(spec: Pathspec): List<String> =
        if (spec.rawPattern == spec.literalPath) {
            listOf(spec.literalPath)
        } else {
            listOf(spec.rawPattern, spec.literalPath)
        }

    private fun matchesAny(path: String, specs: List<Pathspec>, all: Boolean): Boolean {
        if (all) return true
        if (Pathspec.matchesAny(path, specs)) return true
        if (!ignoreCase) return false
        // Pathspec matching itself is case-sensitive; core.ignorecase extends
        // literal path lookups to the filesystem's case-insensitive spelling.
        return specs.any { spec ->
            !spec.hasWildcard &&
                spec.rawPattern == spec.literalPath &&
                literalSpellings(spec).any { literal ->
                val visible = foldPath(path)
                val candidate = foldPath(literal)
                if (spec.directoryOnly) {
                    visible.startsWith("$candidate/")
                } else {
                    visible == candidate || visible.startsWith("$candidate/")
                }
            }
        }
    }

    private data class FallbackGitLocations(
        val gitDir: FileStore?,
        val commonDir: FileStore?
    )

    /**
     * Resolves the Git directory (and linked worktree common directory) for
     * callers that did not pass a repository. A `.git` file points at the
     * worktree's private gitdir; its `commondir` file points at the shared
     * directory holding `config` and `info/attributes`.
     */
    private fun resolveFallbackGitLocations(): FallbackGitLocations {
        return try {
            when {
                workTree.isDirectory(DOT_GIT) -> {
                    val gitDir = PrefixFileStore(workTree, DOT_GIT)
                    FallbackGitLocations(gitDir, gitDir)
                }
                workTree.isFile(DOT_GIT) -> resolveGitFileLocations()
                else -> FallbackGitLocations(null, null)
            }
        } catch (_: Exception) {
            FallbackGitLocations(null, null)
        }
    }

    private fun resolveGitFileLocations(): FallbackGitLocations {
        val text = workTree.read(DOT_GIT).decodeToString()
        val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            ?: return FallbackGitLocations(null, null)
        if (!line.startsWith("gitdir:")) return FallbackGitLocations(null, null)
        val value = line.substring("gitdir:".length).trim()
        if (value.isEmpty()) return FallbackGitLocations(null, null)

        val rooted = workTree as? RootedFileStore
        if (rooted != null) {
            val gitDirPath = LinkedWorktree.resolveHostPath(rooted.rootPath, value)
            val gitDir = rooted.openFileStore(gitDirPath)
                ?: return FallbackGitLocations(null, null)
            return FallbackGitLocations(gitDir, resolveCommonDir(gitDir))
        }

        val gitDirPath = resolveWithinStore("", value)
            ?: return FallbackGitLocations(null, null)
        if (!workTree.isDirectory(gitDirPath)) return FallbackGitLocations(null, null)
        val gitDir = PrefixFileStore(workTree, gitDirPath)
        return FallbackGitLocations(gitDir, resolveCommonDirInStore(gitDirPath, gitDir))
    }

    private fun resolveCommonDir(gitDir: FileStore): FileStore {
        if (!gitDir.isFile("commondir")) return gitDir
        val value = try {
            gitDir.read("commondir").decodeToString().trim()
        } catch (_: Exception) {
            ""
        }
        if (value.isEmpty()) return gitDir
        val rooted = gitDir as? RootedFileStore ?: return gitDir
        val path = LinkedWorktree.resolveHostPath(rooted.rootPath, value)
        return rooted.openFileStore(path) ?: gitDir
    }

    private fun resolveCommonDirInStore(gitDirPath: String, gitDir: FileStore): FileStore {
        val commondirPath = storePath(gitDirPath, "commondir")
        if (!workTree.isFile(commondirPath)) return gitDir
        val value = try {
            workTree.read(commondirPath).decodeToString().trim()
        } catch (_: Exception) {
            ""
        }
        if (value.isEmpty()) return gitDir
        val commonPath = resolveWithinStore(gitDirPath, value) ?: return gitDir
        if (!workTree.isDirectory(commonPath)) return gitDir
        return PrefixFileStore(workTree, commonPath)
    }

    private fun storePath(parent: String, child: String): String =
        if (parent.isEmpty()) child else "$parent/$child"

    /** Resolves a relative metadata path inside the work tree store. */
    private fun resolveWithinStore(base: String, value: String): String? {
        val unified = value.replace('\\', '/')
        if (unified.startsWith("/")) return null
        if (unified.length >= 3 && unified[1] == ':' && unified[2] == '/') return null
        val parts = ArrayList<String>()
        if (base.isNotEmpty()) {
            base.split('/').filter { it.isNotEmpty() }.forEach { parts.add(it) }
        }
        for (component in unified.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts.add(component)
            }
        }
        return parts.joinToString("/")
    }

    private companion object {
        const val DOT_GIT = ".git"
        const val CONFIG = "config"
    }
}

/**
 * Inspects an initialized submodule (a gitlink whose worktree directory has a
 * `.git` directory or gitdir file) by opening its repository through a
 * path-prefixed view of the superproject work tree.
 */
internal data class SubmoduleState(
    val head: ObjectId?,
    val dirty: Boolean
)

internal object SubmoduleSupport {
    fun inspect(
        workTree: FileStore,
        path: String,
        untrackedFiles: UntrackedFilesMode = UntrackedFilesMode.NORMAL
    ): SubmoduleState? {
        val gitDirPath = resolveGitDir(workTree, path) ?: return null
        if (!workTree.isDirectory(gitDirPath)) return null
        val repository = try {
            Repository.open(
                PrefixFileStore(workTree, gitDirPath),
                PrefixFileStore(workTree, path)
            )
        } catch (_: Exception) {
            return null
        }
        val head = try {
            repository.headCommitId()
        } catch (_: Exception) {
            null
        }
        val dirty = try {
            StatusService(repository).compute(untrackedFiles).entries.any { it.code != "  " }
        } catch (_: Exception) {
            false
        }
        return SubmoduleState(head, dirty)
    }

    fun isDirty(
        workTree: FileStore,
        path: String,
        untrackedFiles: UntrackedFilesMode = UntrackedFilesMode.NORMAL
    ): Boolean = inspect(workTree, path, untrackedFiles)?.dirty == true

    private fun resolveGitDir(workTree: FileStore, path: String): String? {
        val dotGit = if (path.isEmpty()) ".git" else "$path/.git"
        if (workTree.isDirectory(dotGit)) return dotGit
        if (!workTree.isFile(dotGit)) return null
        val text = try {
            workTree.read(dotGit).decodeToString()
        } catch (_: Exception) {
            return null
        }
        val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        if (!line.startsWith("gitdir:")) return null
        val rawTarget = line.substringAfter("gitdir:").trim().replace('\\', '/')
        if (rawTarget.isEmpty() || rawTarget.startsWith("/")) return null
        val parts = ArrayList<String>()
        val base = path.split('/').filter { it.isNotEmpty() }
        parts.addAll(base)
        for (component in rawTarget.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.size - 1)
                }
                else -> parts.add(component)
            }
        }
        return parts.joinToString("/")
    }
}

/** A [FileStore] view rooted at [prefix] inside [delegate]. */
internal class PrefixFileStore(
    private val delegate: FileStore,
    private val prefix: String
) : FileStore {
    private fun at(path: String): String {
        val normalized = if (path == ".") "" else path
        return if (normalized.isEmpty()) prefix else "$prefix/$normalized"
    }

    override fun exists(path: String): Boolean =
        if (path.isEmpty() || path == ".") delegate.exists(prefix) else delegate.exists(at(path))

    override fun isDirectory(path: String): Boolean = delegate.isDirectory(at(path))
    override fun isFile(path: String): Boolean = delegate.isFile(at(path))
    override fun isRegularFile(path: String): Boolean = delegate.isRegularFile(at(path))
    override fun isSymbolicLink(path: String): Boolean = delegate.isSymbolicLink(at(path))
    override fun readSymbolicLink(path: String): String = delegate.readSymbolicLink(at(path))
    override fun readSymbolicLinkBytes(path: String): ByteArray =
        delegate.readSymbolicLinkBytes(at(path))

    override fun writeSymbolicLink(path: String, target: String) =
        delegate.writeSymbolicLink(at(path), target)

    override fun writeSymbolicLinkBytes(path: String, target: ByteArray) =
        delegate.writeSymbolicLinkBytes(at(path), target)

    override fun isExecutable(path: String): Boolean = delegate.isExecutable(at(path))
    override fun read(path: String): ByteArray = delegate.read(at(path))
    override fun readRange(path: String, offset: Long, length: Int): ByteArray =
        delegate.readRange(at(path), offset, length)

    override fun write(path: String, data: ByteArray, executable: Boolean) =
        delegate.write(at(path), data, executable)

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean =
        delegate.createNew(at(path), data, executable)

    override fun mkdirs(path: String) = delegate.mkdirs(at(path))
    override fun list(path: String): List<org.kgit.core.fs.FileInfo> = delegate.list(at(path))
    override fun delete(path: String) = delegate.delete(at(path))
    override fun deleteRecursively(path: String) = delegate.deleteRecursively(at(path))
    override fun move(from: String, to: String) = delegate.move(at(from), at(to))
    override fun size(path: String): Long = delegate.size(at(path))
    override fun lastModified(path: String): Long = delegate.lastModified(at(path))
    override fun setExecutable(path: String, executable: Boolean) =
        delegate.setExecutable(at(path), executable)
}
