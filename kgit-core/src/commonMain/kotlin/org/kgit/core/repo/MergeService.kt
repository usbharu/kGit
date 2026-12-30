package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.diff.ConflictStyle
import org.kgit.core.diff.MergeResult as FileMergeResult
import org.kgit.core.diff.ThreeWayMerge
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.objects.TreeItem
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.revwalk.RevisionParser
import org.kgit.core.util.WildMatch
import org.kgit.core.worktree.GitAttributes
import org.kgit.core.worktree.IgnoreRules
import org.kgit.core.worktree.IndexBuilder
import org.kgit.core.worktree.RemoveRefusedException
import org.kgit.core.worktree.StatusService
import org.kgit.core.util.GitDate
import org.kgit.core.worktree.TreeBuilder
import org.kgit.core.worktree.UntrackedFilesMode
import org.kgit.core.worktree.WorktreeConflictException
import org.kgit.core.worktree.WorktreeFiles
import org.kgit.core.worktree.WorktreePathValidator
import org.kgit.core.worktree.WorktreeTransactions
import org.kgit.core.worktree.WorktreeUpdateException
import org.kgit.core.worktree.WorktreeUpdatePolicy
import org.kgit.core.worktree.WorktreeUpdateTransaction
import org.kgit.core.worktree.WorktreeUpdater

/** Overall outcome of [MergeService.merge]. */
enum class MergeStatus {
    UP_TO_DATE,
    FAST_FORWARD,
    MERGED,
    CONFLICT
}

/** Why a path could not be merged automatically. */
enum class MergeConflictType {
    CONTENT,
    ADD_ADD,
    MODIFY_DELETE,
    DELETE_MODIFY,
    BINARY,
    SYMLINK,
    MODE,
    TYPE
}

/**
 * One conflicted path. [pathBytes] is the raw repository path; [path] is its
 * display form. `binary` conflicts deliberately have no conflict markers in the
 * working tree.
 */
data class MergeConflict(
    val path: String,
    val pathBytes: ByteArray,
    val type: MergeConflictType,
    val binary: Boolean = false
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is MergeConflict &&
                path == other.path &&
                type == other.type &&
                binary == other.binary &&
                pathBytes.contentEquals(other.pathBytes)
            )

    override fun hashCode(): Int {
        var result = path.hashCode()
        result = 31 * result + pathBytes.contentHashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + binary.hashCode()
        return result
    }
}

/** Observable result of a merge operation. */
data class MergeResult(
    val status: MergeStatus,
    val target: ObjectId,
    val previousHead: ObjectId,
    val newHead: ObjectId,
    /** The newly created merge commit, or `null` for fast-forward/conflicts. */
    val mergeCommit: ObjectId?,
    val tree: ObjectId?,
    val parents: List<ObjectId>,
    val conflicts: List<MergeConflict> = emptyList(),
    /** Paths whose content was run through a three-way merge. */
    val autoMerging: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    /** False only for `--no-commit` and `--squash`, where no commit is made. */
    val committed: Boolean = true,
    val squash: Boolean = false,
    /** True when the result came from the octopus strategy. */
    val octopus: Boolean = false,
    /** Target name reported as `Fast-forwarding to: <name>`, when applicable. */
    val fastForwardedTo: String? = null,
    /** Targets reported as `Trying simple merge with <name>`. */
    val simpleMergeTargets: List<String> = emptyList()
) {
    val hasConflicts: Boolean get() = status == MergeStatus.CONFLICT
    val conflictCount: Int get() = conflicts.size
}

/** Result of [MergeService.abort]. */
data class MergeAbortResult(
    val restoredHead: ObjectId,
    val previousHead: ObjectId?,
    val warnings: List<String> = emptyList()
)

/** `--ff-only` was requested but the target is not a descendant of HEAD. */
class MergeNotFastForwardException :
    RuntimeException("Not possible to fast-forward, aborting.")

/** Octopus strategy found a conflict; kGit refuses before touching the worktree. */
class OctopusMergeConflictException(
    val paths: List<String>,
    val attemptedTargets: List<String> = emptyList(),
    val fastForwardedTo: String? = null
) : RuntimeException("octopus merge conflicts are not supported")

/** The two histories have no common ancestor. */
class UnrelatedHistoriesException :
    RuntimeException("refusing to merge unrelated histories")

/** Local state makes the merge unsafe to start. The message is user-facing. */
open class MergeRefusedException(message: String) : RuntimeException(message)

/**
 * The merge would overwrite local edits on a path whose index entry is flagged
 * `skip-worktree` or `assume-unchanged`. Git reports the same local-changes
 * message and exits 2 for a non-fast-forward merge (1 for a fast-forward).
 */
class MergeLocalChangesException(
    message: String,
    val exitCode: Int
) : MergeRefusedException(message)

/** A file/directory path collision that cannot be represented by a tree. */
class MergePathConflictException(message: String) : RuntimeException(message)

/**
 * Three-way merge of a commit into the current branch.
 *
 * The service owns the ordering rules that make a merge safe to retry: the
 * index and working tree must be clean (untracked files are allowed but never
 * overwritten), `ORIG_HEAD` is written before files change, and `HEAD` moves
 * only after the new tree/index are ready. On conflicts it leaves `HEAD` alone
 * and publishes stage 1/2/3 entries plus `MERGE_HEAD`/`MERGE_MSG`.
 *
 * Criss-cross histories can have several best merge bases. Recursive virtual
 * base merging is not implemented in this stage, so such merges are rejected
 * explicitly before any worktree/index/ref state is changed.
 */
class MergeService(private val repository: Repository) {
    private val objects = repository.objectDatabase
    private val workTree = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val state = MergeState(repository.gitDir)
    private val parser = RevisionParser(repository)
    private val contentMerge = ThreeWayMerge()
    private val commitBuilder = CommitBuilder(objects)
    private val attributes = GitAttributes(
        workTree,
        repository.config,
        repository.isWindows,
        gitDir = repository.gitDir
    )
    private val ignoreRules = IgnoreRules(
        repository.gitDir,
        workTree,
        repository.config,
        repository.externalFileReader,
        repository.homeDirectory,
        ignoreCase = repository.ignoreCase
    )
    private val fileModeTrusted: Boolean =
        repository.config.getBoolean("core", null, "filemode") ?: true

