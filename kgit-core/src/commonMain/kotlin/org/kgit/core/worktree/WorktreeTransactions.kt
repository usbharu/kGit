package org.kgit.core.worktree

import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths

/**
 * Thrown before a worktree operation when a tree/index path cannot be
 * represented on the platform filesystem.
 */
class UnrepresentablePathException(message: String) : RuntimeException(message)

/**
 * Validates raw repository path bytes before a worktree mutation.
 *
 * The platform [FileStore] API is string based. A path is only safe to use when
 * decoding it and encoding the decoded string reproduces exactly the original
 * bytes. Distinct byte sequences that decode to the same replacement-character
 * string would otherwise collapse into one worktree operation, so they are
 * rejected as well.
 */
object WorktreePathValidator {
    fun validate(paths: Iterable<ByteArray>, context: String) {
        val seen = HashMap<String, ByteArray>()
        for (pathBytes in paths) {
            if (pathBytes.isEmpty()) {
                throw UnrepresentablePathException(
                    "$context contains an empty path"
                )
            }
            if (pathBytes.any { it == 0.toByte() }) {
                throw UnrepresentablePathException(
                    "$context contains a path with a NUL byte"
                )
            }
            val decoded = pathBytes.decodeToString()
            val roundTripped = decoded.encodeToByteArray()
            if (!roundTripped.contentEquals(pathBytes)) {
                throw UnrepresentablePathException(
                    "$context contains a path that is not valid UTF-8 " +
                        "(raw ${hex(pathBytes)}); refusing to collapse it through the " +
                        "string-based worktree API"
                )
            }
            val previous: ByteArray? = seen[decoded]
            if (previous == null) {
                seen[decoded] = pathBytes.copyOf()
            } else if (!previous.contentEquals(pathBytes)) {
                throw UnrepresentablePathException(
                    "$context contains two distinct raw paths that decode to '$decoded' " +
                        "(${hex(previous)} and ${hex(pathBytes)}); refusing to lose one"
                )
            }
        }
    }

    private fun hex(bytes: ByteArray): String = buildString {
        for (byte in bytes) {
            append(HEX[(byte.toInt() shr 4) and 0x0F])
            append(HEX[byte.toInt() and 0x0F])
        }
    }

    private const val HEX = "0123456789abcdef"
}

/** A saved worktree entry used to roll back a failed update. */
internal sealed interface WorktreeSnapshot {
    data class File(val data: ByteArray, val executable: Boolean) : WorktreeSnapshot
    data class Symlink(val target: String) : WorktreeSnapshot
    data object Directory : WorktreeSnapshot
}

/**
 * Captures and restores worktree paths touched by checkout/reset/merge.
 *
 * Snapshotting is deliberately read-only. [capture] recurses into directories
 * that will be replaced or deleted, so a failed write after a recursive delete
 * can still restore every file and symlink that existed before the operation.
 */
internal object WorktreeTransactions {
    fun capture(
        workTree: FileStore,
        roots: Collection<String>
    ): Map<String, WorktreeSnapshot> {
        val result = LinkedHashMap<String, WorktreeSnapshot>()
        for (root in roots) {
            capturePath(workTree, root, result)
            var parent = FileStorePaths.parent(root)
            while (parent.isNotEmpty()) {
                if (parent !in result && workTree.isDirectory(parent)) {
                    result[parent] = WorktreeSnapshot.Directory
                }
                parent = FileStorePaths.parent(parent)
            }
        }
        return result
    }

    /**
     * Best-effort restoration of [snapshots] after [mutationRoots] may have
     * been written or deleted. Returns human-readable rollback errors instead of
     * throwing so the caller can report the original failure first.
     */
    fun rollback(
        workTree: FileStore,
        snapshots: Map<String, WorktreeSnapshot>,
        mutationRoots: Collection<String>
    ): List<String> {
        val errors = ArrayList<String>()
        val roots = mutationRoots
            .distinct()
            .sortedWith(compareByDescending<String> { depth(it) })
        for (path in roots) {
            try {
                if (!workTree.exists(path)) continue
                if (workTree.isDirectory(path)) {
                    workTree.deleteRecursively(path)
                } else {
                    workTree.delete(path)
                    WorktreeFiles.deleteEmptyParents(workTree, path)
                }
            } catch (exception: Throwable) {
                errors.add("unable to clear '$path': ${describe(exception)}")
            }
        }

        val ordered = snapshots.entries.sortedWith(
            compareBy<Map.Entry<String, WorktreeSnapshot>> { depth(it.key) }
        )
        for ((path, snapshot) in ordered) {
            try {
                when (snapshot) {
                    is WorktreeSnapshot.Directory -> workTree.mkdirs(path)
                    is WorktreeSnapshot.Symlink -> {
                        if (workTree.exists(path) && !workTree.isDirectory(path)) {
                            workTree.delete(path)
                        }
                        workTree.writeSymbolicLink(path, snapshot.target)
                    }
                    is WorktreeSnapshot.File -> {
                        if (workTree.exists(path) && !workTree.isDirectory(path)) {
                            workTree.delete(path)
                        }
                        workTree.write(path, snapshot.data, snapshot.executable)
                    }
                }
            } catch (exception: Throwable) {
                errors.add("unable to restore '$path': ${describe(exception)}")
            }
        }
        return errors
    }

    private fun capturePath(
        workTree: FileStore,
        path: String,
        result: MutableMap<String, WorktreeSnapshot>
    ) {
        if (!workTree.exists(path)) return
        when {
            workTree.isDirectory(path) -> {
                result[path] = WorktreeSnapshot.Directory
                for (info in workTree.list(path)) {
                    capturePath(workTree, "$path/${info.name}", result)
                }
            }
            workTree.isSymbolicLink(path) -> {
                result[path] = WorktreeSnapshot.Symlink(workTree.readSymbolicLink(path))
            }
            else -> {
                result[path] = WorktreeSnapshot.File(
                    data = workTree.read(path),
                    executable = workTree.isExecutable(path)
                )
            }
        }
    }

    private fun depth(path: String): Int = path.count { it == '/' } + 1

    private fun describe(exception: Throwable): String =
        exception.message ?: exception::class.simpleName ?: "unknown error"
}
