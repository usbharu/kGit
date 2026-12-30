package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.BranchAlreadyExistsException
import org.kgit.core.repo.BranchInUseException
import org.kgit.core.repo.DirectRef
import org.kgit.core.repo.HeadUpdater
import org.kgit.core.repo.LinkedWorktree
import org.kgit.core.repo.MergeState
import org.kgit.core.repo.Ref
import org.kgit.core.repo.RefChange
import org.kgit.core.repo.ReflogEntry
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef
import org.kgit.core.revwalk.RevisionParser

/** Result of a branch or detached-HEAD checkout. */
data class CheckoutResult(
    val branchName: String? = null,
    val detached: Boolean = false,
    val commitId: ObjectId? = null,
    val created: Boolean = false,
    val resetBranch: Boolean = false,
    val alreadyOnBranch: Boolean = false,
    val updated: Int = 0,
    val removed: Int = 0,
    val warnings: List<String> = emptyList(),
    /** Status-style lines such as `M\tfile` for local changes carried over. */
    val carriedOverLocalChanges: List<String> = emptyList(),
    /** Human-readable message matching Git's checkout output. */
    val message: String? = null
)

/**
 * Thrown when a branch checkout is requested while the index still contains
 * unmerged stage 1/2/3 entries.
 *
 * Git refuses to move `HEAD` in that state, prints one `<path>: needs merge`
 * line per conflicted path to stdout, and exits with status 1. The merge state
 * (`MERGE_HEAD` and friends) and the index are left untouched so the user can
 * resolve the conflict first. `--force` discards the conflict instead.
 */
class CheckoutUnmergedIndexException(
    val paths: List<String>
) : RuntimeException("error: you need to resolve your current index first")

/**
 * High-level `checkout`/`switch` operations.
 *
 * A single argument is resolved as a local branch first and only then as a
 * commit, matching Git's DWARF rules. The working tree is updated before any
 * ref or `HEAD` change, so a refused checkout leaves the current branch intact.
 */
class CheckoutService(private val repository: Repository) {
    private val refs = repository.refDatabase
    private val objects = repository.objectDatabase
    private val parser = RevisionParser(repository)