    /**
     * Merges [target] into the current branch.
     *
     * @param targetArg the spelling supplied by the user, used in reflog
     * messages (`merge <target>: ...`); defaults to the full object id.
     * @param targetLabel label for the `>>>>>>>` conflict marker; defaults to
     * [targetArg].
     * @param commit false for `--no-commit`; a clean three-way merge then leaves
     * `MERGE_HEAD`/`MERGE_MSG` for a later `commit`.
     * @param ff explicit `--ff`; overrides `merge.ff`. Ignored when [noFf] or
     * [ffOnly] is set.
     * @param intoName `--into-name`; replaces the current branch in the default
     * merge message's ` into <name>` suffix.
     */
    fun merge(
        target: ObjectId,
        author: PersonIdent,
        committer: PersonIdent,
        message: String? = null,
        noFf: Boolean = false,
        ffOnly: Boolean = false,
        targetArg: String? = null,
        targetLabel: String? = null,
        commit: Boolean = true,
        ff: Boolean = false,
        intoName: String? = null,
        squash: Boolean = false
    ): MergeResult {
        val targetName = targetArg ?: target.name()
        val label = targetLabel ?: targetName
        val fastForwardPolicy = when {
            ffOnly -> FastForwardPolicy.ONLY
            noFf -> FastForwardPolicy.NEVER
            ff -> FastForwardPolicy.ALLOW
            else -> configuredFastForwardPolicy()
        }
        val effectiveNoFf = noFf || fastForwardPolicy == FastForwardPolicy.NEVER
        val mergeMode = if (effectiveNoFf) "no-ff".encodeToByteArray() else ByteArray(0)
        // Git treats an explicitly supplied blank message differently from no
        // message at all: a merge commit cannot be created with it.
        val emptyMessageRequested = message != null && message.isBlank()
        val targetCommitId = parser.peelToCommit(target, targetName)
        val targetCommit = readCommit(targetCommitId)
        val headUpdater = HeadUpdater(repository)
        val headSnapshot = headUpdater.state()
        val previousHead = headSnapshot.headId
            ?: throw IllegalStateException("cannot merge: HEAD does not point to a commit")
        if (state.isMergeInProgress()) {
            throw IllegalStateException(
                "You have not concluded your merge (MERGE_HEAD exists).\n" +
                    "Please, commit your changes before you merge."
            )
        }
        val headCommit = readCommit(previousHead)

        // Unmerged index entries block every merge, including an otherwise
        // no-op one. Ordinary local modifications are allowed when the target
        // is already an ancestor, matching Git's up-to-date behaviour.
        val unmergedIndex = repository.indexFile.read().entries
            .filter { it.stage != 0 }
            .map { it.path }
            .distinct()
        if (unmergedIndex.isNotEmpty()) throw unmergedIndexFailure()

        // Git records ORIG_HEAD as soon as it has resolved a merge target and
        // ruled out an in-progress merge or unmerged index. It survives every
        // later failure, including "already up to date", unrelated histories,
        // --ff-only refusal and local-change refusal. Only an invalid target or
        // a merge that never reaches this point leaves ORIG_HEAD untouched.
        try {
            state.writeOrigHead(previousHead)
        } catch (failure: Throwable) {
            throw RefUpdateException(
                "unable to write merge state: " +
                    (failure.message ?: failure::class.simpleName ?: "unknown error"),
                failure
            )
        }

        // Already up to date is safe even with other local modifications.
        if (MergeBase.isAncestor(repository, targetCommitId, previousHead)) {
            return MergeResult(
                status = MergeStatus.UP_TO_DATE,
                target = targetCommitId,
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = headCommit.tree,
                parents = listOf(previousHead),
                warnings = emptyList()
            )
        }

        val canFastForward = MergeBase.isAncestor(repository, previousHead, targetCommitId)
        if (canFastForward && fastForwardPolicy != FastForwardPolicy.NEVER) {
            ensureClean(
                changedPaths(headCommit.tree, targetCommit.tree),
                fastForward = true,
                targetTree = targetCommit.tree
            )
            return fastForward(
                previousHead,
                targetCommitId,
                targetCommit.tree,
                targetName,
                committer,
                headSnapshot,
                squash
            )
        }
        if (fastForwardPolicy == FastForwardPolicy.ONLY) {
            // Git reports the non-fast-forward condition before inspecting any
            // local changes, so no worktree/index check runs here.
            throw MergeNotFastForwardException()
        }

        val bases = MergeBase.findBest(repository, previousHead, targetCommitId)
        if (bases.isEmpty()) throw UnrelatedHistoriesException()
        if (bases.size > 1) {
            throw MergeRefusedException(
                "fatal: recursive merge bases are not supported " +
                    "(found ${bases.size} best common ancestors: " +
                    bases.joinToString(", ") { it.name() } + ")"
            )
        }
        val baseTree = readCommit(bases.first()).tree
        val baseItems = flatten(baseTree)
        val ourItems = flatten(headCommit.tree)
        val theirItems = flatten(targetCommit.tree)
        val conflictStyle = resolveConflictStyle()
        val mergeOptions = MergeOptions(
            conflictStyle = conflictStyle,
            // `git merge` labels the diff3 base section with the abbreviated
            // merge-base commit id, never with a path or branch name.
            baseLabel = abbreviate(bases.first(), abbreviationLength())
        )
        // Renames are folded into the ordinary per-path merge before anything
        // is classified. The plan removes renamed source paths and presents
        // each destination as base/ours/theirs entries at the new path.
        // Ambiguous rename combinations are rejected here, before any index,
        // worktree or state change.
        val renamePlan = planRenames(baseItems, ourItems, theirItems, label)

        val autoMerging = ArrayList<String>()
        val warnings = ArrayList<String>()
        val keys = LinkedHashSet<PathKey>()
        keys.addAll(renamePlan.base.keys)
        keys.addAll(renamePlan.ours.keys)
        keys.addAll(renamePlan.theirs.keys)
        val sortedKeys = keys.sortedWith(PATH_ORDER)
        val outcomes = LinkedHashMap<PathKey, Outcome>()
        for (key in sortedKeys) {
            outcomes[key] = classify(
                key,
                renamePlan.base[key],
                renamePlan.ours[key],
                renamePlan.theirs[key],
                label,
                mergeOptions,
                autoMerging
            )
        }
        // Renamed sources disappear from the result tree exactly like an
        // ordinary deletion, so keep an explicit outcome for each one.
        for (source in renamePlan.deletedSources) {
            outcomes[source] = Outcome.Delete
        }

        checkPathConflicts(outcomes)

        val conflicts = outcomes.values
            .filterIsInstance<Outcome.Conflict>()
            .map { it.conflict }
        for (conflict in conflicts) {
            if (conflict.binary) {
                warnings.add(
                    "Cannot merge binary files: ${conflict.path} (HEAD vs. $label)"
                )
            }
        }
        val currentIndex = repository.indexFile.read()
        val mergedIndex: DirCache?
        val mergedTree: ObjectId?
        if (conflicts.isEmpty()) {
            val entries = ArrayList<DirCacheEntry>()
            for (outcome in outcomes.values) {
                when (outcome) {
                    is Outcome.Clean -> entries.add(stageZeroEntry(outcome.item))
                    is Outcome.Delete -> Unit
                    is Outcome.Conflict -> error("conflicts were handled above")
                }
            }
            mergedIndex = DirCache(entries)
            mergedTree = TreeBuilder(objects).writeTree(mergedIndex)
        } else {
            mergedIndex = null
            mergedTree = null
        }
        val conflictAutoMerge = if (conflicts.isNotEmpty()) {
            autoMergeTree(outcomes, currentIndex)
        } else {
            mergedTree!!
        }
        // A merge only rewrites paths where the two sides differ. Unstaged
        // edits on any other path can be carried across untouched, as Git
        // does; staging anything is still refused. Git has already computed
        // AUTO_MERGE by the time it aborts for local changes, so write it too.
        try {
            ensureClean(
                changedPaths(ourItems, theirItems),
                fastForward = false,
                targetTree = targetCommit.tree
            )
        } catch (failure: MergeLocalChangesException) {
            runCatching {
                val tree = worktreeTreeForAutoMerge()
                val transaction = state.beginTransaction()
                try {
                    transaction.writeAutoMerge(tree)
                    transaction.commit()
                } catch (writeFailure: Throwable) {
                    transaction.abort()
                    throw writeFailure
                }
            }.onFailure(failure::addSuppressed)
            throw failure
        }
        if (conflicts.isNotEmpty()) {
            preflightWrites(outcomes, ourItems)
            val squashMessage = if (squash) {
                buildSquashMessage(targetCommitId, previousHead)
            } else {
                null
            }
            val messageBytes = messageWithConflicts(
                if (squash) "" else message,
                targetCommitId,
                conflicts,
                targetArg,
                intoName
            )
            val guard = headUpdater.beginGuard(headSnapshot)
            val stateTransaction = try {
                state.beginTransaction()
            } catch (failure: Throwable) {
                guard.abort()
                throw failure
            }
            try {
                // The state files are written before any conflict entry reaches
                // the index or working tree. A failure at any point restores the
                // pre-merge state and leaves no half-recorded merge.
                repository.indexFile.updateTransaction { currentIndex, publish ->
                    if (squash) {
                        stateTransaction.writeSquashState(
                            previousHead,
                            squashMessage!!,
                            conflictMessage = messageBytes,
                            autoMerge = conflictAutoMerge
                        )
                    } else {
                        stateTransaction.writeMergeState(
                            previousHead,
                            targetCommitId,
                            messageBytes,
                            mergeMode
                        )
                    }
                    val plan = prepareConflictPlan(outcomes, ourItems)
                    val snapshots = WorktreeTransactions.capture(workTree, plan.mutationRoots, repository.isWindows)
                    try {
                        val newIndex = applyConflictPlan(plan, currentIndex)
                        if (!squash) {
                            // Git records the conflicted working-tree result as a
                            // tree in AUTO_MERGE so `checkout -m` can rebuild it.
                            stateTransaction.writeAutoMerge(conflictAutoMerge)
                        }
                        publish(newIndex)
                    } catch (failure: Throwable) {
                        val rollbackErrors = WorktreeTransactions.rollback(
                            workTree,
                            snapshots,
                            plan.mutationRoots
                        )
                        throw WorktreeUpdateException(
                            buildString {
                                append("unable to write the conflict state")
                                failure.message?.let { append(": ").append(it) }
                                if (rollbackErrors.isNotEmpty()) {
                                    append("; rollback also failed: ")
                                    append(rollbackErrors.joinToString("; "))
                                }
                            },
                            failure
                        )
                    }
                }
                guard.publish()
                warnings.addAll(stateTransaction.commit())
            } catch (failure: Throwable) {
                guard.abort()
                val stateErrors = stateTransaction.abort()
                throw mergeFailure("unable to publish the conflict state", failure, stateErrors)
            }
            return MergeResult(
                status = MergeStatus.CONFLICT,
                target = targetCommitId,
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = null,
                parents = listOf(previousHead, targetCommitId),
                conflicts = conflicts,
                autoMerging = autoMerging,
                warnings = warnings,
                committed = false,
                squash = squash
            )
        }

        val finalTree = mergedTree!!
        val messageBytes = normalizeMergeMessage(message, targetCommitId, targetArg, intoName)
        val parents = listOf(previousHead, targetCommitId)
        val failOnEmptyMessage = commit && emptyMessageRequested

        if (squash) {
            val guard = headUpdater.beginGuard(headSnapshot)
            val stateTransaction = try {
                state.beginTransaction()
            } catch (failure: Throwable) {
                guard.abort()
                throw failure
            }
            var worktreeTransaction: WorktreeUpdateTransaction? = null
            try {
                stateTransaction.writeSquashState(
                    previousHead,
                    buildSquashMessage(targetCommitId, previousHead),
                    autoMerge = finalTree
                )
                worktreeTransaction = beginWorktreeUpdate(finalTree, headSnapshot)
                warnings.addAll(worktreeTransaction.result.warnings)
                guard.publish()
                worktreeTransaction.commit()
                warnings.addAll(stateTransaction.commit())
            } catch (failure: Throwable) {
                guard.abort()
                val stateErrors = stateTransaction.abort()
                val rollbackFailure = rollbackMergeTransaction(worktreeTransaction)
                throw mergeFailure(
                    "unable to publish the squashed merge",
                    failure,
                    stateErrors,
                    rollbackFailure
                )
            }
            return MergeResult(
                status = MergeStatus.MERGED,
                target = targetCommitId,
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = finalTree,
                parents = parents,
                conflicts = emptyList(),
                autoMerging = autoMerging,
                warnings = warnings,
                committed = false,
                squash = true
            )
        }

        if (!commit || failOnEmptyMessage) {
            val guard = headUpdater.beginGuard(headSnapshot)
            val stateTransaction = try {
                state.beginTransaction()
            } catch (failure: Throwable) {
                guard.abort()
                throw failure
            }
            try {
                // Publish the complete merge state before the worktree/index.
                // WorktreeUpdater rolls its own changes back on failure; abort
                // then removes the state files so no un-abortable merge remains.
                stateTransaction.writeMergeState(
                    previousHead,
                    targetCommitId,
                    messageBytes,
                    mergeMode
                )
                val update = updateWorktree(finalTree, headSnapshot)
                warnings.addAll(update)
                guard.publish()
                warnings.addAll(stateTransaction.commit())
            } catch (failure: Throwable) {
                guard.abort()
                val stateErrors = stateTransaction.abort()
                throw mergeFailure("unable to publish the --no-commit merge", failure, stateErrors)
            }
            if (failOnEmptyMessage) {
                // Git has already applied the merge and written the state by
                // this point. The CLI reports RemoveRefusedException verbatim
                // with exit status 1.
                throw RemoveRefusedException(
                    "error: Empty commit message.\n" +
                        "Not committing merge; use 'git commit' to complete the merge."
                )
            }
            return MergeResult(
                status = MergeStatus.MERGED,
                target = targetCommitId,
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = finalTree,
                parents = parents,
                conflicts = emptyList(),
                autoMerging = autoMerging,
                warnings = warnings,
                committed = false
            )
        }

        // Write the commit object before touching the worktree. If a later
        // worktree step fails, the object is simply unreachable; the branch has
        // not moved.
        val mergeCommit = commitBuilder.createCommit(
            tree = finalTree,
            parents = parents,
            author = author,
            committer = committer,
            messageBytes = messageBytes
        )
        val transaction = headUpdater.beginMoveCurrent(
            mergeCommit,
            committer,
            "merge $targetName: Merge made by the 'ort' strategy.",
            expected = headSnapshot
        )
        val stateTransaction = try {
            state.beginTransaction()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }
        var worktreeTransaction: WorktreeUpdateTransaction? = null
        var refPublished = false
        try {
            stateTransaction.writeOrigHead(previousHead)
            stateTransaction.clearMergeFiles()
            worktreeTransaction = beginWorktreeUpdate(finalTree, headSnapshot)
            warnings.addAll(worktreeTransaction.result.warnings)
            warnings.addAll(transaction.publish())
            refPublished = true
            worktreeTransaction.commit()
            warnings.addAll(stateTransaction.commit())
        } catch (failure: Throwable) {
            transaction.abort()
            val stateErrors = stateTransaction.abort()
            val rollbackFailure = if (refPublished) {
                null
            } else {
                rollbackMergeTransaction(worktreeTransaction)
            }
            throw mergeFailure(
                "merge failed after preparing its result",
                failure,
                stateErrors,
                rollbackFailure
            )
        }
        return MergeResult(
            status = MergeStatus.MERGED,
            target = targetCommitId,
            previousHead = previousHead,
            newHead = mergeCommit,
            mergeCommit = mergeCommit,
            tree = finalTree,
            parents = parents,
            conflicts = emptyList(),
            autoMerging = autoMerging,
            warnings = warnings,
            committed = true
        )
    }

