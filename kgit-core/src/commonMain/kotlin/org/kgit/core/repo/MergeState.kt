package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore

/**
 * Reads and writes the files Git keeps while a merge is in progress.
 *
 * `MERGE_HEAD` holds one commit id per line (octopus merges may have several),
 * `MERGE_MSG` holds the message that `commit` should reuse, `AUTO_MERGE` names
 * the conflict-marker tree while conflicts are unresolved, and `ORIG_HEAD`
 * remembers the pre-merge HEAD for `merge --abort`. Only the merge files are
 * removed when a merge concludes; `ORIG_HEAD` deliberately survives, matching
 * Git.
 */
class MergeState(private val gitDir: FileStore) {
    /** Returns true when `MERGE_HEAD` exists. */
    fun isMergeInProgress(): Boolean = gitDir.isFile(MERGE_HEAD)

    /** Returns the merge parents from `MERGE_HEAD`, in file order. */
    fun mergeHeads(): List<ObjectId> {
        if (!gitDir.isFile(MERGE_HEAD)) return emptyList()
        val text = gitDir.read(MERGE_HEAD).decodeToString(throwOnInvalidSequence = true)
        val result = ArrayList<ObjectId>()
        for (line in text.lineSequence()) {
            val value = line.trim()
            if (value.isEmpty()) continue
            val id = ObjectId.fromHexOrNull(value)
                ?: throw IllegalStateException("MERGE_HEAD contains an invalid object id: $value")
            result.add(id)
        }
        return result
    }

    /** True when `SQUASH_MSG` records a squashed merge awaiting commit. */
    fun hasSquashMessage(): Boolean = gitDir.isFile(SQUASH_MSG)

    /** Returns `SQUASH_MSG` verbatim, or `null` when absent. */
    fun squashMessage(): ByteArray? =
        if (gitDir.isFile(SQUASH_MSG)) gitDir.read(SQUASH_MSG) else null

    /** Returns `MERGE_MSG` verbatim (comments included), or `null` when absent. */
    fun rawMergeMessage(): ByteArray? =
        if (gitDir.isFile(MERGE_MSG)) gitDir.read(MERGE_MSG) else null

    /**
     * Returns `MERGE_MSG` verbatim, comments included, or `null` when no merge
     * is in progress.
     *
     * Git's `commit --no-edit` reuses the file as-is: the comment block Git
     * wrote (`# Conflicts:` and `#\t<path>` lines) stays in the recorded commit
     * message. `merge --continue` instead strips comment lines first, so callers
     * implementing it should use [strippedMergeMessage].
     */
    fun mergeMessage(): ByteArray? = rawMergeMessage()

    /**
     * Returns `MERGE_MSG` with comment lines removed (lines beginning with
     * `#`), or `null` when no merge is in progress.
     *
     * Git's `merge --continue` cleans the message with strip semantics, so the
     * `# Conflicts:` block is not recorded. An explicit `commit` keeps the
     * block in the message; see [mergeMessage].
     */
    fun strippedMergeMessage(): ByteArray? {
        if (!gitDir.isFile(MERGE_MSG)) return null
        val text = gitDir.read(MERGE_MSG).decodeToString()
        return text.lineSequence()
            .filterNot { it.startsWith("#") }
            .joinToString("\n")
            .encodeToByteArray()
    }

    /** Returns `MERGE_MODE` text (`no-ff`) or null when absent. */
    fun mergeMode(): String? {
        if (!gitDir.isFile(MERGE_MODE)) return null
        return gitDir.read(MERGE_MODE).decodeToString().trim()
    }

    /** Returns `ORIG_HEAD` when it exists and is a valid object id. */
    fun origHead(): ObjectId? {
        if (!gitDir.isFile(ORIG_HEAD)) return null
        val text = gitDir.read(ORIG_HEAD).decodeToString(throwOnInvalidSequence = true)
        val first = text.lineSequence().firstOrNull()?.trim().orEmpty()
        if (first.isEmpty()) return null
        return ObjectId.fromHexOrNull(first)
            ?: throw IllegalStateException("ORIG_HEAD contains an invalid object id: $first")
    }

    /** Writes `ORIG_HEAD` with a trailing newline. */
    fun writeOrigHead(id: ObjectId) {
        gitDir.write(ORIG_HEAD, (id.name() + "\n").encodeToByteArray())
    }

