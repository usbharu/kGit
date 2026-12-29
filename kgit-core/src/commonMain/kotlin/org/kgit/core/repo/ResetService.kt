package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.diff.DiffService
import org.kgit.core.diff.DiffStatus
import org.kgit.core.fs.FileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.revwalk.RevisionParser
import org.kgit.core.worktree.IndexBuilder
import org.kgit.core.worktree.Pathspec
import org.kgit.core.worktree.WorktreeUpdateException
import org.kgit.core.worktree.WorktreeUpdatePolicy
import org.kgit.core.worktree.WorktreeUpdater

/** Reset modes accepted by `reset --soft`, `--mixed` and `--hard`. */
enum class ResetMode {
    SOFT,
    MIXED,
    HARD;

    companion object {
        fun parse(value: String): ResetMode? = when (value.lowercase()) {
            "soft" -> SOFT
            "mixed" -> MIXED
            "hard" -> HARD
            else -> null
        }
    }
}

/** Observable result of a reset operation. */
data class ResetResult(
    val mode: ResetMode,
    val target: ObjectId,
    val previousHead: ObjectId?,
    /** Paths that differ between the new index and the working tree after mixed reset. */
    val unstaged: List<String> = emptyList(),
    val updated: Int = 0,
    val removed: Int = 0,
    val warnings: List<String> = emptyList(),
    val message: String? = null
)

/** Observable result of a pathspec reset (`reset [<tree-ish>] -- <path>`). */
data class PathResetResult(
    val target: ObjectId,
    /** Paths written to the index from the target tree. */
    val updated: Int = 0,
    /** Paths removed from the index because the target tree does not have them. */
    val removed: Int = 0,
    /** Index-to-worktree differences reported as `Unstaged changes after reset:`. */
    val unstaged: List<String> = emptyList()
)

/**
 * `reset --hard` would overwrite a `skip-worktree` or `assume-unchanged` path
 * whose working-tree content differs from the index. Git aborts before moving
 * HEAD, index or the working tree.
 */
class ResetNotUpToDateException(
    val path: String,
    val targetArg: String
) : RuntimeException("Entry '$path' not uptodate. Cannot merge.")

/**
 * Implements `reset --soft`, `--mixed` and `--hard`.
 *
 * All modes move the current branch (or detached HEAD) and append the same
 * `reset: moving to <arg>` reflog entry. Soft leaves index and working tree
 * alone; mixed rebuilds the index from the target tree; hard materialises both
 * index and working tree while preserving untracked files that do not collide.
 */
class ResetService(private val repository: Repository) {
    private val objects = repository.objectDatabase
    private val parser = RevisionParser(repository)

    /** Resolves [target] as a revision and performs the reset. */
    fun reset(
        mode: ResetMode,
        target: String = "HEAD",
        ident: PersonIdent = DEFAULT_IDENT
    ): ResetResult {
        val targetId = try {
            parser.resolveCommit(target)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException(
                "Failed to resolve '$target' as a valid ref. (${exception.message})",
                exception
            )
        }
        return reset(mode, targetId, target, ident)
    }