    /**
     * Merges two or more non-redundant heads with Git's octopus rules.
     *
     * The caller must already have removed targets that are ancestors of HEAD
     * or of another target. Clean merges are committed with every effective
     * head as a parent. Content conflicts are refused before the index or
     * working tree is touched; kGit does not publish octopus conflict state.
     */
    fun octopusMerge(
        targets: List<ObjectId>,
        targetArgs: List<String>,
        author: PersonIdent,
        committer: PersonIdent,
        message: String? = null,
        noFf: Boolean = false,
        ffOnly: Boolean = false,
        commit: Boolean = true,
        ff: Boolean = false,
        intoName: String? = null,
        squash: Boolean = false
    ): MergeResult {
        require(targets.size >= 2) { "octopus merge needs at least two targets" }
        require(targets.size == targetArgs.size) { "every target needs a spelling" }
        val headUpdater = HeadUpdater(repository)
        val headSnapshot = headUpdater.state()
        val previousHead = headSnapshot.headId
            ?: throw IllegalStateException("cannot merge: HEAD does not point to a commit")
        if (state.isMergeInProgress()) {
            throw IllegalStateException(
                "You have not concluded your merge (MERGE_HEAD exists).\n" +
                    "Please, commit your changes before you merge."
            )
        }
        val headCommit = readCommit(previousHead)
        val fastForwardPolicy = when {
            ffOnly -> FastForwardPolicy.ONLY
            noFf -> FastForwardPolicy.NEVER
            ff -> FastForwardPolicy.ALLOW
            else -> configuredFastForwardPolicy()
        }
        val effectiveNoFf = noFf || fastForwardPolicy == FastForwardPolicy.NEVER
        val mergeMode = if (effectiveNoFf) "no-ff".encodeToByteArray() else ByteArray(0)
        val unmerged = repository.indexFile.read().entries
            .filter { it.stage != 0 }
            .map { it.path }
            .distinct()
        if (unmerged.isNotEmpty()) throw unmergedIndexFailure()
        try {
            state.writeOrigHead(previousHead)
        } catch (failure: Throwable) {
            throw RefUpdateException(
                "unable to write merge state: " +
                    (failure.message ?: failure::class.simpleName ?: "unknown error"),
                failure
            )
        }

        if (fastForwardPolicy == FastForwardPolicy.ONLY) {
            // No sequence of two or more heads can be a single fast-forward.
            throw MergeNotFastForwardException()
        }
        // Git's octopus driver starts from the first head whenever HEAD is its
        // ancestor, even with --no-ff: the index is fast-forwarded internally
        // but the commit still keeps HEAD as the first parent in that case.
        val startFromFirst = MergeBase.isAncestor(repository, previousHead, targets.first())
        var currentId = if (startFromFirst) targets.first() else previousHead
        var currentTree = if (startFromFirst) {
            readCommit(targets.first()).tree
        } else {
            headCommit.tree
        }
        val mergeTargets = if (startFromFirst) targets.drop(1) else targets
        val mergeTargetArgs = if (startFromFirst) targetArgs.drop(1) else targetArgs
        val autoMerging = ArrayList<String>()
        val warnings = ArrayList<String>()
        val conflictStyle = resolveConflictStyle()
        for ((index, targetId) in mergeTargets.withIndex()) {
            if (MergeBase.isAncestor(repository, targetId, currentId)) continue
            val spec = mergeTargetArgs[index]
            val bases = MergeBase.findBest(repository, currentId, targetId)
            if (bases.isEmpty()) throw UnrelatedHistoriesException()
            if (bases.size > 1) {
                throw MergeRefusedException(
                    "fatal: recursive merge bases are not supported " +
                        "(found ${bases.size} best common ancestors: " +
                        bases.joinToString(", ") { it.name() } + ")"
                )
            }
            val baseTree = readCommit(bases.first()).tree
            val theirTree = readCommit(targetId).tree
            val baseItems = flatten(baseTree)
            val ourItems = flatten(currentTree)
            val theirItems = flatten(theirTree)
            val mergeOptions = MergeOptions(
                conflictStyle = conflictStyle,
                baseLabel = abbreviate(bases.first(), abbreviationLength())
            )
            val renamePlan = planRenames(baseItems, ourItems, theirItems, spec)
            val keys = LinkedHashSet<PathKey>()
            keys.addAll(renamePlan.base.keys)
            keys.addAll(renamePlan.ours.keys)
            keys.addAll(renamePlan.theirs.keys)
            val outcomes = LinkedHashMap<PathKey, Outcome>()
            for (key in keys.sortedWith(PATH_ORDER)) {
                outcomes[key] = classify(
                    key,
                    renamePlan.base[key],
                    renamePlan.ours[key],
                    renamePlan.theirs[key],
                    spec,
                    mergeOptions,
                    autoMerging
                )
            }
            for (source in renamePlan.deletedSources) {
                outcomes[source] = Outcome.Delete
            }
            checkPathConflicts(outcomes)
            val conflicts = outcomes.values.filterIsInstance<Outcome.Conflict>()
            if (conflicts.isNotEmpty()) {
                val paths = conflicts.map { it.conflict.path }.distinct().sorted()
                // Git's octopus driver aborts without leaving merge state for
                // every 4+ head merge, and for a 3-head merge whose first
                // (non-fast-forward) target conflicts with HEAD. Only a
                // 3-head conflict after the first target fast-forwarded or
                // merged cleanly is recorded for resolution.
                if (targets.size >= 3 || (!startFromFirst && index == 0)) {
                    throw OctopusMergeConflictException(
                        paths,
                        attemptedTargets = mergeTargetArgs.take(index + 1),
                        fastForwardedTo = if (startFromFirst) targetArgs.first() else null
                    )
                }
                val conflictMessage = octopusConflictMessage(
                    message,
                    targetArgs,
                    intoName,
                    conflicts.map { it.conflict },
                    squash
                )
                val currentIndex = DirCache(
                    flatten(currentTree).values.map { stageZeroEntry(it) }
                )
                val conflictTree = autoMergeTree(outcomes, currentIndex)
                val plan = prepareConflictPlan(outcomes, ourItems)
                preflightWrites(outcomes, ourItems)
                val touched = HashSet<PathKey>()
                touched.addAll(changedPaths(headCommit.tree, currentTree))
                touched.addAll(changedPaths(currentTree, theirTree))
                ensureClean(touched, fastForward = false, targetTree = theirTree)

                val guard = headUpdater.beginGuard(headSnapshot)
                val stateTransaction = try {
                    state.beginTransaction()
                } catch (failure: Throwable) {
                    guard.abort()
                    throw failure
                }
                var worktreeTransaction: WorktreeUpdateTransaction? = null
                try {
                    if (squash) {
                        stateTransaction.writeSquashState(
                            previousHead,
                            buildSquashMessage(targets, previousHead),
                            conflictMessage = conflictMessage
                        )
                    } else {
                        stateTransaction.writeMergeState(
                            previousHead,
                            targets,
                            conflictMessage,
                            mergeMode
                        )
                    }
                    worktreeTransaction = beginWorktreeUpdate(conflictTree, headSnapshot)
                    repository.indexFile.updateTransaction { index, publish ->
                        publish(applyConflictPlan(plan, index))
                    }
                    guard.publish()
                    worktreeTransaction.commit()
                    warnings.addAll(stateTransaction.commit())
                } catch (failure: Throwable) {
                    guard.abort()
                    val stateErrors = stateTransaction.abort()
                    val rollbackFailure = rollbackMergeTransaction(worktreeTransaction)
                    throw mergeFailure(
                        "unable to publish the octopus conflict state",
                        failure,
                        stateErrors,
                        rollbackFailure
                    )
                }
                val conflictParents = if (startFromFirst && !effectiveNoFf) {
                    targets
                } else {
                    listOf(previousHead) + targets
                }
                return MergeResult(
                    status = MergeStatus.CONFLICT,
                    target = targetId,
                    previousHead = previousHead,
                    newHead = previousHead,
                    mergeCommit = null,
                    tree = null,
                    parents = conflictParents,
                    conflicts = conflicts.map { it.conflict },
                    autoMerging = autoMerging,
                    warnings = warnings,
                    committed = false,
                    squash = squash,
                    octopus = true,
                    fastForwardedTo = if (startFromFirst) targetArgs.first() else null,
                    simpleMergeTargets = mergeTargetArgs
                )
            }
            val entries = ArrayList<DirCacheEntry>()
            for (outcome in outcomes.values) {
                when (outcome) {
                    is Outcome.Clean -> entries.add(stageZeroEntry(outcome.item))
                    is Outcome.Delete -> Unit
                    is Outcome.Conflict -> error("conflicts were handled above")
                }
            }
            currentTree = TreeBuilder(objects).writeTree(DirCache(entries))
            currentId = targetId
        }

        val parents = if (startFromFirst && !effectiveNoFf) {
            targets
        } else {
            listOf(previousHead) + targets
        }
        val messageBytes = octopusMessage(message, targetArgs, intoName)
        val reflog = "merge ${targetArgs.joinToString(" ")}: " +
            "Merge made by the 'octopus' strategy."

        if (squash) {
            val guard = headUpdater.beginGuard(headSnapshot)
            val stateTransaction = try {
                state.beginTransaction()
            } catch (failure: Throwable) {
                guard.abort()
                throw failure
            }
            var worktreeTransaction: WorktreeUpdateTransaction? = null
            try {
                stateTransaction.writeSquashState(
                    previousHead,
                    buildSquashMessage(targets, previousHead)
                )
                worktreeTransaction = beginWorktreeUpdate(currentTree, headSnapshot)
                warnings.addAll(worktreeTransaction.result.warnings)
                guard.publish()
                worktreeTransaction.commit()
                warnings.addAll(stateTransaction.commit())
            } catch (failure: Throwable) {
                guard.abort()
                val stateErrors = stateTransaction.abort()
                val rollbackFailure = rollbackMergeTransaction(worktreeTransaction)
                throw mergeFailure(
                    "unable to publish the squashed octopus merge",
                    failure,
                    stateErrors,
                    rollbackFailure
                )
            }
            return MergeResult(
                status = MergeStatus.MERGED,
                target = targets.last(),
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = currentTree,
                parents = parents,
                conflicts = emptyList(),
                autoMerging = autoMerging,
                warnings = warnings,
                committed = false,
                squash = true,
                octopus = true,
                fastForwardedTo = if (startFromFirst) targetArgs.first() else null,
                simpleMergeTargets = mergeTargetArgs
            )
        }

        if (!commit) {
            val guard = headUpdater.beginGuard(headSnapshot)
            val stateTransaction = try {
                state.beginTransaction()
            } catch (failure: Throwable) {
                guard.abort()
                throw failure
            }
            try {
                stateTransaction.writeMergeState(
                    previousHead,
                    targets,
                    messageBytes,
                    mergeMode
                )
                warnings.addAll(updateWorktree(currentTree, headSnapshot))
                guard.publish()
                warnings.addAll(stateTransaction.commit())
            } catch (failure: Throwable) {
                guard.abort()
                val stateErrors = stateTransaction.abort()
                throw mergeFailure(
                    "unable to publish the octopus merge",
                    failure,
                    stateErrors
                )
            }
            return MergeResult(
                status = MergeStatus.MERGED,
                target = targets.last(),
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = currentTree,
                parents = parents,
                conflicts = emptyList(),
                autoMerging = autoMerging,
                warnings = warnings,
                committed = false,
                octopus = true,
                fastForwardedTo = if (startFromFirst) targetArgs.first() else null,
                simpleMergeTargets = mergeTargetArgs
            )
        }

        val mergeCommit = commitBuilder.createCommit(
            tree = currentTree,
            parents = parents,
            author = author,
            committer = committer,
            messageBytes = messageBytes
        )
        val transaction = headUpdater.beginMoveCurrent(
            mergeCommit,
            committer,
            reflog,
            expected = headSnapshot
        )
        val stateTransaction = try {
            state.beginTransaction()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }
        var worktreeTransaction: WorktreeUpdateTransaction? = null
        var refPublished = false
        try {
            stateTransaction.writeOrigHead(previousHead)
            stateTransaction.clearMergeFiles()
            worktreeTransaction = beginWorktreeUpdate(currentTree, headSnapshot)
            warnings.addAll(worktreeTransaction.result.warnings)
            warnings.addAll(transaction.publish())
            refPublished = true
            worktreeTransaction.commit()
            warnings.addAll(stateTransaction.commit())
        } catch (failure: Throwable) {
            transaction.abort()
            val stateErrors = stateTransaction.abort()
            val rollbackFailure = if (refPublished) {
                null
            } else {
                rollbackMergeTransaction(worktreeTransaction)
            }
            throw mergeFailure(
                "octopus merge failed after preparing its result",
                failure,
                stateErrors,
                rollbackFailure
            )
        }
        return MergeResult(
            status = MergeStatus.MERGED,
            target = targets.last(),
            previousHead = previousHead,
            newHead = mergeCommit,
            mergeCommit = mergeCommit,
            tree = currentTree,
            parents = parents,
            conflicts = emptyList(),
            autoMerging = autoMerging,
            warnings = warnings,
            committed = true,
            octopus = true,
            fastForwardedTo = if (startFromFirst) targetArgs.first() else null,
            simpleMergeTargets = mergeTargetArgs
        )
    }

    private fun octopusMessage(
        message: String?,
        targetArgs: List<String>,
        intoName: String?
    ): ByteArray {
        if (message != null) {
            if (message.isBlank()) return ByteArray(0)
            return (message.trimEnd('\r', '\n') + "\n").encodeToByteArray()
        }
        return (octopusDefaultTitle(targetArgs, intoName) + "\n").encodeToByteArray()
    }

    private fun octopusDefaultTitle(
        targetArgs: List<String>,
        intoName: String?
    ): String {
        val names = targetArgs.map { spec ->
            val refName = resolveRefName(spec)
            if (refName != null && refName.startsWith("refs/heads/")) {
                refDisplayName(spec, refName, "refs/heads/")
            } else {
                spec
            }
        }.map { "'$it'" }
        val title = if (names.size == 2) {
            "Merge branches ${names[0]} and ${names[1]}"
        } else {
            "Merge branches " + names.dropLast(1).joinToString(", ") +
                " and " + names.last()
        }
        return title + mergeDestination(intoName)
    }

    private fun octopusConflictMessage(
        message: String?,
        targetArgs: List<String>,
        intoName: String?,
        conflicts: List<MergeConflict>,
        squash: Boolean
    ): ByteArray {
        val base = when {
            squash -> ""
            message != null -> message.trimEnd('\r', '\n')
            else -> octopusDefaultTitle(targetArgs, intoName)
        }
        val paths = conflicts.map { it.path }.distinct().sorted()
        return buildString {
            if (base.isEmpty()) {
                append('\n')
            } else {
                append(base).append("\n\n")
            }
            append("# Conflicts:\n")
            for (path in paths) append("#\t").append(path).append('\n')
        }.encodeToByteArray()
    }

