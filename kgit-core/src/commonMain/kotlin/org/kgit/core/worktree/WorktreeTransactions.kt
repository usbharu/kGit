package org.kgit.core.worktree

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths

/**
 * Thrown before a worktree operation when a tree/index path is invalid for Git
 * or cannot be represented on the platform filesystem.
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
 *
 * Paths are also checked against Git's `verify_path` rules. A tree entry named
 * `.git` (including case, trailing-dot/space, HFS-ignorable and NTFS 8.3
 * variants) would otherwise escape the work tree and overwrite the repository
 * itself, so such paths are refused before any file is written or deleted.
 */
object WorktreePathValidator {
    fun validate(
        paths: Iterable<ByteArray>,
        context: String,
        windows: Boolean = false
    ) {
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
            validateGitPath(decoded, context, windows)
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

    /**
     * Validates already-decoded paths. Used by [WorktreeTransactions.capture]
     * as a last line of defence for callers that build mutation roots straight
     * from tree paths (merge conflict publication and merge abort).
     */
    internal fun validateText(
        paths: Iterable<String>,
        context: String,
        windows: Boolean = false
    ) {
        for (path in paths) {
            if (path.isEmpty()) {
                throw UnrepresentablePathException("$context contains an empty path")
            }
            if ('\u0000' in path) {
                throw UnrepresentablePathException("$context contains a path with a NUL byte")
            }
            validateGitPath(path, context, windows)
        }
    }

    /**
     * Reproduces the parts of Git's `verify_path` that matter for a worktree
     * rooted at the repository directory. Both `/` and `\` are treated as
     * separators because [FileStorePaths] normalizes backslashes to `/`.
     */
    private fun validateGitPath(path: String, context: String, windows: Boolean) {
        if (path.length >= 2 && isAsciiLetter(path[0]) && path[1] == ':') {
            throw UnrepresentablePathException(
                "$context contains an absolute path '$path'"
            )
        }
        val components = if (windows) path.split('/', '\\') else path.split('/')
        for (component in components) {
            when {
                component.isEmpty() -> throw UnrepresentablePathException(
                    "$context contains a path with an empty component: '$path'"
                )
                component == "." || component == ".." -> throw UnrepresentablePathException(
                    "$context contains an invalid path component '$component' in '$path'"
                )
                isGitDirectoryComponent(component) -> throw UnrepresentablePathException(
                    "$context contains a path that would write into .git: '$path'"
                )
            }
        }
    }

    /**
     * Returns true for `.git` and the spellings that name the same file on
     * case-insensitive, HFS+ or NTFS filesystems, including NTFS alternate
     * data stream forms such as `.git:foo` and `.git::$INDEX_ALLOCATION`
     * (`is_ntfs_dotgit`). `.gitignore` and similar names are deliberately
     * allowed.
     */
    private fun isGitDirectoryComponent(component: String): Boolean {
        if (isGitBaseName(component)) return true
        // On NTFS everything after the first colon is an alternate data stream
        // of the name before it. Windows still resolves the base name, so
        // `.git:stream` or `.git::$INDEX_ALLOCATION` would address `.git`.
        val colon = component.indexOf(':')
        if (colon >= 0) return isGitBaseName(component.substring(0, colon))
        return false
    }

    private fun isGitBaseName(value: String): Boolean {
        val filtered = buildString(value.length) {
            for (character in value) {
                if (!isHfsIgnorable(character)) append(character)
            }
        }
        val normalized = filtered.lowercase().trimEnd('.', ' ')
        return normalized == ".git" || normalized == "git~1"
    }

    /** HFS+ ignores these code points when comparing file names. */
    private fun isHfsIgnorable(character: Char): Boolean {
        val code = character.code
        return code in 0x200C..0x200F ||
            code in 0x202A..0x202E ||
            code in 0x206A..0x206F ||
            (code in 0xF000..0xF0FF && code != 0xF000 && code != 0xF001 && code != 0xF002)
    }

    private fun isAsciiLetter(character: Char): Boolean =
        character in 'a'..'z' || character in 'A'..'Z'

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

    /** Raw link target bytes; decoding as text would corrupt non-UTF-8 links. */
    data class Symlink(val target: ByteArray) : WorktreeSnapshot

    data object Directory : WorktreeSnapshot

    /**
     * A FIFO, socket or device node. Such entries have no readable content, so
     * only their existence is recorded. The platform [FileStore] API cannot
     * recreate them, and rollback reports this instead of silently dropping
     * the original entry.
     */
    data class NonRegular(val description: String) : WorktreeSnapshot

    /**
     * An entry that existed but could not be read. Rollback reports the lost
     * content explicitly rather than pretending the snapshot is complete.
     */
    data class Unreadable(val reason: String) : WorktreeSnapshot
}

/**
 * Captures and restores worktree paths touched by checkout/reset/merge.
 *
 * Snapshotting is deliberately read-only. [capture] recurses into directories
 * that will be replaced or deleted, so a failed write after a recursive delete
 * can still restore every file and symlink that existed before the operation.
 * FIFOs, sockets and device nodes are recorded without being read, and entries
 * that cannot be read are marked so rollback can report the gap explicitly.
 *
 * Callers must validate every path that can reach [capture] with
 * [WorktreePathValidator] first. In particular, a root named `.git` must be
 * rejected before it is snapshotted or mutated.
 */
internal object WorktreeTransactions {
    fun capture(
        workTree: FileStore,
        roots: Collection<String>,
        windows: Boolean = false
    ): Map<String, WorktreeSnapshot> {
        WorktreePathValidator.validateText(roots, "worktree snapshot", windows)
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
        val mutated = mutationRoots.distinct()
        if (mutated.isEmpty()) return errors

        fun inScope(path: String): Boolean =
            mutated.any { path == it || path.startsWith("$it/") }

        val roots = mutated.sortedWith(compareByDescending<String> { depth(it) })
        for (path in roots) {
            val snapshot = snapshots[path]
            try {
                if (!workTree.exists(path)) continue
                // Directories are always cleared and rebuilt from the snapshot:
                // a failed update may have added new entries inside one, and a
                // mere "still a directory" check would leave them behind.
                if (snapshot != null &&
                    snapshot !is WorktreeSnapshot.Directory &&
                    snapshotMatches(workTree, path, snapshot)
                ) {
                    continue
                }
                if (snapshot is WorktreeSnapshot.NonRegular) {
                    if (isNonRegular(workTree, path)) {
                        // The original special file was never replaced; leaving
                        // it alone is the only faithful rollback possible.
                        continue
                    }
                    errors.add(
                        "unable to restore '$path': original entry was a " +
                            "${snapshot.description}, which this filesystem API cannot recreate"
                    )
                    continue
                }
                if (snapshot is WorktreeSnapshot.Unreadable) {
                    // The entry still exists but its content cannot be compared.
                    // It was untouched if the operation did not get this far;
                    // the caller records the path only when it mutates it.
                    continue
                }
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

        val ordered = snapshots.entries
            .filter { inScope(it.key) }
            .sortedWith(compareBy<Map.Entry<String, WorktreeSnapshot>> { depth(it.key) })
        for ((path, snapshot) in ordered) {
            try {
                if (snapshotMatches(workTree, path, snapshot)) continue
                when (snapshot) {
                    is WorktreeSnapshot.Directory -> workTree.mkdirs(path)
                    is WorktreeSnapshot.Symlink -> {
                        if (workTree.exists(path) && !workTree.isDirectory(path)) {
                            workTree.delete(path)
                        }
                        workTree.writeSymbolicLinkBytes(path, snapshot.target)
                    }
                    is WorktreeSnapshot.File -> {
                        if (workTree.exists(path) && !workTree.isDirectory(path)) {
                            workTree.delete(path)
                        }
                        workTree.write(path, snapshot.data, snapshot.executable)
                    }
                    is WorktreeSnapshot.NonRegular -> {
                        if (!isNonRegular(workTree, path)) {
                            errors.add(
                                "unable to restore '$path': original entry was a " +
                                    "${snapshot.description}, which this filesystem API cannot recreate"
                            )
                        }
                    }
                    is WorktreeSnapshot.Unreadable -> {
                        if (!workTree.exists(path)) {
                            errors.add(
                                "unable to restore '$path': the original entry could not be read " +
                                    "(${snapshot.reason})"
                            )
                        }
                    }
                }
            } catch (exception: Throwable) {
                errors.add("unable to restore '$path': ${describe(exception)}")
            }
        }
        return errors
    }

    private fun snapshotMatches(
        workTree: FileStore,
        path: String,
        snapshot: WorktreeSnapshot
    ): Boolean = try {
        if (!workTree.exists(path)) {
            false
        } else {
            when (snapshot) {
                is WorktreeSnapshot.Directory -> workTree.isDirectory(path)
                is WorktreeSnapshot.Symlink ->
                    workTree.isSymbolicLink(path) &&
                        workTree.readSymbolicLinkBytes(path).contentEquals(snapshot.target)
                is WorktreeSnapshot.File ->
                    !workTree.isSymbolicLink(path) &&
                        !workTree.isDirectory(path) &&
                        workTree.isRegularFile(path) &&
                        workTree.isExecutable(path) == snapshot.executable &&
                        workTree.read(path).contentEquals(snapshot.data)
                is WorktreeSnapshot.NonRegular -> isNonRegular(workTree, path)
                is WorktreeSnapshot.Unreadable -> true
            }
        }
    } catch (_: Throwable) {
        false
    }

    private fun isNonRegular(workTree: FileStore, path: String): Boolean =
        workTree.exists(path) &&
            !workTree.isDirectory(path) &&
            !workTree.isSymbolicLink(path) &&
            !workTree.isRegularFile(path)

    private fun capturePath(
        workTree: FileStore,
        path: String,
        result: MutableMap<String, WorktreeSnapshot>
    ) {
        val exists = try {
            workTree.exists(path)
        } catch (_: Exception) {
            return
        }
        if (!exists) return

        val isDirectory = try {
            workTree.isDirectory(path)
        } catch (exception: Exception) {
            result[path] = WorktreeSnapshot.Unreadable(describe(exception))
            return
        }
        if (isDirectory) {
            result[path] = WorktreeSnapshot.Directory
            val children = try {
                workTree.list(path)
            } catch (_: NoSuchFileException) {
                return
            } catch (exception: Exception) {
                // The directory exists but its entries are unreadable (for
                // example mode 000). Record that rollback cannot restore it and
                // continue instead of aborting the checkout.
                result[path] = WorktreeSnapshot.Unreadable(describe(exception))
                return
            }
            for (info in children) {
                capturePath(workTree, "$path/${info.name}", result)
            }
            return
        }

        val symbolicLink = try {
            workTree.isSymbolicLink(path)
        } catch (exception: Exception) {
            result[path] = WorktreeSnapshot.Unreadable(describe(exception))
            return
        }
        if (symbolicLink) {
            result[path] = try {
                WorktreeSnapshot.Symlink(workTree.readSymbolicLinkBytes(path))
            } catch (_: NoSuchFileException) {
                return
            } catch (exception: Exception) {
                WorktreeSnapshot.Unreadable(describe(exception))
            }
            return
        }

        val regularFile = try {
            workTree.isRegularFile(path)
        } catch (exception: Exception) {
            result[path] = WorktreeSnapshot.Unreadable(describe(exception))
            return
        }
        if (!regularFile) {
            // Never read a FIFO, socket or device: the read would block.
            result[path] = WorktreeSnapshot.NonRegular(nonRegularDescription(workTree, path))
            return
        }

        result[path] = try {
            WorktreeSnapshot.File(
                data = workTree.read(path),
                executable = workTree.isExecutable(path)
            )
        } catch (_: NoSuchFileException) {
            return
        } catch (exception: Exception) {
            WorktreeSnapshot.Unreadable(describe(exception))
        }
    }

    private fun nonRegularDescription(workTree: FileStore, path: String): String = try {
        when {
            !workTree.exists(path) -> "missing entry"
            workTree.isDirectory(path) -> "directory"
            workTree.isSymbolicLink(path) -> "symbolic link"
            else -> "non-regular file"
        }
    } catch (_: Exception) {
        "non-regular file"
    }

    private fun depth(path: String): Int = path.count { it == '/' } + 1

    private fun describe(exception: Throwable): String =
        exception.message ?: exception::class.simpleName ?: "unknown error"
}
