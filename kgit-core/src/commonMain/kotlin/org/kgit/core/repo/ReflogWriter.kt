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
class ReflogWriter(private val gitDir: FileStore) {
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
     */
    fun open(refName: String): ReflogTransaction {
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
        private val logPath: String,
        private val lockPath: String,
        existing: ByteArray
    ) {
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
            staged = false
            val line = buildString {
                append(oldId.name())
                append(' ')
                append(newId.name())
                append(' ')
                append(ident.toGitString())
                append('\t')
                append(sanitize(message))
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
            if (staged) return
            gitDir.write(lockPath, content)
            staged = true
        }

        /** Publishes the pending content with an atomic rename. */
        fun commit() {
            if (finished) return
            prepare()
            gitDir.move(lockPath, logPath)
            finished = true
        }

        /** Removes the lock without changing the reflog. */
        fun abort() {
            if (finished) return
            finished = true
            try {
                if (gitDir.isFile(lockPath)) gitDir.delete(lockPath)
            } catch (_: Exception) {
                // Best effort cleanup; the caller's original failure is more useful.
            }
        }

        private fun sanitize(message: String): String =
            message.replace('\n', ' ').replace('\r', ' ').trim()
    }

    private fun pathFor(refName: String): String {
        if (refName == "HEAD") return "logs/HEAD"
        if (!refName.startsWith("refs/")) {
            throw IllegalArgumentException("invalid reflog ref name: $refName")
        }
        return "logs/$refName"
    }
}