    /**
     * Aborts the merge recorded by `MERGE_HEAD` without doing a hard reset.
     *
     * Paths involved in the merge (unmerged entries, staged entries that differ
     * from `ORIG_HEAD`, and paths changed by `MERGE_HEAD`) are restored from
     * `ORIG_HEAD`; unrelated unstaged working-tree edits survive. This matches
     * `git merge --abort`, which behaves like `reset --merge` and therefore
     * discards staged changes but keeps unstaged edits on untouched paths.
     */
    fun abort(ident: PersonIdent = DEFAULT_IDENT): MergeAbortResult {
        if (!state.isMergeInProgress()) {
            throw IllegalStateException("There is no merge to abort (MERGE_HEAD missing).")
        }
        val headUpdater = HeadUpdater(repository)
        val headSnapshot = headUpdater.state()
        val currentHead = headSnapshot.headId
            ?: throw IllegalStateException("cannot abort: HEAD does not point to a commit")
        // Git's `merge --abort` still succeeds when ORIG_HEAD was removed: it
        // falls back to HEAD, cleans the merge state and leaves the worktree at
        // HEAD. Only an ORIG_HEAD that names a different commit is an error.
        val storedOrig = state.origHead()
        val orig = storedOrig ?: currentHead
        if (orig != currentHead) {
            throw IllegalStateException(
                "Cannot abort the merge: HEAD moved to ${currentHead.name()} since the " +
                    "merge started (ORIG_HEAD is ${orig.name()})."
            )
        }

        val origCommit = readCommit(orig)
        val origItems = flatten(origCommit.tree)
        val mergeHeadItems = state.mergeHeads().map { flatten(readCommit(it).tree) }
        val currentIndex = repository.indexFile.read()

        val involved = LinkedHashSet<PathKey>()
        for (entry in currentIndex.entries) {
            if (entry.stage != 0) involved.add(PathKey(entry.pathBytes))
        }
        val stageZero = LinkedHashMap<PathKey, DirCacheEntry>()
        for (entry in currentIndex.entries) {
            if (entry.stage == 0) stageZero[PathKey(entry.pathBytes)] = entry
        }
        for (key in unionKeys(stageZero, origItems)) {
            val entry = stageZero[key]
            if (entry == null || !same(entry, origItems[key])) involved.add(key)
        }
        for (items in mergeHeadItems) {
            for (key in unionKeys(items, origItems)) {
                if (!same(items[key], origItems[key])) involved.add(key)
            }
        }
        WorktreePathValidator.validate(
            involved.map { it.bytes },
            "merge abort",
            repository.isWindows
        )

        val ordered = involved.sortedWith(PATH_ORDER)
        val writes = LinkedHashMap<PathKey, TreeItem>()
        val writeData = HashMap<PathKey, ByteArray>()
        for (key in ordered) {
            val item = origItems[key] ?: continue
            if (!item.mode.isGitlink) writeData[key] = readBlob(item.id)
            writes[key] = item
        }

        // A directory occupying an involved path is only safe to replace when
        // it has no untracked content. Git refuses the same way.
        for (key in ordered) {
            if (!workTree.isDirectory(key.path)) continue
            if (workTree.list(key.path).isNotEmpty()) {
                throw IllegalStateException(
                    "error: Updating '${key.path}' would lose untracked files in it\n" +
                        "fatal: Could not reset index file to revision 'HEAD'."
                )
            }
        }

        val mutationRoots = LinkedHashSet<String>()
        for (key in ordered) {
            mutationRoots.add(key.path)
            var slash = key.path.indexOf('/')
            while (slash >= 0) {
                val ancestor = key.path.substring(0, slash)
                if (workTree.exists(ancestor) && !workTree.isDirectory(ancestor)) {
                    mutationRoots.add(ancestor)
                }
                slash = key.path.indexOf('/', slash + 1)
            }
        }

        val transaction = headUpdater.beginMoveCurrent(
            orig,
            ident,
            "reset: moving to HEAD",
            expected = headSnapshot
        )
        val stateTransaction = try {
            state.beginTransaction()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }
        val warnings = ArrayList<String>()
        try {
            if (storedOrig == null) stateTransaction.writeOrigHead(currentHead)
            stateTransaction.clearMergeFiles()
            repository.indexFile.updateTransaction { currentIndex, publish ->
                val newIndex = IndexBuilder.fromTree(objects, origCommit.tree, currentIndex)
                val snapshots = WorktreeTransactions.capture(workTree, mutationRoots, repository.isWindows)
                try {
                    // Delete deepest paths first, then restore every involved path
                    // from ORIG_HEAD. Unrelated worktree files are never touched.
                    for (key in ordered.reversed()) {
                        if (key in writes) continue
                        if (workTree.exists(key.path)) {
                            if (!WorktreeFiles.deletePath(workTree, key.path) &&
                                workTree.isDirectory(key.path)
                            ) {
                                throw IllegalStateException(
                                    "error: cannot remove '${key.path}': directory is not empty"
                                )
                            }
                        }
                    }
                    for (key in ordered) {
                        val item = writes[key] ?: continue
                        if (item.mode.isGitlink) continue
                        if (workTree.isDirectory(item.path)) {
                            if (workTree.list(item.path).isNotEmpty()) {
                                throw IllegalStateException(
                                    "error: Updating '${item.path}' would lose untracked files in it"
                                )
                            }
                            workTree.delete(item.path)
                        }
                        WorktreeFiles.writeFile(
                            workTree,
                            item.path,
                            item.mode,
                            writeData.getValue(key),
                            attributes
                        )
                    }
                    publish(newIndex)
                } catch (failure: Throwable) {
                    val rollbackErrors = WorktreeTransactions.rollback(
                        workTree,
                        snapshots,
                        mutationRoots
                    )
                    throw WorktreeUpdateException(
                        buildString {
                            append("unable to abort the merge")
                            failure.message?.let { append(": ").append(it) }
                            if (rollbackErrors.isNotEmpty()) {
                                append("; rollback also failed: ")
                                append(rollbackErrors.joinToString("; "))
                            }
                        },
                        failure
                    )
                }
            }
            warnings.addAll(transaction.publish())
            warnings.addAll(stateTransaction.commit())
        } catch (failure: Throwable) {
            transaction.abort()
            val stateErrors = stateTransaction.abort()
            val rollbackFailure = rollbackMergeWorktree(origCommit.tree)
            throw mergeFailure(
                "unable to abort the merge",
                failure,
                stateErrors,
                rollbackFailure
            )
        }
        return MergeAbortResult(
            restoredHead = orig,
            previousHead = currentHead,
            warnings = warnings
        )
    }

    private fun fastForward(
        previousHead: ObjectId,
        targetCommitId: ObjectId,
        targetTree: ObjectId,
        targetName: String,
        committer: PersonIdent,
        headSnapshot: HeadUpdater.State,
        squash: Boolean
    ): MergeResult {
        val warnings = ArrayList<String>()
        if (squash) {
            val stateTransaction = state.beginTransaction()
            var worktreeTransaction: WorktreeUpdateTransaction? = null
            try {
                stateTransaction.writeSquashState(
                    previousHead,
                    buildSquashMessage(targetCommitId, previousHead)
                )
                worktreeTransaction = beginWorktreeUpdate(targetTree, headSnapshot)
                warnings.addAll(worktreeTransaction.result.warnings)
                worktreeTransaction.commit()
                warnings.addAll(stateTransaction.commit())
            } catch (failure: Throwable) {
                val stateErrors = stateTransaction.abort()
                val rollbackFailure = rollbackMergeTransaction(worktreeTransaction)
                throw mergeFailure(
                    "fast-forward squash failed after preparing its result",
                    failure,
                    stateErrors,
                    rollbackFailure
                )
            }
            return MergeResult(
                status = MergeStatus.FAST_FORWARD,
                target = targetCommitId,
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = targetTree,
                parents = listOf(targetCommitId),
                conflicts = emptyList(),
                warnings = warnings,
                committed = false,
                squash = true
            )
        }
        val transaction = HeadUpdater(repository).beginMoveCurrent(
            targetCommitId,
            committer,
            "merge $targetName: Fast-forward",
            expected = headSnapshot
        )
        val stateTransaction = try {
            state.beginTransaction()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }
        var worktreeTransaction: WorktreeUpdateTransaction? = null
        var refPublished = false
        try {
            stateTransaction.writeOrigHead(previousHead)
            stateTransaction.clearMergeFiles()
            worktreeTransaction = beginWorktreeUpdate(targetTree, headSnapshot)
            warnings.addAll(worktreeTransaction.result.warnings)
            warnings.addAll(transaction.publish())
            refPublished = true
            worktreeTransaction.commit()
            warnings.addAll(stateTransaction.commit())
        } catch (failure: Throwable) {
            transaction.abort()
            val stateErrors = stateTransaction.abort()
            val rollbackFailure = if (refPublished) {
                null
            } else {
                rollbackMergeTransaction(worktreeTransaction)
            }
            throw mergeFailure(
                "fast-forward merge failed after preparing its result",
                failure,
                stateErrors,
                rollbackFailure
            )
        }
        return MergeResult(
            status = MergeStatus.FAST_FORWARD,
            target = targetCommitId,
            previousHead = previousHead,
            newHead = targetCommitId,
            mergeCommit = null,
            tree = targetTree,
            parents = listOf(targetCommitId),
            conflicts = emptyList(),
            warnings = warnings
        )
    }

    /** Restores a merge's pre-operation tree/index, returning the failure if any. */
    private fun rollbackMergeWorktree(tree: ObjectId): Throwable? {
        return try {
            WorktreeUpdater(repository).updateToTree(
                tree,
                WorktreeUpdatePolicy(force = true)
            )
            null
        } catch (failure: Throwable) {
            failure
        }
    }

    /**
     * Combines the original merge failure with merge-state and worktree rollback
     * failures. The caller never receives a success result when recovery failed.
     */
    private fun mergeFailure(
        context: String,
        failure: Throwable,
        stateErrors: List<String>,
        rollbackFailure: Throwable? = null
    ): Throwable {
        if (stateErrors.isEmpty() && rollbackFailure == null) return failure
        val combined = WorktreeUpdateException(
            buildString {
                append(context)
                failure.message?.let { append(": ").append(it) }
                if (rollbackFailure != null) {
                    append("; worktree/index rollback also failed: ")
                    append(
                        rollbackFailure.message
                            ?: rollbackFailure::class.simpleName
                            ?: "unknown error"
                    )
                }
                if (stateErrors.isNotEmpty()) {
                    append("; merge-state rollback also failed: ")
                    append(stateErrors.joinToString("; "))
                }
            },
            failure
        )
        rollbackFailure?.let { combined.addSuppressed(it) }
        return combined
    }

    private fun updateWorktree(
        targetTree: ObjectId,
        headSnapshot: HeadUpdater.State
    ): List<String> {
        // Verify again immediately before the first file is touched. A HEAD
        // move between operation planning and this point must not publish a
        // tree prepared for the old branch.
        HeadUpdater(repository).verify(headSnapshot)
        return try {
            WorktreeUpdater(repository).updateToTree(targetTree).warnings
        } catch (exception: WorktreeConflictException) {
            throw MergeRefusedException(exception.message ?: "unable to update the working tree")
        }
    }

    /**
     * Applies the merge result while retaining the exact pre-merge index and
     * working-tree snapshots until the caller publishes the branch.
     */
    private fun beginWorktreeUpdate(
        targetTree: ObjectId,
        headSnapshot: HeadUpdater.State
    ): WorktreeUpdateTransaction {
        HeadUpdater(repository).verify(headSnapshot)
        return try {
            WorktreeUpdater(repository).updateToTreeWithRollback(targetTree)
        } catch (exception: WorktreeConflictException) {
            throw MergeRefusedException(exception.message ?: "unable to update the working tree")
        }
    }

    private fun rollbackMergeTransaction(
        transaction: WorktreeUpdateTransaction?
    ): Throwable? {
        if (transaction == null) return null
        val errors = transaction.rollback()
        if (errors.isEmpty()) return null
        return WorktreeUpdateException(
            "unable to restore the pre-merge index and working tree: " +
                errors.joinToString("; "),
            IllegalStateException("worktree rollback failed")
        )
    }

    private fun unmergedIndexFailure(): MergeRefusedException = MergeRefusedException(
        buildString {
            append("error: Merging is not possible because you have unmerged files.\n")
            append("hint: Fix them up in the work tree, and then use 'git add/rm <file>'\n")
            append("hint: as appropriate to mark resolution and make a commit.\n")
            append("fatal: Exiting because of an unresolved conflict.")
        }
    )