    /**
     * Resets only the selected index entries to [target] (`reset [<tree-ish>] -- <path>`).
     *
     * HEAD, the reflog, `ORIG_HEAD` and the working tree are left untouched.
     * Selected paths are replaced by a single stage-0 entry from the target
     * tree, or removed from the index when the target does not have them. A
     * pathspec that matches nothing is a successful no-op, matching Git.
     */
    fun resetPaths(
        target: String = "HEAD",
        pathspecs: List<String>
    ): PathResetResult {
        val targetId = try {
            parser.resolveCommit(target)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException(
                "Failed to resolve '$target' as a valid ref. (${exception.message})",
                exception
            )
        }
        val commit = parser.peelToCommit(targetId, target)
        val raw = objects.readRaw(commit)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalArgumentException("${commit.name()} is a ${raw.type.label}, not a commit")
        }
        val tree = Commit.parse(raw.data).tree
        val normalized = pathspecs.map { Pathspec.normalize(it) }.distinct()
        if (normalized.isEmpty()) {
            throw IllegalArgumentException(
                "No pathspec was given. Which paths should be reset?"
            )
        }
        val compiled = normalized.map { Pathspec.compile(it) }
        val targetItems = TreeFlattener(objects).flatten(tree).associateBy { it.path }
        var updated = 0
        var removed = 0
        repository.indexFile.update { index ->
            // A pathspec reset selects paths known to either the target tree
            // or the index: staged additions are removed, staged deletions are
            // restored, and unrelated entries (including other conflict
            // stages) are preserved byte-for-byte.
            val candidates = LinkedHashSet<String>()
            candidates.addAll(targetItems.keys)
            for (entry in index.entries) candidates.add(entry.path)
            val selected = candidates.filterTo(LinkedHashSet()) { path ->
                compiled.any { it.matches(path) }
            }
            if (selected.isEmpty()) return@update index

            // A tree cannot contain `a` and `a/b` at the same time, but the
            // index and the target may disagree about which one exists. Remove
            // every conflicting ancestor/descendant before inserting the
            // target entry, so the rebuilt index never has both.
            val selectedAncestors = HashSet<String>()
            for (path in selected) {
                var slash = path.indexOf('/')
                while (slash > 0) {
                    selectedAncestors.add(path.substring(0, slash))
                    slash = path.indexOf('/', slash + 1)
                }
            }
            fun conflictsWithSelection(path: String): Boolean {
                if (path in selected || path in selectedAncestors) return true
                var slash = path.indexOf('/')
                while (slash > 0) {
                    if (path.substring(0, slash) in selected) return true
                    slash = path.indexOf('/', slash + 1)
                }
                return false
            }

            val builder = DirCacheBuilder(index.version, index.extensions)
            val removedPaths = LinkedHashSet<String>()
            for (entry in index.entries) {
                if (conflictsWithSelection(entry.path)) {
                    if (entry.path !in targetItems) removedPaths.add(entry.path)
                } else {
                    builder.add(entry)
                }
            }
            for (path in selected) {
                val item = targetItems[path] ?: continue
                builder.add(
                    DirCacheEntry(
                        pathBytes = item.pathBytes,
                        objectId = item.id,
                        mode = item.mode
                    )
                )
                updated++
            }
            removed = removedPaths.size
            builder.build()
        }
        val unstaged = if (repository.workTree != null) {
            unstagedAfterMixedReset()
        } else {
            emptyList()
        }
        return PathResetResult(
            target = commit,
            updated = updated,
            removed = removed,
            unstaged = unstaged
        )
    }

    /** Performs the reset against an already resolved commit. */
    fun reset(
        mode: ResetMode,
        target: ObjectId,
        targetArg: String,
        ident: PersonIdent
    ): ResetResult {
        val commit = parser.peelToCommit(target, targetArg)
        val raw = objects.readRaw(commit)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalArgumentException("${commit.name()} is a ${raw.type.label}, not a commit")
        }
        val tree = Commit.parse(raw.data).tree
        if (mode == ResetMode.HARD) {
            refuseNotUpToDateFlaggedEntries(tree, targetArg)
        }
        val updater = HeadUpdater(repository)
        val headState = updater.state()
        val mergeState = MergeState(repository.gitDir)
        val warnings = ArrayList<String>()
        var updated = 0
        var removed = 0
        var unstaged = emptyList<String>()

        if (mode == ResetMode.SOFT &&
            (repository.gitDir.isFile("MERGE_HEAD") ||
                repository.indexFile.read().entries.any { it.stage != 0 })
        ) {
            throw IllegalStateException("Cannot do a soft reset in the middle of a merge.")
        }

        // Prepare the ref/HEAD lock and reflogs before touching the index or
        // working tree. A concurrent HEAD/branch move or an existing lock must
        // fail without changing either.
        val headMoves = headState.headId != commit
        // A branch reset always appends the branch/HEAD reflogs, even when the
        // target is already HEAD. A detached HEAD that does not move has no
        // ref update at all, so Git writes no reflog entry (ORIG_HEAD is still
        // refreshed below). Keep the same ref guard for both cases.
        val detachedNoMove = !headMoves && headState.ref is DirectRef
        val transaction = if (detachedNoMove) {
            updater.beginGuard(headState)
        } else {
            updater.beginMoveCurrent(
                newId = commit,
                ident = ident,
                message = "reset: moving to $targetArg",
                expected = headState
            )
        }
        val stateTransaction = try {
            mergeState.beginTransaction()
        } catch (failure: Throwable) {
            transaction.abort()
            throw failure
        }

        var indexBefore: ByteArray? = null
        var indexUpdated = false
        var worktreeTransaction: org.kgit.core.worktree.WorktreeUpdateTransaction? = null
        var refPublished = false
        try {
            // ORIG_HEAD and merge cleanup are published before any destructive
            // worktree change; abort restores the previous state if reset fails.
            headState.headId?.let { stateTransaction.writeOrigHead(it) }
            stateTransaction.clearMergeFiles()

            when (mode) {
                ResetMode.SOFT -> Unit
                ResetMode.MIXED -> {
                    indexBefore = repository.indexFile.readRaw()
                    val previousIndex = repository.indexFile.read()
                    val index = IndexBuilder.fromTree(objects, tree, previousIndex)
                    repository.indexFile.update { index }
                    indexUpdated = true
                    if (repository.workTree != null) {
                        unstaged = unstagedAfterMixedReset()
                    }
                }
                ResetMode.HARD -> {
                    val update = WorktreeUpdater(repository).updateToTreeWithRollback(
                        tree,
                        WorktreeUpdatePolicy(force = true)
                    )
                    worktreeTransaction = update
                    updated = update.result.updated
                    removed = update.result.removed
                    warnings.addAll(update.result.warnings)
                }
            }

            warnings.addAll(transaction.publish())
            refPublished = true
            worktreeTransaction?.commit()
            warnings.addAll(stateTransaction.commit())
        } catch (failure: Throwable) {
            transaction.abort()
            val stateErrors = stateTransaction.abort()
            val rollbackFailure = if (refPublished) {
                null
            } else {
                restoreAfterFailedReset(
                    mode,
                    indexBefore,
                    indexUpdated,
                    worktreeTransaction
                )
            }
            if (rollbackFailure != null) {
                val combined = WorktreeUpdateException(
                    buildString {
                        append("reset failed")
                        failure.message?.let { append(": ").append(it) }
                        append("; rollback also failed: ")
                        append(
                            rollbackFailure.message
                                ?: rollbackFailure::class.simpleName
                                ?: "unknown error"
                        )
                        if (stateErrors.isNotEmpty()) {
                            append("; merge-state rollback failed: ")
                            append(stateErrors.joinToString("; "))
                        }
                    },
                    failure
                )
                combined.addSuppressed(rollbackFailure)
                throw combined
            }
            if (stateErrors.isNotEmpty()) {
                val combined = IllegalStateException(
                    buildString {
                        append("reset failed")
                        failure.message?.let { append(": ").append(it) }
                        append("; merge-state rollback also failed: ")
                        append(stateErrors.joinToString("; "))
                    },
                    failure
                )
                throw combined
            }
            throw failure
        }

        val message = if (mode == ResetMode.HARD) {
            val parsed = Commit.parse(raw.data)
            val subject = CommitMessage.subject(parsed.message)
            "HEAD is now at ${abbreviate(commit)} $subject"
        } else {
            null
        }
        return ResetResult(
            mode = mode,
            target = commit,
            previousHead = headState.headId,
            unstaged = unstaged,
            updated = updated,
            removed = removed,
            warnings = warnings,
            message = message
        )
    }

    /**
     * Mirrors Git's `verify_uptodate` for index entries that hide local edits.
     *
     * Only entries whose target tree entry differs from the index are checked:
     * Git lets `reset --hard HEAD` overwrite an `assume-unchanged` file when the
     * tree does not change, but refuses when the reset would replace it. A
     * missing file counts as up to date for both flags.
     */
    private fun refuseNotUpToDateFlaggedEntries(tree: ObjectId, targetArg: String) {
        val index = repository.indexFile.read()
        val flagged = index.entries.filter {
            it.stage == 0 && (it.skipWorktree || it.assumeValid)
        }
        if (flagged.isEmpty()) return
        val target = TreeFlattener(objects).flatten(tree).associateBy { it.path }
        val check = IndexWorktreeCheck(repository)
        for (entry in flagged) {
            val item = target[entry.path]
            if (item != null && item.id == entry.objectId && item.mode == entry.mode) continue
            if (!check.matches(entry)) {
                throw ResetNotUpToDateException(entry.path, targetArg)
            }
        }
    }

    /**
     * Builds `reset --mixed`'s "Unstaged changes after reset:" lines the way
     * Git's `refresh_index --porcelain` does.
     *
     * A file replaced by a directory (or by a file at an ancestor path) is a
     * type change, not a deletion, even though the index path itself cannot be
     * stat'ed. Git reports the conflicting path prefix once as `T`.
     */
    private fun unstagedAfterMixedReset(): List<String> {
        val workTree = repository.workTree ?: return emptyList()
        val result = LinkedHashSet<String>()
        for (entry in DiffService(repository).indexToWorktree()) {
            var code = entry.status.letter
            var path = entry.path
            if (entry.status == DiffStatus.DELETED) {
                val blockingAncestor = ancestorFile(workTree, path)
                if (blockingAncestor != null) {
                    code = 'T'
                    path = blockingAncestor
                } else if (workTree.isDirectory(path)) {
                    code = 'T'
                }
            }
            result.add("$code\t$path")
        }
        return result.toList()
    }

    /** The nearest ancestor of [path] that exists but is not a directory. */
    private fun ancestorFile(
        workTree: FileStore,
        path: String
    ): String? {
        var slash = path.lastIndexOf('/')
        while (slash > 0) {
            val ancestor = path.substring(0, slash)
            if ((workTree.exists(ancestor) || workTree.isSymbolicLink(ancestor)) &&
                !workTree.isDirectory(ancestor)
            ) {
                return ancestor
            }
            slash = path.lastIndexOf('/', slash - 1)
        }
        return null
    }

    private fun restoreAfterFailedReset(
        mode: ResetMode,
        indexBefore: ByteArray?,
        indexUpdated: Boolean,
        worktreeTransaction: org.kgit.core.worktree.WorktreeUpdateTransaction?
    ): Throwable? {
        return try {
            when {
                mode == ResetMode.HARD && worktreeTransaction != null -> {
                    val errors = worktreeTransaction.rollback()
                    if (errors.isNotEmpty()) {
                        return WorktreeUpdateException(
                            "unable to restore the pre-reset index and working tree: " +
                                errors.joinToString("; "),
                            IllegalStateException("worktree rollback failed")
                        )
                    }
                }
                mode == ResetMode.MIXED && indexUpdated ->
                    repository.indexFile.restoreRaw(indexBefore)
                else -> Unit
            }
            null
        } catch (failure: Throwable) {
            failure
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
