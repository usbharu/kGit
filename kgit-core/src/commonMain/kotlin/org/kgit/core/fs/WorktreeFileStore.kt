package org.kgit.core.fs

/**
 * Presents one logical Git directory while routing individual paths to either
 * a linked worktree's private Git directory or the shared common directory.
 *
 * Git stores a linked worktree's `HEAD`, index, in-progress operation state and
 * `HEAD` reflog inside `<common>/worktrees/<id>`, while objects, refs, config
 * and branch reflogs stay in the common directory. Existing repository code
 * only knows a single [FileStore], so this adapter keeps every caller working
 * unchanged: per-worktree paths are routed to [worktreeGitDir], everything else
 * to [commonDir].
 *
 * Directory listings merge both stores, which is required for the top level,
 * `refs`, and `logs`. Reads prefer the common store for shared paths and the
 * worktree store for private paths.
 */
class WorktreeFileStore(
    private val worktreeGitDir: FileStore,
    private val commonDir: FileStore
) : RootedFileStore {
    override val rootPath: String
        get() = (worktreeGitDir as? RootedFileStore)?.rootPath
            ?: (commonDir as? RootedFileStore)?.rootPath
            ?: ""

    override fun openFileStore(path: String): FileStore? =
        (worktreeGitDir as? RootedFileStore)?.openFileStore(path)
            ?: (commonDir as? RootedFileStore)?.openFileStore(path)

    /** Returns the store that owns [path], using the canonical relative form. */
    fun storeFor(path: String): FileStore {
        val normalized = FileStorePaths.normalize(path)
        return if (isPerWorktree(normalized)) worktreeGitDir else commonDir
    }

    /** True when [path] belongs to this worktree rather than the common dir. */
    fun isPerWorktree(path: String): Boolean {
        if (path.isEmpty()) return false
        // Git writes `<file>.lock` beside the file it protects, so a lock file
        // must be routed exactly like its base path. This covers HEAD.lock,
        // MERGE_HEAD.lock, logs/HEAD.lock and the existing index.lock.
        val basePath = if (path.endsWith(".lock")) path.removeSuffix(".lock") else path
        return when (basePath) {
            "HEAD", "index", "FETCH_HEAD", "ORIG_HEAD", "MERGE_HEAD",
            "MERGE_MSG", "MERGE_MODE", "MERGE_RR", "SQUASH_MSG", "AUTO_MERGE",
            "COMMIT_EDITMSG",
            "CHERRY_PICK_HEAD", "REVERT_HEAD", "REBASE_HEAD", "BISECT_LOG",
            "BISECT_START", "BISECT_NAMES", "BISECT_EXPECTED_REV", "BISECT_TERMS",
            "commondir", "gitdir", "locked", "config.worktree",
            "logs/HEAD" -> true
            "sequencer" -> true
            else -> {
                basePath.startsWith("sequencer/") ||
                    basePath == "refs/bisect" || basePath.startsWith("refs/bisect/") ||
                    basePath == "refs/worktree" || basePath.startsWith("refs/worktree/") ||
                    basePath == "refs/rewritten" || basePath.startsWith("refs/rewritten/") ||
                    basePath == "logs/refs/bisect" ||
                    basePath.startsWith("logs/refs/bisect/") ||
                    basePath == "logs/refs/worktree" ||
                    basePath.startsWith("logs/refs/worktree/") ||
                    basePath == "logs/refs/rewritten" ||
                    basePath.startsWith("logs/refs/rewritten/")
            }
        }
    }

    override fun exists(path: String): Boolean =
        storeFor(path).exists(path) || (!isPerWorktree(FileStorePaths.normalize(path)) &&
            worktreeGitDir.exists(path))

    override fun isDirectory(path: String): Boolean =
        storeFor(path).isDirectory(path) || (!isPerWorktree(FileStorePaths.normalize(path)) &&
            worktreeGitDir.isDirectory(path))

    override fun isFile(path: String): Boolean =
        storeFor(path).isFile(path) || (!isPerWorktree(FileStorePaths.normalize(path)) &&
            worktreeGitDir.isFile(path))

    override fun isRegularFile(path: String): Boolean =
        storeFor(path).isRegularFile(path) ||
            (!isPerWorktree(FileStorePaths.normalize(path)) &&
                worktreeGitDir.isRegularFile(path))

    override fun isSymbolicLink(path: String): Boolean =
        storeFor(path).isSymbolicLink(path) ||
            (!isPerWorktree(FileStorePaths.normalize(path)) &&
                worktreeGitDir.isSymbolicLink(path))

    override fun readSymbolicLink(path: String): String =
        readStore(path).readSymbolicLink(path)

    override fun readSymbolicLinkBytes(path: String): ByteArray =
        readStore(path).readSymbolicLinkBytes(path)

    override fun writeSymbolicLink(path: String, target: String) {
        storeFor(path).writeSymbolicLink(path, target)
    }

    override fun writeSymbolicLinkBytes(path: String, target: ByteArray) {
        storeFor(path).writeSymbolicLinkBytes(path, target)
    }

    override fun isExecutable(path: String): Boolean = storeFor(path).isExecutable(path)

    override fun read(path: String): ByteArray = readStore(path).read(path)

    override fun readRange(path: String, offset: Long, length: Int): ByteArray =
        readStore(path).readRange(path, offset, length)

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        storeFor(path).write(path, data, executable)
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean =
        storeFor(path).createNew(path, data, executable)

    override fun mkdirs(path: String) {
        storeFor(path).mkdirs(path)
    }

    override fun list(path: String): List<FileInfo> {
        val normalized = FileStorePaths.normalize(path)
        val worktreeEntries = if (worktreeGitDir.isDirectory(normalized)) {
            worktreeGitDir.list(normalized)
        } else {
            emptyList()
        }
        if (isPerWorktree(normalized)) return worktreeEntries.sortedBy { it.name }
        val commonEntries = if (commonDir.isDirectory(normalized)) {
            commonDir.list(normalized)
        } else {
            emptyList()
        }
        val merged = LinkedHashMap<String, FileInfo>()
        for (entry in commonEntries) merged[entry.name] = entry
        for (entry in worktreeEntries) merged[entry.name] = entry
        return merged.values.sortedBy { it.name }
    }

    override fun delete(path: String) {
        val normalized = FileStorePaths.normalize(path)
        when {
            isPerWorktree(normalized) -> worktreeGitDir.delete(path)
            commonDir.exists(path) -> commonDir.delete(path)
            else -> worktreeGitDir.delete(path)
        }
    }

    override fun deleteRecursively(path: String) {
        runCatching { commonDir.deleteRecursively(path) }
        if (worktreeGitDir !== commonDir) {
            runCatching { worktreeGitDir.deleteRecursively(path) }
        }
    }

    override fun move(from: String, to: String) {
        val fromStore = storeFor(from)
        val toStore = storeFor(to)
        if (fromStore === toStore || fromStore == toStore) {
            fromStore.move(from, to)
            return
        }
        val data = fromStore.read(from)
        toStore.write(to, data, fromStore.isExecutable(from))
        fromStore.delete(from)
    }

    override fun size(path: String): Long = storeFor(path).size(path)

    override fun lastModified(path: String): Long = storeFor(path).lastModified(path)

    override fun setExecutable(path: String, executable: Boolean) {
        storeFor(path).setExecutable(path, executable)
    }

    private fun readStore(path: String): FileStore {
        val normalized = FileStorePaths.normalize(path)
        if (isPerWorktree(normalized)) return worktreeGitDir
        return if (commonDir.exists(normalized)) commonDir else worktreeGitDir
    }
}