    /**
     * Rejects index state that the merge cannot preserve safely.
     *
     * Staged changes and unmerged entries always block. An unstaged change
     * only blocks when the merge would update or delete that same path;
     * unrelated edits are carried through by [WorktreeUpdater].
     *
     * `skip-worktree` and `assume-unchanged` entries are invisible to
     * [StatusService], so they are compared directly against the working tree.
     * Git only refuses when such an entry is part of what the merge updates;
     * an unrelated flagged edit survives the merge untouched.
     */
    /**
     * Git's AUTO_MERGE on a merge aborted for local changes records the current
     * working-tree state (the "ours" side it used), not the clean merge result.
     */
    private fun worktreeTreeForAutoMerge(): ObjectId {
        val index = repository.indexFile.read()
        val entries = ArrayList<DirCacheEntry>()
        for (entry in index.entries) {
            if (entry.stage != 0 || entry.intentToAdd) continue
            val path = entry.path
            if (entry.skipWorktree || entry.assumeValid || entry.mode.isGitlink) {
                entries.add(entry)
                continue
            }
            if (!workTree.exists(path)) continue
            if (workTree.isDirectory(path)) continue
            val symbolicLink = workTree.isSymbolicLink(path)
            val bytes = try {
                if (symbolicLink) workTree.readSymbolicLinkBytes(path) else workTree.read(path)
            } catch (_: Throwable) {
                entries.add(entry)
                continue
            }
            val cleaned = if (symbolicLink) {
                bytes
            } else {
                runCatching { attributes.clean(path, bytes) }.getOrElse { bytes }
            }
            val mode = when {
                symbolicLink -> FileMode.SYMLINK
                fileModeTrusted && workTree.isExecutable(path) -> FileMode.EXECUTABLE_FILE
                else -> FileMode.REGULAR_FILE
            }
            entries.add(
                DirCacheEntry(
                    pathBytes = entry.pathBytes.copyOf(),
                    objectId = objects.insert(ObjectType.BLOB, cleaned),
                    mode = mode
                )
            )
        }
        return TreeBuilder(objects).writeTree(DirCache(entries))
    }

    private fun ensureClean(
        touched: Set<PathKey>,
        fastForward: Boolean,
        targetTree: ObjectId
    ) {
        val status = StatusService(repository).compute(UntrackedFilesMode.NO)
        if (status.unmerged.isNotEmpty()) {
            throw unmergedIndexFailure()
        }
        val ordinary = if (fastForward) {
            // A fast-forward may carry staged/unstaged edits on every path it
            // is not touching. On a touched path, only a state that differs
            // from the target is a loss (for example a staged deletion that the
            // target performs too is already the desired result).
            fastForwardLocalLosses(touched, targetTree)
        } else {
            status.changed.filter { entry ->
                entry.indexStatus != ' ' ||
                    (entry.workTreeStatus != ' ' &&
                        PathKey(entry.pathBytes) in touched)
            }.map { it.path }
        }
        val flagged = flaggedLocalChanges(touched)
        if (ordinary.isEmpty() && flagged.isEmpty()) return
        val paths = (ordinary + flagged)
            .distinct()
            .sortedWith(PATH_ORDER_STRINGS)
        val message = buildString {
            append("error: Your local changes to the following files would be overwritten by merge:\n")
            for (path in paths) append("\t").append(path).append('\n')
            append("Please commit your changes or stash them before you merge.\n")
            append("Aborting")
        }
        throw MergeLocalChangesException(message, if (fastForward) 1 else 2)
    }

    /**
     * Paths whose local index/worktree state would be lost by moving HEAD to
     * [targetTree] for a fast-forward. A local state that already equals the
     * target (including a matching staged deletion) is not a loss.
     */
    private fun fastForwardLocalLosses(
        touched: Set<PathKey>,
        targetTree: ObjectId
    ): List<String> {
        val target = TreeFlattener(objects).flatten(targetTree).associateBy { it.path }
        val index = repository.indexFile.read().entries
            .filter { it.stage == 0 }
            .associateBy { it.path }
        val check = IndexWorktreeCheck(repository)
        val result = ArrayList<String>()
        for (entry in StatusService(repository).compute(UntrackedFilesMode.NO).changed) {
            if (PathKey(entry.pathBytes) !in touched) continue
            val path = entry.path
            val targetItem = target[path]
            val indexEntry = index[path]
            if (targetItem == null) {
                if (indexEntry == null) {
                    if (!workTree.exists(path)) continue
                    if (ignoreRules.isIgnored(path, isDirectory = false)) continue
                    result.add(path)
                } else if (entry.indexStatus == ' ' && entry.workTreeStatus == 'D') {
                    // An unstaged deletion already produces the target state;
                    // the merge only needs to drop the index entry.
                    continue
                } else {
                    result.add(path)
                }
                continue
            }
            if (indexEntry != null &&
                indexEntry.mode == targetItem.mode &&
                indexEntry.objectId == targetItem.id &&
                check.matches(indexEntry)
            ) {
                continue
            }
            result.add(path)
        }
        return result
    }

    /** Flags entries whose worktree content differs from the index. */
    private fun flaggedLocalChanges(touched: Set<PathKey>): List<String> {
        val index = repository.indexFile.read()
        val relevant = index.entries.filter { entry ->
            entry.stage == 0 &&
                (entry.skipWorktree || entry.assumeValid) &&
                PathKey(entry.pathBytes) in touched
        }
        if (relevant.isEmpty()) return emptyList()
        val check = IndexWorktreeCheck(repository)
        return relevant.filter { !check.matches(it) }.map { it.path }
    }

    private enum class FastForwardPolicy {
        ALLOW,
        NEVER,
        ONLY
    }

    /** Reads `merge.ff`; an absent or non-false/only value means fast-forward. */
    private fun configuredFastForwardPolicy(): FastForwardPolicy {
        val raw = repository.config.getString("merge", key = "ff") ?: return FastForwardPolicy.ALLOW
        if (raw.trim().equals("only", ignoreCase = true)) return FastForwardPolicy.ONLY
        val enabled = try {
            repository.config.getBoolean("merge", null, "ff")
        } catch (_: IllegalArgumentException) {
            // Git treats an unparseable merge.ff value as true.
            true
        }
        return if (enabled == false) FastForwardPolicy.NEVER else FastForwardPolicy.ALLOW
    }

    /** Paths whose tree entry differs between two trees. */
    private fun changedPaths(oldTree: ObjectId, newTree: ObjectId): Set<PathKey> =
        changedPaths(flatten(oldTree), flatten(newTree))

    /** Paths whose entry differs between two flattened trees. */
    private fun changedPaths(
        first: Map<PathKey, TreeItem>,
        second: Map<PathKey, TreeItem>
    ): Set<PathKey> {
        val result = LinkedHashSet<PathKey>()
        for (key in unionKeys(first, second)) {
            if (!same(first[key], second[key])) result.add(key)
        }
        return result
    }

    /**
     * Detects renames on both sides and rewrites the merge inputs so that a
     * renamed path is merged at its destination.
     *
     * The transformation is only safe for unambiguous shapes:
     * - a rename on one side plus modify/unchanged on the other,
     * - both sides renaming the same source to the same destination.
     *
     * Everything else (rename/rename to different paths, two sources renamed to
     * one destination, rename/delete, rename/add) is refused before any merge
     * result is applied. Git would leave conflict stages; refusing is the
     * conservative choice because kGit does not record rename conflicts.
     */
    private fun planRenames(
        baseItems: Map<PathKey, TreeItem>,
        ourItems: Map<PathKey, TreeItem>,
        theirItems: Map<PathKey, TreeItem>,
        theirsLabel: String
    ): RenamePlan {
        val ourRenames = detectRenames(baseItems, ourItems)
        val theirRenames = detectRenames(baseItems, theirItems)
        if (ourRenames.isEmpty() && theirRenames.isEmpty()) {
            return RenamePlan(baseItems, ourItems, theirItems, emptySet())
        }

        val theirBySource = theirRenames.associateBy { it.source }
        val ourByDestination = ourRenames.associateBy { it.destination }
        val theirByDestination = theirRenames.associateBy { it.destination }
        val destinations = LinkedHashMap<PathKey, RenameDestination>()
        val deletedSources = LinkedHashSet<PathKey>()
        val handledTheirSources = HashSet<PathKey>()

        fun addDestination(
            key: PathKey,
            base: TreeItem,
            ours: TreeItem,
            theirs: TreeItem
        ) {
            val previous = destinations[key]
            if (previous != null) {
                refuseRename(
                    "multiple merge inputs would produce the same path '${key.path}'"
                )
            }
            destinations[key] = RenameDestination(
                repath(base, key),
                repath(ours, key),
                repath(theirs, key)
            )
        }

        for (rename in ourRenames.sortedWith(compareBy(PATH_ORDER) { it.source })) {
            val source = rename.source
            val destination = rename.destination
            val theirSameSource = theirBySource[source]
            if (theirSameSource != null) {
                if (theirSameSource.destination != destination) {
                    refuseRename(
                        "rename/rename conflict: '${source.path}' was renamed to " +
                            "'${destination.path}' in HEAD and to " +
                            "'${theirSameSource.destination.path}' in $theirsLabel"
                    )
                }
                handledTheirSources.add(source)
                addDestination(
                    destination,
                    baseItems.getValue(source),
                    ourItems.getValue(destination),
                    theirItems.getValue(destination)
                )
                deletedSources.add(source)
                continue
            }
            if (theirItems[source] == null) {
                refuseRename(
                    "rename/delete conflict: '${source.path}' was renamed to " +
                        "'${destination.path}' in HEAD but deleted in $theirsLabel"
                )
            }
            val theirDestinationRename = theirByDestination[destination]
            if (theirDestinationRename != null && theirDestinationRename.source != source) {
                refuseRename(
                    "rename/rename conflict: '${source.path}' in HEAD and " +
                        "'${theirDestinationRename.source.path}' in $theirsLabel " +
                        "were both renamed to '${destination.path}'"
                )
            }
            if (theirItems[destination] != null) {
                refuseRename(
                    "rename/add conflict: '${source.path}' was renamed to " +
                        "'${destination.path}' in HEAD but $theirsLabel has a " +
                        "different file at '${destination.path}'"
                )
            }
            addDestination(
                destination,
                baseItems.getValue(source),
                ourItems.getValue(destination),
                theirItems.getValue(source)
            )
            deletedSources.add(source)
        }

        for (rename in theirRenames.sortedWith(compareBy(PATH_ORDER) { it.source })) {
            if (rename.source in handledTheirSources) continue
            val source = rename.source
            val destination = rename.destination
            if (ourItems[source] == null) {
                refuseRename(
                    "rename/delete conflict: '${source.path}' was deleted in HEAD " +
                        "but renamed to '${destination.path}' in $theirsLabel"
                )
            }
            val ourDestinationRename = ourByDestination[destination]
            if (ourDestinationRename != null && ourDestinationRename.source != source) {
                refuseRename(
                    "rename/rename conflict: '${ourDestinationRename.source.path}' in " +
                        "HEAD and '${source.path}' in $theirsLabel were both renamed " +
                        "to '${destination.path}'"
                )
            }
            if (ourItems[destination] != null) {
                refuseRename(
                    "rename/add conflict: '${source.path}' was renamed to " +
                        "'${destination.path}' in $theirsLabel but HEAD has a " +
                        "different file at '${destination.path}'"
                )
            }
            addDestination(
                destination,
                baseItems.getValue(source),
                ourItems.getValue(source),
                theirItems.getValue(destination)
            )
            deletedSources.add(source)
        }

        val base = LinkedHashMap(baseItems)
        val ours = LinkedHashMap(ourItems)
        val theirs = LinkedHashMap(theirItems)
        for (source in deletedSources) {
            base.remove(source)
            ours.remove(source)
            theirs.remove(source)
        }
        for ((destination, entries) in destinations) {
            base[destination] = entries.base
            ours[destination] = entries.ours
            theirs[destination] = entries.theirs
        }
        return RenamePlan(base, ours, theirs, deletedSources)
    }