    /**
     * Checks out [branchName], optionally creating it at [startPoint].
     *
     * @param create `-b`/`-B`; when false the branch must already exist.
     * @param resetExisting `-B`/`switch -C`; move an existing branch instead of
     * failing with "already exists".
     * @param startPoint revision used for creation; `HEAD` when omitted.
     */
    fun checkoutBranch(
        branchName: String,
        create: Boolean = false,
        force: Boolean = false,
        startPoint: String? = null,
        resetExisting: Boolean = false,
        ident: PersonIdent = DEFAULT_IDENT,
        writeReflog: Boolean = true
    ): CheckoutResult {
        val branchRef = "refs/heads/$branchName"
        if (!refs.isValidRefName(branchRef)) {
            throw IllegalArgumentException("'$branchName' is not a valid branch name")
        }
        val state = repoState()
        // Check the index before the same-branch no-op shortcut: Git rejects
        // `checkout HEAD` (and `switch` to the current branch) while conflicts
        // are unresolved instead of silently clearing the merge state.
        refuseUnmergedIndex(force)
        val branchOldId = refs.resolve(branchRef)
        if (!create && branchOldId == null && state.branchName != branchName) {
            throw IllegalArgumentException("no such branch: '$branchName'")
        }
        if (create && !resetExisting && branchOldId != null) {
            throw BranchAlreadyExistsException("a branch named '$branchName' already exists")
        }
        // A branch checked out in another worktree is owned by that worktree;
        // checking it out here, including with `-B`/`-C`, would make its HEAD
        // and index disagree with the branch tip.
        val otherWorktree = LinkedWorktree.branchInUse(
            repository,
            branchName,
            excludeCurrent = true
        )
        if (otherWorktree != null) {
            val location = otherWorktree.worktreePath?.let { " at '$it'" } ?: ""
            throw BranchInUseException(
                branchName,
                "'$branchName' is already used by worktree$location"
            )
        }

        // `checkout -b/-B` records "Created from HEAD" when no explicit start
        // point was supplied; the branch command uses the current branch name.
        val startDisplay = startPoint ?: "HEAD"
        val targetId: ObjectId? = when {
            !create -> branchOldId
            startPoint != null -> try {
                parser.resolveCommit(startPoint)
            } catch (exception: IllegalArgumentException) {
                throw IllegalArgumentException(
                    "invalid reference: $startPoint (${exception.message})",
                    exception
                )
            }
            else -> repository.headCommitId()
        }
        if (create && targetId == null && branchOldId != null) {
            throw IllegalArgumentException(
                "cannot reset branch '$branchName' to an unborn HEAD"
            )
        }
        val targetCommit = targetId?.let { parser.peelToCommit(it, branchName) }

        val alreadyOn = !create && state.branchName == branchName
        val warnings = ArrayList<String>()
        var update = WorktreeUpdateResult(0, 0)
        val headUpdater = HeadUpdater(repository)

        // Prepare every ref, reflog and lock before the first worktree write. A
        // pre-existing lock or concurrent HEAD/branch change therefore fails
        // without changing the index or working tree.
        val changes = ArrayList<RefChange>()
        val reflogs = ArrayList<ReflogEntry>()
        if (create && targetCommit != null) {
            changes.add(
                RefChange.Direct(branchRef, targetCommit, branchOldId ?: ObjectId.ZERO)
            )
            if (writeReflog && (branchOldId == null || branchOldId != targetCommit)) {
                reflogs.add(
                    ReflogEntry(
                        branchRef,
                        branchOldId ?: ObjectId.ZERO,
                        targetCommit,
                        ident,
                        if (branchOldId == null) {
                            "branch: Created from $startDisplay"
                        } else {
                            "branch: Reset to $startDisplay"
                        }
                    )
                )
            }
            if (writeReflog && branchOldId != null && state.branchName == branchName) {
                reflogs.add(
                    ReflogEntry(
                        "HEAD",
                        state.headId ?: ObjectId.ZERO,
                        targetCommit,
                        ident,
                        "branch: Reset to $startDisplay"
                    )
                )
            }
        } else if (branchOldId != null) {
            changes.add(RefChange.Expect(branchRef, DirectRef(branchRef, branchOldId)))
        }
        currentBranchExpectation(state)?.let { (name, expected) ->
            if (changes.none { it.name == name }) {
                changes.add(RefChange.Expect(name, expected))
            }
        }
        changes.add(RefChange.Symbolic("HEAD", branchRef, expectedCurrent = state.ref))
        if (writeReflog && targetCommit != null) {
            reflogs.add(
                ReflogEntry(
                    "HEAD",
                    state.headId ?: ObjectId.ZERO,
                    targetCommit,
                    ident,
                    "checkout: moving from ${oldDisplay(state)} to $branchName"
                )
            )
        }

        val transaction = headUpdater.beginTransaction(changes, reflogs, state)
        val mergeStateTransaction = try {
            beginMergeStateClear()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }
        var worktreeTransaction: WorktreeUpdateTransaction? = null
        try {
            if (targetCommit != null && (!alreadyOn || force)) {
                worktreeTransaction = WorktreeUpdater(repository).updateToTreeWithRollback(
                    commitTree(targetCommit),
                    WorktreeUpdatePolicy(force = force)
                )
                update = worktreeTransaction.result
                warnings.addAll(update.warnings)
            }
        } catch (failure: Throwable) {
            transaction.abort()
            mergeStateTransaction?.abort()
            throw failure
        }

        try {
            warnings.addAll(transaction.publish())
            worktreeTransaction?.commit()
            mergeStateTransaction?.let { clear ->
                clear.clearMergeFiles()
                warnings.addAll(clear.commit())
            }
        } catch (failure: Throwable) {
            transaction.abort()
            val mergeStateErrors = mergeStateTransaction?.abort().orEmpty()
            val rollbackErrors = worktreeTransaction?.rollback().orEmpty() + mergeStateErrors
            throw rollbackCheckout(
                failure,
                rollbackErrors,
                "checkout failed after updating the working tree"
            )
        }

        val message = when {
            create && branchOldId == null -> "Switched to a new branch '$branchName'"
            create -> "Switched to and reset branch '$branchName'"
            alreadyOn -> "Already on '$branchName'"
            else -> "Switched to branch '$branchName'"
        }
        return CheckoutResult(
            branchName = branchName,
            detached = false,
            commitId = targetCommit,
            created = create && branchOldId == null,
            resetBranch = create && branchOldId != null,
            alreadyOnBranch = alreadyOn,
            updated = update.updated,
            removed = update.removed,
            warnings = warnings,
            carriedOverLocalChanges = update.carriedOverLocalChanges,
            message = message
        )
    }

