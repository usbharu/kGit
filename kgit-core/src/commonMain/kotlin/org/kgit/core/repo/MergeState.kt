package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.fs.FileStore

/**
 * Reads and writes the files Git keeps while a merge is in progress.
 *
 * `MERGE_HEAD` holds one commit id per line (octopus merges may have several),
 * `MERGE_MSG` holds the message that `commit` should reuse, and `ORIG_HEAD`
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

    /** Returns the raw `MERGE_MSG` bytes, or `null` when no merge is in progress. */
    fun mergeMessage(): ByteArray? =
        if (gitDir.isFile(MERGE_MSG)) gitDir.read(MERGE_MSG) else null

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
        // Write MERGE_MSG first: MERGE_HEAD is the marker that a merge is in
        // progress, so it is published last after the conflict index exists.
        gitDir.write(MERGE_MSG, ensureTrailingNewline(message))
        gitDir.write(MERGE_HEAD, (mergeHead.name() + "\n").encodeToByteArray())
    }

    /** Removes `MERGE_HEAD`, `MERGE_MSG` and the optional `MERGE_MODE`. */
    fun clearMergeFiles() {
        for (path in MERGE_FILES) {
            if (gitDir.isFile(path)) gitDir.delete(path)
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

        val MERGE_FILES = listOf(MERGE_HEAD, MERGE_MSG, MERGE_MODE)
    }
}