    /**
     * Finds exact-content renames, then falls back to line/byte similarity for
     * text files. Additions that exist only on this side and deletions from the
     * base are paired greedily, matching Git's 50% rename threshold closely
     * enough for merge safety.
     */
    private fun detectRenames(
        base: Map<PathKey, TreeItem>,
        side: Map<PathKey, TreeItem>
    ): List<Rename> {
        val deleted = base.keys.filter { it !in side }.sortedWith(PATH_ORDER)
        if (deleted.isEmpty()) return emptyList()
        val added = side.keys.filter { it !in base }.sortedWith(PATH_ORDER)
        if (added.isEmpty()) return emptyList()

        val additionsByKey = LinkedHashMap<RenameKey, MutableList<PathKey>>()
        for (destination in added) {
            val item = side.getValue(destination)
            additionsByKey.getOrPut(RenameKey(item.id, kind(item.mode))) { ArrayList() }
                .add(destination)
        }

        val result = ArrayList<Rename>()
        val usedDestinations = HashSet<PathKey>()
        val unmatchedSources = ArrayList<PathKey>()
        for (source in deleted) {
            val sourceItem = base.getValue(source)
            if (sourceItem.mode.isGitlink) {
                unmatchedSources.add(source)
                continue
            }
            val candidates = additionsByKey[RenameKey(sourceItem.id, kind(sourceItem.mode))]
            val destination = candidates?.firstOrNull { it !in usedDestinations }
            if (destination == null) {
                unmatchedSources.add(source)
            } else {
                usedDestinations.add(destination)
                result.add(
                    Rename(source, destination)
                )
            }
        }

        val remaining = added.filter { it !in usedDestinations }
        if (unmatchedSources.isNotEmpty() && remaining.isNotEmpty()) {
            val candidates = ArrayList<SimilarityCandidate>()
            val destinationData = HashMap<PathKey, ByteArray>()
            for (source in unmatchedSources) {
                val sourceItem = base.getValue(source)
                if (kind(sourceItem.mode) != KIND_REGULAR) continue
                val sourceData = readBlob(sourceItem.id)
                if (containsNul(sourceData)) continue
                for (destination in remaining) {
                    val destinationItem = side.getValue(destination)
                    if (kind(destinationItem.mode) != KIND_REGULAR) continue
                    val data = destinationData.getOrPut(destination) {
                        readBlob(destinationItem.id)
                    }
                    if (containsNul(data)) continue
                    val score = similarityScore(sourceData, data)
                    if (score >= RENAME_SIMILARITY_PERCENT) {
                        candidates.add(SimilarityCandidate(source, destination, score))
                    }
                }
            }
            candidates.sortWith(
                compareByDescending<SimilarityCandidate> { it.score }
                    .thenComparator { left, right -> PATH_ORDER.compare(left.source, right.source) }
                    .thenComparator { left, right ->
                        PATH_ORDER.compare(left.destination, right.destination)
                    }
            )
            val usedSources = HashSet<PathKey>()
            for (candidate in candidates) {
                if (candidate.source in usedSources || candidate.destination in usedDestinations) {
                    continue
                }
                usedSources.add(candidate.source)
                usedDestinations.add(candidate.destination)
                result.add(
                    Rename(
                        candidate.source,
                        candidate.destination
                    )
                )
            }
        }
        return result
    }

    /** Copies a tree entry to the path that the merge result will use. */
    private fun repath(item: TreeItem, key: PathKey): TreeItem =
        TreeItem(key.path, item.mode, item.id, key.bytes)

    private fun refuseRename(detail: String): Nothing = throw MergeRefusedException(
        "fatal: $detail\n" +
            "kGit refuses to continue because applying this rename combination " +
            "could silently overwrite, duplicate or lose files."
    )

    /**
     * Byte-level similarity with line granularity. Common prefix/suffix bytes are
     * also counted, so small edits inside one long line still cross Git's 50%
     * threshold.
     */
    private fun similarityScore(old: ByteArray, new: ByteArray): Int {
        if (old.isEmpty() || new.isEmpty()) {
            return if (old.isEmpty() && new.isEmpty()) 100 else 0
        }
        val oldLines = lineCounts(old)
        val newLines = lineCounts(new)
        var common = 0L
        for ((line, count) in oldLines) {
            val other = newLines[line] ?: continue
            common += line.bytes.size.toLong() * minOf(count, other)
        }
        var prefix = 0
        while (prefix < old.size && prefix < new.size && old[prefix] == new[prefix]) {
            prefix++
        }
        var suffix = 0
        while (suffix < old.size - prefix && suffix < new.size - prefix &&
            old[old.size - 1 - suffix] == new[new.size - 1 - suffix]
        ) {
            suffix++
        }
        common = maxOf(common, (prefix + suffix).toLong())
        val maxSize = maxOf(old.size, new.size).toLong()
        return ((common * 100) / maxSize).toInt().coerceAtMost(100)
    }

    private fun lineCounts(data: ByteArray): Map<LineKey, Int> {
        val result = HashMap<LineKey, Int>()
        var start = 0
        while (start < data.size) {
            var end = start
            while (end < data.size && data[end] != '\n'.code.toByte()) end++
            if (end < data.size) end++
            val key = LineKey(data.copyOfRange(start, end))
            result[key] = (result[key] ?: 0) + 1
            start = end
        }
        return result
    }

    private fun containsNul(data: ByteArray): Boolean {
        val limit = minOf(data.size, 8000)
        for (index in 0 until limit) {
            if (data[index] == 0.toByte()) return true
        }
        return false
    }

    private class Rename(
        val source: PathKey,
        val destination: PathKey
    )

    private class RenamePlan(
        val base: Map<PathKey, TreeItem>,
        val ours: Map<PathKey, TreeItem>,
        val theirs: Map<PathKey, TreeItem>,
        val deletedSources: Set<PathKey>
    )

    private class RenameDestination(
        val base: TreeItem,
        val ours: TreeItem,
        val theirs: TreeItem
    )

    private class SimilarityCandidate(
        val source: PathKey,
        val destination: PathKey,
        val score: Int
    )

    private data class RenameKey(val id: ObjectId, val kind: Int)

    private class LineKey(bytes: ByteArray) {
        val bytes: ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean =
            other is LineKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    private fun classify(
        key: PathKey,
        base: TreeItem?,
        ours: TreeItem?,
        theirs: TreeItem?,
        theirsLabel: String,
        mergeOptions: MergeOptions,
        autoMerging: MutableList<String>
    ): Outcome {
        if (same(ours, theirs)) return cleanOrDelete(ours)
        if (same(base, ours)) return cleanOrDelete(theirs)
        if (same(base, theirs)) return cleanOrDelete(ours)
        if (ours == null && theirs == null) return Outcome.Delete
        if (ours == null) {
            return conflict(
                key,
                MergeConflictType.DELETE_MODIFY,
                base,
                null,
                theirs,
                WorktreeAction.Write(theirs!!)
            )
        }
        if (theirs == null) {
            return conflict(
                key,
                MergeConflictType.MODIFY_DELETE,
                base,
                ours,
                null,
                WorktreeAction.Keep
            )
        }
        if (base == null) {
            return bothAdded(key, ours, theirs, theirsLabel, mergeOptions, autoMerging)
        }

        val baseKind = kind(base.mode)
        val ourKind = kind(ours.mode)
        val theirKind = kind(theirs.mode)
        if (ourKind != baseKind || theirKind != baseKind) {
            if (ourKind == theirKind) {
                return when (ourKind) {
                    KIND_REGULAR -> {
                        if (baseKind == KIND_GITLINK) {
                            // A gitlink's id points at a commit, not at blob
                            // content, so there is no text base to merge.
                            conflict(
                                key,
                                MergeConflictType.TYPE,
                                base,
                                ours,
                                theirs,
                                WorktreeAction.Keep
                            )
                        } else {
                            mergeRegular(
                                key,
                                base,
                                ours,
                                theirs,
                                theirsLabel,
                                mergeOptions,
                                autoMerging
                            )
                        }
                    }
                    KIND_SYMLINK -> conflict(
                        key,
                        MergeConflictType.SYMLINK,
                        base,
                        ours,
                        theirs,
                        WorktreeAction.Keep
                    )
                    else -> conflict(
                        key,
                        MergeConflictType.TYPE,
                        base,
                        ours,
                        theirs,
                        WorktreeAction.Keep
                    )
                }
            }
            return conflict(
                key,
                MergeConflictType.TYPE,
                base,
                ours,
                theirs,
                WorktreeAction.Keep
            )
        }

        return when (baseKind) {
            KIND_REGULAR -> mergeRegular(
                key,
                base,
                ours,
                theirs,
                theirsLabel,
                mergeOptions,
                autoMerging
            )
            KIND_SYMLINK -> conflict(
                key,
                MergeConflictType.SYMLINK,
                base,
                ours,
                theirs,
                WorktreeAction.Keep
            )
            else -> conflict(
                key,
                MergeConflictType.TYPE,
                base,
                ours,
                theirs,
                WorktreeAction.Keep
            )
        }
    }

    private fun bothAdded(
        key: PathKey,
        ours: TreeItem,
        theirs: TreeItem,
        theirsLabel: String,
        mergeOptions: MergeOptions,
        autoMerging: MutableList<String>
    ): Outcome {
        if (kind(ours.mode) == KIND_REGULAR && kind(theirs.mode) == KIND_REGULAR) {
            return mergeRegular(
                key,
                base = null,
                ours = ours,
                theirs = theirs,
                theirsLabel = theirsLabel,
                mergeOptions = mergeOptions,
                autoMerging = autoMerging,
                conflictType = MergeConflictType.ADD_ADD
            )
        }
        return conflict(
            key,
            MergeConflictType.ADD_ADD,
            base = null,
            ours = ours,
            theirs = theirs,
            WorktreeAction.Keep
        )
    }

    private fun mergeRegular(
        key: PathKey,
        base: TreeItem?,
        ours: TreeItem,
        theirs: TreeItem,
        theirsLabel: String,
        mergeOptions: MergeOptions,
        autoMerging: MutableList<String>,
        conflictType: MergeConflictType = MergeConflictType.CONTENT
    ): Outcome {
        val path = key.path
        val mergedMode = mergeModes(base?.mode, ours.mode, theirs.mode)
        if (mergedMode == null) {
            return conflict(
                key,
                MergeConflictType.MODE,
                base,
                ours,
                theirs,
                WorktreeAction.Keep
            )
        }
        val baseData = base?.let { readBlob(it.id) } ?: ByteArray(0)
        val ourData = readBlob(ours.id)
        val theirData = readBlob(theirs.id)
        autoMerging.add(path)
        val attributesForceBinary = attributes.isMergeDisabled(path)
        val result: FileMergeResult? = if (attributesForceBinary) {
            null
        } else {
            contentMerge.merge(
                baseData,
                ourData,
                theirData,
                oursLabel = "HEAD",
                theirsLabel = theirsLabel,
                // `git merge` (tree merges included) applies the same conflict
                // simplification as merge-file.
                mergeFileStyle = true,
                conflictStyle = mergeOptions.conflictStyle,
                baseLabel = mergeOptions.baseLabel
            )
        }
        if (result == null || result.binary) {
            val type = when {
                conflictType == MergeConflictType.ADD_ADD -> MergeConflictType.ADD_ADD
                attributesForceBinary -> conflictType
                else -> MergeConflictType.BINARY
            }
            return conflict(
                key,
                type,
                base,
                ours,
                theirs,
                WorktreeAction.Keep,
                binary = true
            )
        }
        if (result.conflicts) {
            return conflict(
                key,
                conflictType,
                base,
                ours,
                theirs,
                WorktreeAction.Markers(
                    result.merged,
                    if (ours.mode.isExecutableFile) FileMode.EXECUTABLE_FILE else FileMode.REGULAR_FILE
                )
            )
        }
        val mergedId = objects.insert(ObjectType.BLOB, result.merged)
        return Outcome.Clean(
            TreeItem(
                path = ours.path,
                mode = mergedMode,
                id = mergedId,
                pathBytes = ours.pathBytes
            )
        )
    }

    private fun mergeModes(
        base: FileMode?,
        ours: FileMode,
        theirs: FileMode
    ): FileMode? = when {
        ours == theirs -> ours
        base != null && ours == base -> theirs
        base != null && theirs == base -> ours
        else -> null
    }

    private fun cleanOrDelete(item: TreeItem?): Outcome =
        if (item == null) Outcome.Delete else Outcome.Clean(item)

    private fun conflict(
        key: PathKey,
        type: MergeConflictType,
        base: TreeItem?,
        ours: TreeItem?,
        theirs: TreeItem?,
        action: WorktreeAction,
        binary: Boolean = false
    ): Outcome.Conflict = Outcome.Conflict(
        conflict = MergeConflict(key.path, key.bytes, type, binary),
        base = base,
        ours = ours,
        theirs = theirs,
        action = action
    )

    private fun checkPathConflicts(outcomes: Map<PathKey, Outcome>) {
        val resultPaths = outcomes.entries
            .filter { it.value !is Outcome.Delete }
            .map { it.key }
        val present = resultPaths.toHashSet()
        for (path in resultPaths) {
            var slash = path.bytes.indexOf('/'.code.toByte())
            while (slash >= 0) {
                val prefix = PathKey(path.bytes.copyOfRange(0, slash))
                if (prefix in present) {
                    throw MergePathConflictException(
                        "file/directory conflict between '${prefix.path}' and " +
                            "'${path.path}' is not supported"
                    )
                }
                slash = indexOfByte(path.bytes, '/'.code.toByte(), slash + 1)
            }
        }
    }

    private fun indexOfByte(bytes: ByteArray, value: Byte, from: Int): Int {
        var index = from
        while (index < bytes.size) {
            if (bytes[index] == value) return index
            index++
        }
        return -1
    }

