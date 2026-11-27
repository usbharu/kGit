package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RefExpectedValueException
import org.kgit.core.objects.PersonIdent

/** Thrown when `HEAD` or its branch changed while an operation was prepared. */
class ConcurrentHeadChangeException(message: String) : RuntimeException(message)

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
     * Verifies that the current `HEAD` still matches the snapshot captured at
     * the start of an operation. This is checked immediately before the first
     * worktree mutation and again by [moveCurrent]/[linkCurrent] before refs
     * are published.
     */
    fun verify(expected: State) {
        val current = state()
        if (!sameRef(expected.ref, current.ref) || expected.headId != current.headId) {
            throw ConcurrentHeadChangeException(
                "HEAD changed while preparing the operation " +
                    "(was ${describe(expected)}, now ${describe(current)}); aborting " +
                    "without applying the prepared change"
            )
        }
    }

    /**
     * Verifies only the symbolic ref identity, not the object id. Checkout uses
     * this after deliberately moving the branch it is about to attach `HEAD` to.
     */
    fun verifyRef(expected: State) {
        val current = state()
        if (!sameRef(expected.ref, current.ref)) {
            throw ConcurrentHeadChangeException(
                "HEAD changed while the operation was running " +
                    "(was ${describe(expected)}, now ${describe(current)}); aborting"
            )
        }
    }

    /**
     * Starts a ref transaction that verifies [expected] under `HEAD.lock` and
     * keeps the relevant locks/reflogs until the caller publishes it.
     */
    fun beginTransaction(
        changes: List<RefChange>,
        reflogEntries: List<ReflogEntry> = emptyList(),
        expected: State,
        checkHeadId: Boolean = true
    ): RefDatabase.RefTransaction {
        try {
            return repository.refDatabase.beginTransaction(
                changes = changes,
                reflogEntries = reflogEntries,
                checkHead = true,
                expectedHead = expected.ref,
                expectedHeadId = if (checkHeadId) expected.headId else null,
                checkHeadId = checkHeadId
            )
        } catch (exception: RefExpectedValueException) {
            throw ConcurrentHeadChangeException(
                "HEAD changed while preparing the operation: ${exception.message}"
            )
        }
    }

    /**
     * Prepares the branch/`HEAD` move used by reset and merge. The returned
     * transaction holds the branch lock, `HEAD.lock`, and both staged reflogs.
     */
    fun beginMoveCurrent(
        newId: ObjectId,
        ident: PersonIdent,
        message: String,
        expected: State
    ): RefDatabase.RefTransaction {
        val old = expected.headId ?: ObjectId.ZERO
        return when (val ref = expected.ref) {
            is SymbolicRef -> {
                val reflogs = ArrayList<ReflogEntry>()
                // Git updates the branch reflog only when the branch actually
                // moves, but still records a HEAD reset entry when a reset
                // targets the current tip.
                if (old != newId) {
                    reflogs.add(ReflogEntry(ref.target, old, newId, ident, message))
                }
                reflogs.add(ReflogEntry("HEAD", old, newId, ident, message))
                beginTransaction(
                    changes = listOf(
                        RefChange.Direct(ref.target, newId, old)
                    ),
                    reflogEntries = reflogs,
                    expected = expected
                )
            }
            is DirectRef -> beginTransaction(
                changes = listOf(
                    RefChange.Direct("HEAD", newId, ref.objectId)
                ),
                reflogEntries = if (ref.objectId == newId) {
                    emptyList()
                } else {
                    listOf(ReflogEntry("HEAD", ref.objectId, newId, ident, message))
                },
                expected = expected
            )
            null -> beginTransaction(
                changes = listOf(
                    RefChange.Direct("HEAD", newId, ObjectId.ZERO)
                ),
                reflogEntries = listOf(
                    ReflogEntry("HEAD", ObjectId.ZERO, newId, ident, message)
                ),
                expected = expected
            )
        }
    }

    /**
     * Locks `HEAD` and the current branch without planning a ref change. Merge
     * conflict/`--no-commit` publication uses this so the worktree and index
     * cannot be changed under a different `HEAD` mid-operation.
     */
    fun beginGuard(expected: State): RefDatabase.RefTransaction {
        val changes = ArrayList<RefChange>()
        val ref = expected.ref
        if (ref is SymbolicRef && expected.headId != null) {
            changes.add(
                RefChange.Expect(ref.target, DirectRef(ref.target, expected.headId))
            )
        }
        return beginTransaction(
            changes = changes,
            reflogEntries = emptyList(),
            expected = expected
        )
    }

    /**
     * Moves the current branch (or detached `HEAD`) to [newId], appending
     * [message] to the branch and `HEAD` reflogs.
     *
     * @param expected when non-null, the branch and object id must still match
     * this snapshot; both the reflog expected-old and the ref update use it.
     * @return non-fatal reflog publication warnings.
     */
    fun moveCurrent(
        newId: ObjectId,
        ident: PersonIdent,
        message: String,
        expected: State? = null
    ): List<String> {
        val state = state()
        if (expected != null) verifyAgainst(expected, state)
        val expectedOld = expected?.headId ?: state.headId ?: ObjectId.ZERO
        val reflog = ReflogWriter(repository.gitDir, repository.config)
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
                val expectedRef = if (ref is DirectRef) ref.objectId else ObjectId.ZERO
                val headLog = reflog.open("HEAD")
                try {
                    headLog.append(expectedOld, newId, ident, message)
                    headLog.prepare()
                    repository.refDatabase.writeDirect("HEAD", newId, expectedRef)
                } catch (exception: Throwable) {
                    headLog.abort()
                    throw exception
                }
                publish(headLog, "HEAD", warnings)
            }
        }
        return warnings
    }

    /**
     * Points `HEAD` at [target] (normally a branch ref) after verifying that
     * the symbolic ref did not change since [expected] was captured.
     */
    fun linkCurrent(
        target: String,
        expected: State? = null,
        checkHeadId: Boolean = true
    ) {
        if (expected != null) {
            if (checkHeadId) verify(expected) else verifyRef(expected)
        }
        repository.refDatabase.link("HEAD", target)
    }

    private fun verifyAgainst(expected: State, current: State) {
        if (!sameRef(expected.ref, current.ref) || expected.headId != current.headId) {
            throw ConcurrentHeadChangeException(
                "HEAD changed while the operation was running " +
                    "(was ${describe(expected)}, now ${describe(current)}); " +
                    "refusing to move a different branch"
            )
        }
    }

    private fun sameRef(left: Ref?, right: Ref?): Boolean = when {
        left is SymbolicRef && right is SymbolicRef -> left.target == right.target
        left is DirectRef && right is DirectRef -> left.objectId == right.objectId
        else -> left == null && right == null
    }

    private fun describe(state: State): String = when (val ref = state.ref) {
        is SymbolicRef -> "${ref.target}@${state.headId?.name() ?: "unborn"}"
        is DirectRef -> "HEAD@${ref.objectId.name()}"
        null -> "unborn HEAD"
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