    /**
     * Writes `MERGE_HEAD` and `MERGE_MSG`. `ORIG_HEAD` is the caller's
     * responsibility so it can be written before worktree changes begin.
     */
    fun writeMergeFiles(mergeHead: ObjectId, message: ByteArray) {
        writeMergeFiles(listOf(mergeHead), message)
    }

    /** Writes one `MERGE_HEAD` line per parent for an octopus merge. */
    fun writeMergeFiles(mergeHeads: List<ObjectId>, message: ByteArray) {
        require(mergeHeads.isNotEmpty()) { "MERGE_HEAD must contain at least one commit" }
        // Write MERGE_MSG first: MERGE_HEAD is the marker that a merge is in
        // progress, so it is published last after the conflict index exists.
        gitDir.write(MERGE_MSG, ensureTrailingNewline(message))
        gitDir.write(
            MERGE_HEAD,
            mergeHeads.joinToString("") { it.name() + "\n" }.encodeToByteArray()
        )
    }

    /**
     * Removes `MERGE_HEAD`, `MERGE_MSG`, the optional `MERGE_MODE`,
     * `AUTO_MERGE` and `SQUASH_MSG`. `merge --quit` passes
     * [keepSquashMessage] so a pending squash message survives, matching Git.
     */
    fun clearMergeFiles(keepSquashMessage: Boolean = false) {
        for (path in MERGE_FILES) {
            if (keepSquashMessage && path == SQUASH_MSG) continue
            if (gitDir.isFile(path)) gitDir.delete(path)
        }
    }

    /**
     * Starts a transaction that snapshots the merge state, serializes merge-state
     * writers with `MERGE_HEAD.lock`, and can restore the previous files if the
     * operation fails after they were changed.
     */
    fun beginTransaction(): MergeStateTransaction {
        if (!gitDir.createNew(MERGE_STATE_LOCK, ByteArray(0))) {
            throw RefUpdateException(
                "cannot lock merge state: $MERGE_STATE_LOCK already exists"
            )
        }
        val previous = LinkedHashMap<String, ByteArray?>()
        try {
            for (path in SNAPSHOT_PATHS) {
                previous[path] = if (gitDir.isFile(path)) gitDir.read(path) else null
            }
        } catch (failure: Throwable) {
            try {
                if (gitDir.isFile(MERGE_STATE_LOCK)) gitDir.delete(MERGE_STATE_LOCK)
            } catch (_: Throwable) {
                // Preserve the snapshot failure.
            }
            throw failure
        }
        return MergeStateTransaction(previous)
    }