    /**
     * Builds the working-tree result tree that Git keeps in `AUTO_MERGE` while
     * conflicts are unresolved. Conflicted paths are recorded with the same
     * marker (or binary/deleted-side) content that was just written to disk,
     * so the tree matches the working tree exactly.
     */
    private fun autoMergeTree(
        outcomes: Map<PathKey, Outcome>,
        currentIndex: DirCache
    ): ObjectId {
        val entries = ArrayList<DirCacheEntry>()
        for (entry in currentIndex.entries) {
            if (entry.stage == 0 && PathKey(entry.pathBytes) !in outcomes) {
                entries.add(entry)
            }
        }
        for ((key, outcome) in outcomes) {
            when (outcome) {
                is Outcome.Clean -> entries.add(stageZeroEntry(outcome.item))
                is Outcome.Delete -> Unit
                is Outcome.Conflict -> {
                    val item = when (val action = outcome.action) {
                        is WorktreeAction.Markers -> TreeItem(
                            path = key.path,
                            mode = action.mode,
                            id = objects.insert(ObjectType.BLOB, action.data),
                            pathBytes = key.bytes
                        )
                        is WorktreeAction.Write -> action.item
                        is WorktreeAction.Keep -> outcome.ours
                    }
                    if (item != null) entries.add(stageZeroEntry(item))
                }
            }
        }
        return TreeBuilder(objects).writeTree(DirCache(entries, currentIndex.version))
    }

    private fun preflightWrites(
        outcomes: Map<PathKey, Outcome>,
        ourItems: Map<PathKey, TreeItem>
    ) {
        val deletedPaths = outcomes.entries
            .filter { (key, outcome) -> outcome is Outcome.Delete && ourItems[key] != null }
            .mapTo(HashSet()) { it.key.path }
        val writes = LinkedHashSet<String>()
        for ((key, outcome) in outcomes) {
            when (outcome) {
                is Outcome.Clean -> {
                    if (!same(outcome.item, ourItems[PathKey(outcome.item.pathBytes)]) &&
                        !outcome.item.mode.isGitlink
                    ) {
                        writes.add(outcome.item.path)
                    }
                }
                is Outcome.Conflict -> when (outcome.action) {
                    is WorktreeAction.Keep -> Unit
                    is WorktreeAction.Markers -> writes.add(key.path)
                    is WorktreeAction.Write -> writes.add(key.path)
                }
                is Outcome.Delete -> Unit
            }
        }

        for (path in writes.sortedWith(PATH_ORDER_STRINGS)) {
            val tracked = ourItems.containsKey(PathKey(path.encodeToByteArray()))
            if (workTree.exists(path)) {
                if (workTree.isDirectory(path)) {
                    // Replacing a directory with a file is safe when the
                    // directory only contains tracked files that this merge is
                    // about to delete. Untracked content must never be lost.
                    if (containsUntrackedFiles(path, ourItems)) {
                        throw MergeRefusedException(
                            "error: The following untracked working tree directory would be " +
                                "overwritten by merge:\n\t$path\n" +
                                "Please move or remove it before you merge.\nAborting"
                        )
                    }
                } else if (!tracked) {
                    throw MergeRefusedException(
                        "error: The following untracked working tree file would be " +
                            "overwritten by merge:\n\t$path\n" +
                            "Please move or remove it before you merge.\nAborting"
                    )
                }
            }
            var slash = path.indexOf('/')
            while (slash >= 0) {
                val ancestor = path.substring(0, slash)
                if (ancestor !in deletedPaths &&
                    workTree.exists(ancestor) &&
                    !workTree.isDirectory(ancestor)
                ) {
                    throw MergeRefusedException(
                        "error: '$ancestor' is in the way of '$path'\nAborting"
                    )
                }
                slash = path.indexOf('/', slash + 1)
            }
        }
    }

    /**
     * Removes empty directories (including empty untracked subdirectories) that
     * would block writing a file at [path]. Files are never removed here.
     */
    private fun prepareWritePath(path: String) {
        if (!workTree.isDirectory(path)) return
        removeEmptyDirectories(path)
    }

    private fun removeEmptyDirectories(path: String) {
        for (info in workTree.list(path)) {
            if (info.isDirectory) removeEmptyDirectories("$path/${info.name}")
        }
        if (workTree.isDirectory(path) && workTree.list(path).isEmpty()) {
            workTree.delete(path)
        }
    }

    private fun containsUntrackedFiles(
        directory: String,
        ourItems: Map<PathKey, TreeItem>
    ): Boolean {
        for (info in workTree.list(directory)) {
            val child = "$directory/${info.name}"
            if (info.isDirectory) {
                if (containsUntrackedFiles(child, ourItems)) return true
            } else if (!ourItems.containsKey(PathKey(child.encodeToByteArray()))) {
                return true
            }
        }
        return false
    }

    /**
     * Computes the conflict worktree/index mutation and pre-reads every blob
     * that will be written. Nothing is mutated here.
     */
    private fun prepareConflictPlan(
        outcomes: Map<PathKey, Outcome>,
        ourItems: Map<PathKey, TreeItem>
    ): ConflictPlan {
        val affected = HashSet<PathKey>()
        for ((key, outcome) in outcomes) {
            when (outcome) {
                is Outcome.Clean -> {
                    if (!same(outcome.item, ourItems[key])) affected.add(key)
                }
                is Outcome.Delete -> {
                    if (ourItems[key] != null) affected.add(key)
                }
                is Outcome.Conflict -> affected.add(key)
            }
        }
        WorktreePathValidator.validate(
            affected.map { it.bytes },
            "merge result",
            repository.isWindows
        )

        val deletions = outcomes.entries
            .filter { (key, outcome) -> key in affected && outcome is Outcome.Delete }
            .map { it.key }
            .sortedWith(PATH_ORDER.reversed())

        val works = LinkedHashMap<PathKey, ConflictWork>()
        val stageZeroItems = LinkedHashMap<PathKey, TreeItem>()
        val conflictEntries = ArrayList<DirCacheEntry>()
        val orderedOutcomes = outcomes.entries.sortedWith(compareBy(PATH_ORDER) { it.key })
        for ((key, outcome) in orderedOutcomes) {
            if (key !in affected) continue
            when (outcome) {
                is Outcome.Clean -> {
                    val item = outcome.item
                    if (item.mode.isGitlink) {
                        stageZeroItems[key] = item
                    } else {
                        works[key] = ConflictWork(item.path, item.mode, readBlob(item.id))
                        stageZeroItems[key] = item
                    }
                }
                is Outcome.Delete -> Unit
                is Outcome.Conflict -> {
                    when (val action = outcome.action) {
                        is WorktreeAction.Markers ->
                            works[key] = ConflictWork(key.path, action.mode, action.data)
                        is WorktreeAction.Write -> if (!action.item.mode.isGitlink) {
                            works[key] = ConflictWork(
                                action.item.path,
                                action.item.mode,
                                readBlob(action.item.id)
                            )
                        }
                        is WorktreeAction.Keep -> Unit
                    }
                    addStage(conflictEntries, outcome.base, 1)
                    addStage(conflictEntries, outcome.ours, 2)
                    addStage(conflictEntries, outcome.theirs, 3)
                }
            }
        }

        val mutationRoots = LinkedHashSet<String>()
        mutationRoots.addAll(deletions.map { it.path })
        for (work in works.values) {
            mutationRoots.add(work.path)
            var slash = work.path.indexOf('/')
            while (slash >= 0) {
                val ancestor = work.path.substring(0, slash)
                if (workTree.exists(ancestor) && !workTree.isDirectory(ancestor)) {
                    mutationRoots.add(ancestor)
                }
                slash = work.path.indexOf('/', slash + 1)
            }
        }

        return ConflictPlan(
            affected = affected,
            deletions = deletions,
            works = works,
            stageZeroItems = stageZeroItems,
            conflictEntries = conflictEntries,
            mutationRoots = mutationRoots
        )
    }

    /**
     * Applies a preflighted conflict plan and returns the new index. The caller
     * publishes this index only after every worktree write has succeeded.
     */
    private fun applyConflictPlan(plan: ConflictPlan, currentIndex: DirCache): DirCache {
        for (key in plan.deletions) {
            WorktreeFiles.deletePath(workTree, key.path)
        }

        val stageZero = LinkedHashMap<PathKey, DirCacheEntry>()
        val orderedWorks = plan.works.entries.sortedWith(compareBy(PATH_ORDER) { it.key })
        for ((key, work) in orderedWorks) {
            prepareWritePath(work.path)
            WorktreeFiles.writeFile(workTree, work.path, work.mode, work.data, attributes)
            val item = plan.stageZeroItems[key]
            if (item != null && !item.mode.isGitlink) {
                stageZero[key] = WorktreeFiles.indexEntry(
                    item,
                    workTree.lastModified(work.path),
                    workTree.size(work.path)
                )
            }
        }
        for ((key, item) in plan.stageZeroItems) {
            if (item.mode.isGitlink) {
                stageZero[key] = DirCacheEntry(
                    pathBytes = item.pathBytes,
                    objectId = item.id,
                    mode = item.mode
                )
            }
        }

        val entries = ArrayList<DirCacheEntry>()
        for (entry in currentIndex.entries) {
            if (entry.stage == 0 && PathKey(entry.pathBytes) !in plan.affected) {
                entries.add(entry)
            }
        }
        // Keep the index in path/stage order after adding conflict stages.
        entries.addAll(stageZero.values)
        entries.addAll(plan.conflictEntries)
        return DirCache(entries, currentIndex.version, currentIndex.extensions)
    }

    private fun addStage(entries: MutableList<DirCacheEntry>, item: TreeItem?, stage: Int) {
        if (item == null) return
        entries.add(
            DirCacheEntry(
                pathBytes = item.pathBytes,
                objectId = item.id,
                mode = item.mode,
                stage = stage
            )
        )
    }

    private fun stageZeroEntry(item: TreeItem): DirCacheEntry = DirCacheEntry(
        pathBytes = item.pathBytes,
        objectId = item.id,
        mode = item.mode
    )

    private fun flatten(tree: ObjectId): Map<PathKey, TreeItem> {
        val items = TreeFlattener(objects).flatten(tree)
        WorktreePathValidator.validate(
            items.map { it.pathBytes },
            "merge input tree",
            repository.isWindows
        )
        val result = LinkedHashMap<PathKey, TreeItem>()
        for (item in items) {
            result[PathKey(item.pathBytes)] = item
        }
        return result
    }

    private fun unionKeys(
        left: Map<PathKey, *>,
        right: Map<PathKey, *>
    ): Set<PathKey> {
        val result = LinkedHashSet<PathKey>()
        result.addAll(left.keys)
        result.addAll(right.keys)
        return result
    }

    private fun readCommit(id: ObjectId): Commit {
        val raw = objects.readRaw(id)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalArgumentException(
                "object ${id.name()} is a ${raw.type.label}, not a commit"
            )
        }
        return Commit.parse(raw.data)
    }

    private fun readBlob(id: ObjectId): ByteArray {
        val raw = objects.readRaw(id)
        if (raw.type != ObjectType.BLOB) {
            throw IllegalStateException(
                "object ${id.name()} is a ${raw.type.label}, not a blob"
            )
        }
        return raw.data
    }

    private fun normalizeMergeMessage(
        message: String?,
        target: ObjectId,
        targetArg: String?,
        intoName: String?
    ): ByteArray {
        val text = when {
            message == null -> defaultMergeMessage(targetArg, target, intoName)
            // An explicit blank message is preserved as an empty message; the
            // commit path refuses it instead of silently substituting default.
            message.isBlank() -> ""
            else -> {
                val trimmed = message.trimEnd('\r', '\n')
                // The CLI historically supplies its own default text. When the
                // caller did not override it, replace that exact legacy text
                // with the full Git-compatible message (tag body, remote name).
                val legacy = targetArg?.let { legacyDefaultMessage(it) }
                if (legacy != null && trimmed == legacy) {
                    defaultMergeMessage(targetArg, target, intoName)
                } else {
                    trimmed
                }
            }
        }
        return (text + "\n").encodeToByteArray()
    }

    /**
     * Builds Git's `fmt-merge-msg` default. Annotated tags contribute their
     * message body, remote-tracking refs are named as such; a bare object id
     * still falls back to `Merge commit '<abbrev>'`.
     *
     * Unless the destination branch is `main`, `master`, or matches
     * `merge.suppressDest`, the title ends with ` into <branch>`, exactly like
     * `git fmt-merge-msg`.
     */
    private fun defaultMergeMessage(
        targetArg: String?,
        target: ObjectId,
        intoName: String?
    ): String {
        val destination = mergeDestination(intoName)
        val spec = targetArg
        if (spec != null) {
            val refName = resolveRefName(spec)
            if (refName != null) {
                when {
                    refName.startsWith("refs/heads/") -> {
                        val name = refDisplayName(spec, refName, "refs/heads/")
                        return "Merge branch '$name'$destination"
                    }
                    refName.startsWith("refs/remotes/") -> {
                        val name = refDisplayName(spec, refName, "refs/remotes/")
                        return "Merge remote-tracking branch '$name'$destination"
                    }
                    refName.startsWith("refs/tags/") -> {
                        val name = refDisplayName(spec, refName, "refs/tags/")
                        val tagMessage = annotatedTagMessage(refName)
                        return if (tagMessage.isEmpty()) {
                            "Merge tag '$name'$destination"
                        } else {
                            "Merge tag '$name'$destination\n\n$tagMessage"
                        }
                    }
                }
            }
        }
        return "Merge commit '${spec ?: abbreviate(target)}'$destination"
    }