    /** Detaches HEAD at [commit] with optional reflog wording/identity. */
    fun checkoutDetached(
        commit: ObjectId,
        force: Boolean = false,
        displayArg: String? = null,
        ident: PersonIdent = DEFAULT_IDENT
    ): CheckoutResult {
        val target = parser.peelToCommit(commit, commit.name())
        val state = repoState()
        refuseUnmergedIndex(force)
        val alreadyDetachedAtTarget = state.ref is DirectRef &&
            state.headId == target
        val warnings = ArrayList<String>()
        var update = WorktreeUpdateResult(0, 0)
        val headUpdater = HeadUpdater(repository)
        val expectedOld = when (val ref = state.ref) {
            is DirectRef -> ref.objectId
            null -> ObjectId.ZERO
            is SymbolicRef -> null
        }
        val changes = ArrayList<RefChange>()
        changes.add(RefChange.Direct("HEAD", target, expectedOld))
        currentBranchExpectation(state)?.let { (name, expected) ->
            if (changes.none { it.name == name }) {
                changes.add(RefChange.Expect(name, expected))
            }
        }
        // Re-checking out the commit HEAD is already detached at is a no-op
        // for reflog purposes, exactly like `git checkout <same-tag>` (with or
        // without --force).
        val reflogEntries = if (alreadyDetachedAtTarget) {
            emptyList()
        } else {
            listOf(
                ReflogEntry(
                    "HEAD",
                    state.headId ?: ObjectId.ZERO,
                    target,
                    ident,
                    "checkout: moving from ${oldDisplay(state)} to " +
                        (displayArg ?: target.name())
                )
            )
        }
        val transaction = headUpdater.beginTransaction(
            changes = changes,
            reflogEntries = reflogEntries,
            expected = state
        )
        val mergeStateTransaction = try {
            beginMergeStateClear()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }
        var worktreeTransaction: WorktreeUpdateTransaction? = null
        try {
            if (!alreadyDetachedAtTarget || force) {
                worktreeTransaction = WorktreeUpdater(repository).updateToTreeWithRollback(
                    commitTree(target),
                    WorktreeUpdatePolicy(force = force)
                )
                update = worktreeTransaction.result
                warnings.addAll(update.warnings)
            }
        } catch (failure: Throwable) {
            transaction.abort()
            mergeStateTransaction?.abort()
            throw failure
        }
        try {
            warnings.addAll(transaction.publish())
            worktreeTransaction?.commit()
            mergeStateTransaction?.let { clear ->
                clear.clearMergeFiles()
                warnings.addAll(clear.commit())
            }
        } catch (failure: Throwable) {
            transaction.abort()
            val mergeStateErrors = mergeStateTransaction?.abort().orEmpty()
            val rollbackErrors = worktreeTransaction?.rollback().orEmpty() + mergeStateErrors
            throw rollbackCheckout(
                failure,
                rollbackErrors,
                "detached checkout failed after updating the working tree"
            )
        }
        val raw = objects.readRaw(target)
        val parsed = Commit.parse(raw.data)
        val subject = org.kgit.core.repo.CommitMessage.subject(parsed.message)
        val short = abbreviate(target)
        return CheckoutResult(
            detached = true,
            commitId = target,
            updated = update.updated,
            removed = update.removed,
            warnings = warnings,
            carriedOverLocalChanges = update.carriedOverLocalChanges,
            message = "HEAD is now at $short $subject"
        )
    }

