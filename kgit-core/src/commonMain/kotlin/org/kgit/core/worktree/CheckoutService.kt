package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.BranchAlreadyExistsException
import org.kgit.core.repo.HeadUpdater
import org.kgit.core.repo.ReflogWriter
import org.kgit.core.repo.Repository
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
        ident: PersonIdent = DEFAULT_IDENT
    ): CheckoutResult {
        val branchRef = "refs/heads/$branchName"
        if (!refs.isValidRefName(branchRef)) {
            throw IllegalArgumentException("'$branchName' is not a valid branch name")
        }
        val state = repoState()
        val branchOldId = refs.resolve(branchRef)
        if (!create && branchOldId == null && state.branchName != branchName) {
            throw IllegalArgumentException("no such branch: '$branchName'")
        }
        if (create && !resetExisting && branchOldId != null) {
            throw BranchAlreadyExistsException("a branch named '$branchName' already exists")
        }

        val startDisplay = startPoint ?: state.branchName ?: "HEAD"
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
        if (targetCommit != null && (!alreadyOn || force)) {
            // Verify before the first worktree mutation: a concurrent HEAD move
            // must fail without touching files prepared for the old branch.
            headUpdater.verify(state)
            update = WorktreeUpdater(repository).updateToTree(
                commitTree(targetCommit),
                WorktreeUpdatePolicy(force = force)
            )
            warnings.addAll(update.warnings)
        }

        if (create && targetCommit != null) {
            if (branchOldId == null) {
                refs.update(branchRef, targetCommit, ObjectId.ZERO)
                appendReflog(
                    branchRef,
                    ObjectId.ZERO,
                    targetCommit,
                    ident,
                    "branch: Created from $startDisplay",
                    warnings
                )
            } else {
                refs.update(branchRef, targetCommit, branchOldId)
                appendReflog(
                    branchRef,
                    branchOldId,
                    targetCommit,
                    ident,
                    "branch: Reset to $startDisplay",
                    warnings
                )
            }
        }

        headUpdater.linkCurrent(branchRef, state, checkHeadId = false)
        if (targetCommit != null) {
            appendReflog(
                "HEAD",
                state.headId ?: ObjectId.ZERO,
                targetCommit,
                ident,
                "checkout: moving from ${oldDisplay(state)} to $branchName",
                warnings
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
        val alreadyDetachedAtTarget = state.ref is org.kgit.core.repo.DirectRef &&
            state.headId == target
        val warnings = ArrayList<String>()
        var update = WorktreeUpdateResult(0, 0)
        val headUpdater = HeadUpdater(repository)
        if (!alreadyDetachedAtTarget || force) {
            headUpdater.verify(state)
            update = WorktreeUpdater(repository).updateToTree(
                commitTree(target),
                WorktreeUpdatePolicy(force = force)
            )
            warnings.addAll(update.warnings)
        }
        headUpdater.verify(state)
        val expectedOld = when (val ref = state.ref) {
            is org.kgit.core.repo.DirectRef -> ref.objectId
            null -> ObjectId.ZERO
            is org.kgit.core.repo.SymbolicRef -> null
        }
        refs.writeDirect("HEAD", target, expectedOld)
        appendReflog(
            "HEAD",
            state.headId ?: ObjectId.ZERO,
            target,
            ident,
            "checkout: moving from ${oldDisplay(state)} to ${displayArg ?: target.name()}",
            warnings
        )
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
     * @return number of selected paths.
     */
    fun checkoutPaths(pathspecs: List<String>, source: ObjectId? = null): Int =
        WorktreeUpdater(repository).restorePaths(pathspecs, source)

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

    private fun oldDisplay(state: HeadUpdater.State): String =
        state.branchName ?: state.headId?.name() ?: "HEAD"

    private fun appendReflog(
        refName: String,
        oldId: ObjectId,
        newId: ObjectId,
        ident: PersonIdent,
        message: String,
        warnings: MutableList<String>
    ) {
        try {
            ReflogWriter(repository.gitDir).append(refName, oldId, newId, ident, message)
        } catch (exception: Throwable) {
            warnings.add(
                "unable to update reflog for $refName: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
        }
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
