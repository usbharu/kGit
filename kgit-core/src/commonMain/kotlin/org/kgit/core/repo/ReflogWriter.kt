package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.PersonIdent

/**
 * Appends Git reflog entries under `<gitDir>/logs/`.
 *
 * Each line has the canonical form
 * `<old-id> <new-id> <name> <email> <seconds> <tz>\t<message>\n`.
 * Writes take `<log>.lock` with `createNew`, so a lock owned by another process
 * is never stolen. The previous content is read while holding the lock and the
 * new content is published with an atomic rename.
 *
 * [open] exposes the lock so a caller can hold reflog locks across a ref update
 * (used by [CommitService] to avoid advancing a ref when a reflog cannot be
 * locked). [append] is the simple one-entry convenience operation.
 */
class ReflogWriter(
    private val gitDir: FileStore,
    /**
     * Configuration consulted for [shouldLog]. When `null`, the repository's
     * own `config` file is read so every caller gets Git's
     * `core.logAllRefUpdates` behaviour without having to thread a
     * [Repository] through.
     */
    private val config: GitConfig? = null
) {
    private val effectiveConfig: GitConfig by lazy {
        config ?: GitConfig.load(gitDir, CONFIG, missingOk = true)
    }

    /**
     * Returns whether Git would append a reflog entry for [refName].
     *
     * `core.logAllRefUpdates` follows Git's three-way rule:
     *
     * - `false` suppresses every new entry;
     * - `true` (the default in a repository with a work tree) logs `HEAD`,
     *   `refs/heads/`, `refs/remotes/` and `refs/notes/`;
     * - `always` additionally logs refs such as `refs/tags/`.
     *
     * A bare repository defaults to `false`, matching Git. Deleting a ref still
     * removes its existing reflog independently of this setting.
     */
    fun shouldLog(refName: String): Boolean {
        if (refName != "HEAD" && !refName.startsWith("refs/")) return false
        // Git separates "create a reflog" from "append to one that exists".
        // core.logAllRefUpdates=false suppresses creation, but an existing
        // reflog continues to record updates.
        val existingLog = try {
            gitDir.isFile(pathFor(refName))
        } catch (_: Exception) {
            false
        }
        if (existingLog) return true
        val standard = refName == "HEAD" ||
            refName.startsWith("refs/heads/") ||
            refName.startsWith("refs/remotes/") ||
            refName.startsWith("refs/notes/")
        val setting = effectiveConfig
            .getString("core", null, "logallrefupdates")
            ?.trim()
            ?.lowercase()
        if (setting == "always") return true
        val enabled = if (setting == null) {
            effectiveConfig.getBoolean("core", null, "bare") != true
        } else {
            effectiveConfig.getBoolean("core", null, "logallrefupdates") == true
        }
        return enabled && standard
    }

    /** Appends one reflog entry for [refName] (`HEAD` or a full ref name). */
    fun append(
        refName: String,
        oldId: ObjectId,
        newId: ObjectId,
        ident: PersonIdent,
        message: String
    ) {
        val transaction = open(refName)
        try {
            transaction.append(oldId, newId, ident, message)
            transaction.commit()
        } catch (exception: Throwable) {
            transaction.abort()
            throw exception
        }
    }

    /**
     * Locks the reflog for [refName] and returns a transaction. The caller must
     * call [ReflogTransaction.commit] or [ReflogTransaction.abort].
     *
     * When [shouldLog] is false the returned transaction is disabled: it takes
     * no lock and publishes nothing.
     */
    fun open(refName: String): ReflogTransaction {
        validateRefName(refName)
        if (!shouldLog(refName)) {
            return ReflogTransaction(null, null, ByteArray(0))
        }
        val logPath = pathFor(refName)
        val lockPath = "$logPath.lock"
        if (!gitDir.createNew(lockPath, ByteArray(0))) {
            throw RefUpdateException(
                "cannot lock reflog '$logPath': lock file already exists"
            )
        }
        val existing = try {
            if (gitDir.isFile(logPath)) gitDir.read(logPath) else ByteArray(0)
        } catch (exception: Throwable) {
            try {
                if (gitDir.isFile(lockPath)) gitDir.delete(lockPath)
            } catch (_: Exception) {
                // Preserve the original read failure.
            }
            throw exception
        }
        return ReflogTransaction(logPath, lockPath, existing)
    }

    /**
     * Replaces the whole reflog for [refName] with [lines], or leaves an empty
     * (but existing) file when [lines] is empty. Used by `reflog delete`;
     * [shouldLog] is intentionally not consulted because removing entries must
     * work even when new logging is disabled.
     */
    fun replace(refName: String, lines: List<String>) {
        validateRefName(refName)
        val path = pathFor(refName)
        val lockPath = "$path.lock"
        val content = if (lines.isEmpty()) {
            ByteArray(0)
        } else {
            (lines.joinToString("\n") + "\n").encodeToByteArray()
        }
        if (!gitDir.createNew(lockPath, content)) {
            throw RefUpdateException(
                "cannot lock reflog '$path': lock file already exists"
            )
        }
        try {
            gitDir.move(lockPath, path)
        } catch (failure: Throwable) {
            try {
                if (gitDir.isFile(lockPath)) gitDir.delete(lockPath)
            } catch (_: Throwable) {
                // Preserve the original failure.
            }
            throw failure
        }
    }

    /** Reads the current reflog text for [refName], or `null` when absent. */
    fun read(refName: String): String? {
        val path = pathFor(refName)
        if (!gitDir.isFile(path)) return null
        return try {
            gitDir.read(path).decodeToString()
        } catch (_: NoSuchFileException) {
            null
        }
    }

    /** A locked reflog whose new content is published atomically on [commit]. */
    inner class ReflogTransaction internal constructor(
        private val logPath: String?,
        private val lockPath: String?,
        existing: ByteArray
    ) {
        private val enabled = logPath != null && lockPath != null
        private var content = existing.copyOf()
        private var finished = false
        private var staged = false

        /** Appends one formatted line to the pending content. */
        fun append(
            oldId: ObjectId,
            newId: ObjectId,
            ident: PersonIdent,
            message: String
        ) {
            check(!finished) { "reflog transaction is already finished" }
            if (!enabled) return
            staged = false
            val cleanMessage = sanitize(message)
            val line = buildString {
                append(oldId.name())
                append(' ')
                append(newId.name())
                append(' ')
                append(ident.toGitString())
                if (cleanMessage.isNotEmpty()) {
                    append('\t')
                    append(cleanMessage)
                }
                append('\n')
            }.encodeToByteArray()
            val combined = ByteArray(content.size + line.size)
            content.copyInto(combined, 0)
            line.copyInto(combined, content.size)
            content = combined
        }

        /**
         * Writes the pending content into the already-owned lock file without
         * publishing it. Callers staging a ref transaction use this before the
         * ref moves so an out-of-space failure cannot leave a moved ref with no
         * reflog.
         */
        fun prepare() {
            check(!finished) { "reflog transaction is already finished" }
            if (!enabled || staged) return
            gitDir.write(lockPath!!, content)
            staged = true
        }

        /** Publishes the pending content with an atomic rename. */
        fun commit() {
            if (finished) return
            if (!enabled) {
                finished = true
                return
            }
            prepare()
            gitDir.move(lockPath!!, logPath!!)
            finished = true
        }

        /** Removes the lock without changing the reflog. */
        fun abort() {
            if (finished) return
            finished = true
            if (!enabled) return
            try {
                if (gitDir.isFile(lockPath!!)) gitDir.delete(lockPath)
            } catch (_: Exception) {
                // Best effort cleanup; the caller's original failure is more useful.
            }
        }

        private fun sanitize(message: String): String =
            message.replace('\n', ' ').replace('\r', ' ').trim()
    }

    private fun validateRefName(refName: String) {
        if (refName == "HEAD" || refName.startsWith("refs/")) return
        throw IllegalArgumentException("invalid reflog ref name: $refName")
    }

    private fun pathFor(refName: String): String {
        if (refName == "HEAD") return "logs/HEAD"
        return "logs/$refName"
    }

    private companion object {
        const val CONFIG = "config"
    }
}