    /**
     * Restores [pathspecs] from the index, or from [source] when given.
     *
     * @param stage when 2 or 3, write the path from that conflict stage
     * (`--ours`/`-2` or `--theirs`/`-3`) to the working tree without touching
     * the unmerged index entries; the user must still `add` the result.
     * @return number of paths written or deleted.
     */
    fun checkoutPaths(
        pathspecs: List<String>,
        source: ObjectId? = null,
        stage: Int? = null
    ): Int = WorktreeUpdater(repository).restorePaths(pathspecs, source, stage)

    /**
     * Starts a transaction that removes Git's in-progress merge state after a
     * successful checkout. Only `MERGE_HEAD` marks a merge; other checkouts
     * leave the state files alone and avoid taking the merge lock.
     */
    private fun beginMergeStateClear(): MergeState.MergeStateTransaction? {
        if (!repository.gitDir.isFile("MERGE_HEAD")) return null
        return MergeState(repository.gitDir).beginTransaction()
    }

    private fun commitTree(commit: ObjectId): ObjectId {
        val raw = objects.readRaw(commit)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalArgumentException(
                "${commit.name()} is a ${raw.type.label}, not a commit"
            )
        }
        return Commit.parse(raw.data).tree
    }

    private fun repoState(): HeadUpdater.State =
        HeadUpdater(repository).state()

    /**
     * Rejects a non-forced checkout while the index is unmerged.
     *
     * Conflict stages must be resolved and staged before `HEAD` may move; a
     * forced checkout is allowed to discard them, exactly like
     * `git checkout -f HEAD`.
     */
    private fun refuseUnmergedIndex(force: Boolean) {
        if (force) return
        val paths = repository.indexFile.read().entries
            .filter { it.stage != 0 }
            .map { it.path }
            .distinct()
            .sorted()
        if (paths.isNotEmpty()) throw CheckoutUnmergedIndexException(paths)
    }

    private fun oldDisplay(state: HeadUpdater.State): String =
        state.branchName ?: state.headId?.name() ?: "HEAD"

    /**
     * Locks the branch HEAD currently points at for the whole checkout. This
     * keeps the reflog's expected-old value stable and makes a concurrent move
     * of the current branch fail before the worktree changes.
     */
    private fun currentBranchExpectation(
        state: HeadUpdater.State
    ): Pair<String, Ref?>? {
        val ref = state.ref as? SymbolicRef ?: return null
        val expected = state.headId?.let { DirectRef(ref.target, it) }
        return ref.target to expected
    }

    /**
     * Returns the original publication failure when the exact worktree/index
     * rollback succeeded, or a combined error that never claims the checkout
     * succeeded.
     */
    private fun rollbackCheckout(
        failure: Throwable,
        rollbackErrors: List<String>,
        context: String
    ): Throwable {
        if (rollbackErrors.isEmpty()) return failure
        val combined = WorktreeUpdateException(
            buildString {
                append(context)
                failure.message?.let { append(": ").append(it) }
                append("; restoring the pre-checkout index and working tree failed: ")
                append(rollbackErrors.joinToString("; "))
            },
            failure
        )
        return combined
    }

    private fun abbreviate(id: ObjectId): String {
        var length = 7
        while (length < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, length)
            if (objects.resolveAbbrev(prefix).size <= 1) return prefix
            length++
        }
        return id.name()
    }

    private companion object {
        val DEFAULT_IDENT = PersonIdent("kGit", "kgit@localhost", 0, 0)
    }
}