    /**
     * The ` into <name>` suffix for the default merge title, or an empty
     * string when [mergeDestination] is the traditional mainline branch.
     */
    private fun mergeDestination(intoName: String?): String {
        val branch = intoName ?: repository.headBranchName() ?: "HEAD"
        if (branch.isEmpty()) return ""
        val patterns = suppressDestPatterns()
        if (patterns.any { WildMatch.matches(it, branch) }) return ""
        return " into $branch"
    }

    /**
     * `merge.suppressDest` replaces Git's built-in `main`/`master` defaults
     * when present, including an explicitly empty value.
     */
    private fun suppressDestPatterns(): List<String> {
        val configured = repository.config.getString("merge", key = "suppressDest")
            ?: return listOf("master", "main")
        return configured
            .split(' ', '\t', '\n', '\r')
            .filter { it.isNotEmpty() }
    }

    /** The default text older kGit versions wrote for [spec]. */
    private fun legacyDefaultMessage(spec: String): String {
        val refName = resolveRefName(spec)
        if (refName != null) {
            if (refName.startsWith("refs/heads/")) {
                return "Merge branch '${refDisplayName(spec, refName, "refs/heads/")}'"
            }
            if (refName.startsWith("refs/tags/")) {
                return "Merge tag '${refDisplayName(spec, refName, "refs/tags/")}'"
            }
        }
        return "Merge commit '$spec'"
    }

    private fun resolveRefName(spec: String): String? =
        try {
            parser.resolveRefName(spec)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun refDisplayName(spec: String, refName: String, prefix: String): String =
        if (spec.startsWith(prefix)) spec else refName.removePrefix(prefix)

    /**
     * Returns the normalized body of the annotated tag at [refName], or an
     * empty string for lightweight tags and empty messages. Git's commit
     * cleanup collapses trailing blank lines, so only the final newline is
     * supplied by the caller.
     */
    private fun annotatedTagMessage(refName: String): String {
        val tagId = repository.refDatabase.resolve(refName) ?: return ""
        val raw = try {
            objects.readRaw(tagId)
        } catch (_: Throwable) {
            return ""
        }
        if (raw.type != ObjectType.TAG) return ""
        val message = Tag.parse(raw.data).messageBytes.decodeToString().trimEnd('\r', '\n')
        return if (message.isBlank()) "" else message
    }

    /**
     * Builds `SQUASH_MSG` in the same shape as `git log --pretty=medium`:
     * commits reachable from the target but not from HEAD, newest first,
     * including merge commits with their `Merge:` parent line.
     */
    private fun buildSquashMessage(target: ObjectId, head: ObjectId): ByteArray =
        buildSquashMessageInternal(listOf(target), head, breadthFirst = false)

    private fun buildSquashMessage(targets: List<ObjectId>, head: ObjectId): ByteArray =
        buildSquashMessageInternal(
            targets,
            head,
            breadthFirst = targets.size > 1
        )

    private fun buildSquashMessageInternal(
        targets: List<ObjectId>,
        head: ObjectId,
        breadthFirst: Boolean
    ): ByteArray {
        val excluded = HashSet<ObjectId>()
        val pendingExcluded = ArrayList<ObjectId>()
        pendingExcluded.add(head)
        while (pendingExcluded.isNotEmpty()) {
            val id = pendingExcluded.removeAt(pendingExcluded.lastIndex)
            if (!excluded.add(id)) continue
            for (parent in readCommit(id).parents) pendingExcluded.add(parent)
        }

        val commits = LinkedHashMap<ObjectId, Commit>()
        val pending = ArrayList<ObjectId>()
        pending.addAll(targets)
        while (pending.isNotEmpty()) {
            val id = if (breadthFirst) pending.removeAt(0) else pending.removeAt(pending.lastIndex)
            if (id in excluded || id in commits) continue
            val commit = readCommit(id)
            commits[id] = commit
            for (parent in commit.parents) pending.add(parent)
        }
        val ordered = commits.entries.sortedByDescending { it.value.committer.whenSeconds }

        val builder = StringBuilder("Squashed commit of the following:\n\n")
        ordered.forEachIndexed { index, (id, commit) ->
            builder.append("commit ").append(id.name()).append('\n')
            if (commit.parents.size > 1) {
                builder.append("Merge:")
                for (parent in commit.parents) {
                    builder.append(' ').append(abbreviate(parent))
                }
                builder.append('\n')
            }
            builder.append("Author: ")
                .append(commit.author.name)
                .append(" <")
                .append(commit.author.email)
                .append(">\n")
            builder.append("Date:   ")
                .append(
                    GitDate.formatDefault(
                        commit.author.whenSeconds,
                        commit.author.tzOffsetMinutes
                    )
                )
                .append("\n\n")
            val message = commit.messageBytes.decodeToString().trimEnd('\n')
            for (line in message.split('\n')) {
                builder.append("    ").append(line).append('\n')
            }
            if (index != ordered.lastIndex) builder.append('\n')
        }
        return builder.toString().encodeToByteArray()
    }

    private fun messageWithConflicts(
        message: String?,
        target: ObjectId,
        conflicts: List<MergeConflict>,
        targetArg: String?,
        intoName: String?
    ): ByteArray {
        val base = normalizeMergeMessage(message, target, targetArg, intoName)
        val text = base.decodeToString().trimEnd('\r', '\n')
        return buildString {
            append(text)
            // Git separates a non-empty message from the conflict list with a
            // blank line; an empty squash message starts directly with one.
            if (text.isEmpty()) {
                append('\n')
            } else {
                append("\n\n")
            }
            append("# Conflicts:\n")
            for (conflict in conflicts) {
                append("#\t").append(conflict.path).append('\n')
            }
        }.encodeToByteArray()
    }

    private fun abbreviate(
        id: ObjectId,
        minLength: Int = ObjectId.DEFAULT_ABBREVIATION
    ): String {
        var length = minLength
        while (length < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, length)
            if (objects.resolveAbbrev(prefix).size <= 1) return prefix
            length++
        }
        return id.name()
    }

    /** Reads `merge.conflictStyle`, validating it exactly like Git does. */
    private fun resolveConflictStyle(): ConflictStyle {
        val value = repository.config.getString("merge", key = "conflictStyle")
            ?: return ConflictStyle.MERGE
        return when (value) {
            "merge" -> ConflictStyle.MERGE
            "diff3" -> ConflictStyle.DIFF3
            "zdiff3" -> ConflictStyle.ZDIFF3
            else -> throw MergeRefusedException(
                "error: unknown style '$value' given for 'merge.conflictstyle'"
            )
        }
    }

    /** `core.abbrev` (default 7); `auto` keeps Git's usual small-repository length. */
    private fun abbreviationLength(): Int {
        val value = repository.config.getString("core", key = "abbrev")
            ?: return ObjectId.DEFAULT_ABBREVIATION
        return when (value) {
            "auto" -> ObjectId.DEFAULT_ABBREVIATION
            // Git treats these as "use the full object id".
            "no", "false", "off" -> ObjectId.HEX_CHARS
            else -> {
                val length = value.toIntOrNull() ?: throw MergeRefusedException(
                    "fatal: bad numeric config value '$value' for 'core.abbrev': invalid unit"
                )
                if (length < 4) {
                    throw MergeRefusedException("error: abbrev length out of range: $length")
                }
                length.coerceAtMost(ObjectId.HEX_CHARS)
            }
        }
    }

    private fun same(left: TreeItem?, right: TreeItem?): Boolean =
        if (left == null || right == null) {
            left == null && right == null
        } else {
            left.mode == right.mode && left.id == right.id
        }

    private fun same(left: DirCacheEntry, right: TreeItem?): Boolean =
        right != null && left.mode == right.mode && left.objectId == right.id

    private fun kind(mode: FileMode): Int = when {
        mode.isSymlink -> KIND_SYMLINK
        mode.isGitlink -> KIND_GITLINK
        else -> KIND_REGULAR
    }

    private class ConflictWork(
        val path: String,
        val mode: FileMode,
        val data: ByteArray
    )

    /** Conflict-related inputs shared by every path of one merge operation. */
    private class MergeOptions(
        val conflictStyle: ConflictStyle,
        val baseLabel: String
    )

    private class ConflictPlan(
        val affected: Set<PathKey>,
        val deletions: List<PathKey>,
        val works: Map<PathKey, ConflictWork>,
        val stageZeroItems: Map<PathKey, TreeItem>,
        val conflictEntries: List<DirCacheEntry>,
        val mutationRoots: Set<String>
    )

    private sealed class Outcome {
        class Clean(val item: TreeItem) : Outcome()
        object Delete : Outcome()
        class Conflict(
            val conflict: MergeConflict,
            val base: TreeItem?,
            val ours: TreeItem?,
            val theirs: TreeItem?,
            val action: WorktreeAction
        ) : Outcome()
    }

    private sealed class WorktreeAction {
        object Keep : WorktreeAction()
        class Markers(val data: ByteArray, val mode: FileMode) : WorktreeAction()
        class Write(val item: TreeItem) : WorktreeAction()
    }

    private class PathKey(bytes: ByteArray) {
        val bytes: ByteArray = bytes.copyOf()
        val path: String get() = bytes.decodeToString()

        override fun equals(other: Any?): Boolean =
            other is PathKey && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    private companion object {
        const val KIND_REGULAR = 0
        const val KIND_SYMLINK = 1
        const val KIND_GITLINK = 2

        /** Git's default `-M` similarity threshold, in percent. */
        const val RENAME_SIMILARITY_PERCENT = 50

        val DEFAULT_IDENT = PersonIdent("kGit", "kgit@localhost", 0, 0)

        val PATH_ORDER = Comparator<PathKey> { left, right ->
            compareUnsigned(left.bytes, right.bytes)
        }

        val PATH_ORDER_STRINGS = Comparator<String> { left, right ->
            compareUnsigned(left.encodeToByteArray(), right.encodeToByteArray())
        }

        fun compareUnsigned(left: ByteArray, right: ByteArray): Int {
            val common = minOf(left.size, right.size)
            var index = 0
            while (index < common) {
                val a = left[index].toInt() and 0xFF
                val b = right[index].toInt() and 0xFF
                if (a != b) return a - b
                index++
            }
            return left.size - right.size
        }
    }
}

/**
 * Compares a stage-0 index entry with its working-tree file, ignoring the
 * `assume-unchanged` / `skip-worktree` flags that normally suppress stat
 * checks. A missing file counts as up to date: Git treats absent
 * `skip-worktree` entries and deleted `assume-unchanged` paths the same way
 * when deciding whether a reset or merge may proceed.
 */
internal class IndexWorktreeCheck(private val repository: Repository) {
    private val workTree = repository.workTree
    private val attributes = workTree?.let {
        GitAttributes(
            it,
            repository.config,
            repository.isWindows,
            gitDir = repository.gitDir
        )
    }
    private val fileModeTrusted: Boolean =
        repository.config.getBoolean("core", null, "filemode") ?: true

    fun matches(entry: DirCacheEntry): Boolean {
        val tree = workTree ?: return true
        val path = entry.path
        if (!tree.exists(path)) return true
        if (entry.mode.isGitlink) return tree.isDirectory(path)
        if (tree.isDirectory(path)) return false
        val symbolicLink = tree.isSymbolicLink(path)
        if (entry.mode.isSymlink != symbolicLink) return false
        if (symbolicLink) {
            val target = try {
                tree.readSymbolicLinkBytes(path)
            } catch (_: Exception) {
                return false
            }
            return GitObjectCodec.hashObject(ObjectType.BLOB, target) == entry.objectId
        }
        if (!tree.isRegularFile(path)) return false
        if (fileModeTrusted && entry.mode.isExecutableFile != tree.isExecutable(path)) {
            return false
        }
        val content = try {
            tree.read(path)
        } catch (_: Exception) {
            return false
        }
        val cleaned = attributes?.clean(path, content) ?: content
        return GitObjectCodec.hashObject(ObjectType.BLOB, cleaned) == entry.objectId
    }
}
