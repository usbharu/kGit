package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.objects.PersonIdent

/**
 * Moves the current `HEAD` (an attached branch or a detached commit) and keeps
 * the branch/`HEAD` reflogs in step.
 *
 * This mirrors the ordering used by [CommitService]: reflog locks are taken and
 * their bytes staged before the ref moves, so a full disk cannot publish a new
 * ref without its reflog. Failures after the ref has already moved are reported
 * as warnings instead of pretending the operation did not happen.
 */
class HeadUpdater(private val repository: Repository) {
    /** A resolved view of `HEAD`. */
    data class State(
        val ref: Ref?,
        val headId: ObjectId?,
        val branchName: String?
    )

    /** Reads the current `HEAD`, resolving an attached branch when possible. */
    fun state(): State {
        val ref = repository.refDatabase.head()
        val id = when (ref) {
            is DirectRef -> ref.objectId
            is SymbolicRef -> repository.refDatabase.resolve(ref.target)
            null -> null
        }
        val branch = (ref as? SymbolicRef)?.let {
            if (it.target.startsWith("refs/heads/")) {
                it.target.removePrefix("refs/heads/")
            } else {
                it.target
            }
        }
        return State(ref, id, branch)
    }

    /**
     * Moves the current branch (or detached `HEAD`) to [newId], appending
     * [message] to the branch and `HEAD` reflogs.
     *
     * @return non-fatal reflog publication warnings.
     */
    fun moveCurrent(
        newId: ObjectId,
        ident: PersonIdent,
        message: String
    ): List<String> {
        val state = state()
        val expectedOld = state.headId ?: ObjectId.ZERO
        val reflog = ReflogWriter(repository.gitDir)
        val warnings = ArrayList<String>()

        when (val ref = state.ref) {
            is SymbolicRef -> {
                val branchRef = ref.target
                val branchLog = reflog.open(branchRef)
                val headLog = try {
                    reflog.open("HEAD")
                } catch (exception: Throwable) {
                    branchLog.abort()
                    throw exception
                }
                try {
                    branchLog.append(expectedOld, newId, ident, message)
                    headLog.append(expectedOld, newId, ident, message)
                    branchLog.prepare()
                    headLog.prepare()
                    repository.refDatabase.update(branchRef, newId, expectedOld)
                } catch (exception: Throwable) {
                    branchLog.abort()
                    headLog.abort()
                    throw exception
                }
                publish(branchLog, branchRef, warnings)
                publish(headLog, "HEAD", warnings)
            }
            is DirectRef, null -> {
                val expected = if (ref is DirectRef) ref.objectId else ObjectId.ZERO
                val headLog = reflog.open("HEAD")
                try {
                    headLog.append(expectedOld, newId, ident, message)
                    headLog.prepare()
                    repository.refDatabase.writeDirect("HEAD", newId, expected)
                } catch (exception: Throwable) {
                    headLog.abort()
                    throw exception
                }
                publish(headLog, "HEAD", warnings)
            }
        }
        return warnings
    }

    private fun publish(
        transaction: ReflogWriter.ReflogTransaction,
        label: String,
        warnings: MutableList<String>
    ) {
        try {
            transaction.commit()
        } catch (exception: Throwable) {
            transaction.abort()
            warnings.add(
                "unable to update reflog for $label: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
        }
    }
}