    /**
     * A locked merge-state snapshot. Content is written before worktree/index
     * publication and restored by [abort] when a later step fails.
     */
    inner class MergeStateTransaction internal constructor(
        private val previous: Map<String, ByteArray?>
    ) {
        private var finished = false

        /** Writes `ORIG_HEAD`; a failure restores the previous state. */
        fun writeOrigHead(id: ObjectId) {
            writeOrRestore { gitDir.write(ORIG_HEAD, (id.name() + "\n").encodeToByteArray()) }
        }

        /**
         * Writes the complete conflict/`--no-commit` state. `MERGE_HEAD` is
         * written last, so a visible merge marker always has its `ORIG_HEAD`.
         */
        fun writeMergeState(
            origHead: ObjectId,
            mergeHead: ObjectId,
            message: ByteArray,
            mergeMode: ByteArray = ByteArray(0)
        ) {
            writeMergeState(origHead, listOf(mergeHead), message, mergeMode)
        }

        fun writeMergeState(
            origHead: ObjectId,
            mergeHeads: List<ObjectId>,
            message: ByteArray,
            mergeMode: ByteArray = ByteArray(0)
        ) {
            require(mergeHeads.isNotEmpty()) {
                "MERGE_HEAD must contain at least one commit"
            }
            writeOrRestore {
                gitDir.write(ORIG_HEAD, (origHead.name() + "\n").encodeToByteArray())
                gitDir.write(MERGE_MSG, ensureTrailingNewline(message))
                gitDir.write(MERGE_MODE, mergeMode)
                gitDir.write(
                    MERGE_HEAD,
                    mergeHeads.joinToString("") { it.name() + "\n" }.encodeToByteArray()
                )
            }
        }

        /**
         * Records a `--squash` result: `ORIG_HEAD` and `SQUASH_MSG` always,
         * `MERGE_MSG` for conflicted results and `AUTO_MERGE` for the staged
         * result tree. `MERGE_HEAD` is deliberately absent because a squash
         * is not a merge in progress.
         */
        fun writeSquashState(
            origHead: ObjectId,
            squashMessage: ByteArray,
            conflictMessage: ByteArray? = null,
            autoMerge: ObjectId? = null
        ) {
            writeOrRestore {
                gitDir.write(ORIG_HEAD, (origHead.name() + "\n").encodeToByteArray())
                gitDir.write(SQUASH_MSG, ensureTrailingNewline(squashMessage))
                if (conflictMessage != null) {
                    gitDir.write(MERGE_MSG, ensureTrailingNewline(conflictMessage))
                }
                if (autoMerge != null) {
                    gitDir.write(AUTO_MERGE, (autoMerge.name() + "\n").encodeToByteArray())
                }
            }
        }

        /**
         * Records the conflict-marker result tree in `AUTO_MERGE`, which
         * `git checkout -m` and `git merge --continue` use to rebuild the
         * conflicted state.
         */
        fun writeAutoMerge(tree: ObjectId) {
            writeOrRestore { gitDir.write(AUTO_MERGE, (tree.name() + "\n").encodeToByteArray()) }
        }

        /** Removes the merge markers; `ORIG_HEAD` is intentionally preserved. */
        fun clearMergeFiles() {
            writeOrRestore {
                for (path in MERGE_FILES) {
                    if (gitDir.isFile(path)) gitDir.delete(path)
                }
            }
        }

        /** Releases the merge-state lock; the files now describe the operation. */
        fun commit(): List<String> {
            if (finished) return emptyList()
            finished = true
            return releaseLock()
        }

        /** Restores every state file to the snapshot and releases the lock. */
        fun abort(): List<String> {
            if (finished) return emptyList()
            finished = true
            val errors = ArrayList(restorePrevious())
            errors.addAll(releaseLock())
            return errors
        }

        private fun writeOrRestore(block: () -> Unit) {
            try {
                block()
            } catch (failure: Throwable) {
                val errors = restorePrevious()
                throw RefUpdateException(
                    buildString {
                        append("unable to write merge state")
                        failure.message?.let { append(": ").append(it) }
                        if (errors.isNotEmpty()) {
                            append("; merge-state rollback also failed: ")
                            append(errors.joinToString("; "))
                        }
                    },
                    failure
                )
            }
        }

        private fun restorePrevious(): List<String> {
            val errors = ArrayList<String>()
            for ((path, data) in previous) {
                try {
                    if (data == null) {
                        if (gitDir.isFile(path)) gitDir.delete(path)
                    } else {
                        gitDir.write(path, data)
                    }
                } catch (exception: Throwable) {
                    errors.add(
                        "$path: " +
                            (exception.message
                                ?: exception::class.simpleName
                                ?: "unknown error")
                    )
                }
            }
            return errors
        }

        private fun releaseLock(): List<String> {
            return try {
                if (gitDir.isFile(MERGE_STATE_LOCK)) gitDir.delete(MERGE_STATE_LOCK)
                emptyList()
            } catch (exception: Throwable) {
                listOf(
                    "$MERGE_STATE_LOCK: " +
                        (exception.message
                            ?: exception::class.simpleName
                            ?: "unknown error")
                )
            }
        }
    }

    private fun ensureTrailingNewline(message: ByteArray): ByteArray {
        if (message.isEmpty()) return "\n".encodeToByteArray()
        if (message[message.size - 1] == '\n'.code.toByte()) return message.copyOf()
        val result = ByteArray(message.size + 1)
        message.copyInto(result)
        result[message.size] = '\n'.code.toByte()
        return result
    }

    private companion object {
        const val MERGE_HEAD = "MERGE_HEAD"
        const val MERGE_MSG = "MERGE_MSG"
        const val MERGE_MODE = "MERGE_MODE"
        const val ORIG_HEAD = "ORIG_HEAD"
        const val SQUASH_MSG = "SQUASH_MSG"
        const val AUTO_MERGE = "AUTO_MERGE"
        const val MERGE_STATE_LOCK = "MERGE_HEAD.lock"

        val MERGE_FILES = listOf(MERGE_HEAD, MERGE_MSG, MERGE_MODE, AUTO_MERGE, SQUASH_MSG)
        val SNAPSHOT_PATHS = listOf(
            ORIG_HEAD, MERGE_HEAD, MERGE_MSG, MERGE_MODE, AUTO_MERGE, SQUASH_MSG
        )
    }
}
