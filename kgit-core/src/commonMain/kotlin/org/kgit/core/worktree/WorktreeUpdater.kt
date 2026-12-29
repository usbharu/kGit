package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.Tag
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.objects.TreeItem
import org.kgit.core.repo.Repository

/**
 * Thrown when checkout cannot update the working tree without losing local
 * work. The message is already formatted like Git's multi-line report.
 */
class WorktreeConflictException(message: String) : RuntimeException(message)

/**
 * Thrown when a pathspec does not select any tracked path for a path checkout.
 * Git exits with status 1 for this command-level failure, not 128.
 */
class PathspecNotMatchedException(
    val pathspec: String,
    message: String = "pathspec '$pathspec' did not match any file(s) known to git"
) : RuntimeException(message)

/** How [WorktreeUpdater.updateToTree] treats local changes and untracked paths. */
data class WorktreeUpdatePolicy(
    /** Discard local changes and overwrite colliding untracked paths. */
    val force: Boolean = false,
    /** Maximum blob payload written to the working tree. */
    val maxBlobBytes: Long = WorktreeFiles.DEFAULT_MAX_BLOB_BYTES
)

/** Observable result of a full tree update. */
data class WorktreeUpdateResult(
    /** Number of target paths written to the working tree. */
    val updated: Int,
    /** Number of tracked working-tree paths removed. */
    val removed: Int,
    /** Non-fatal problems such as a non-empty directory that was left behind. */
    val warnings: List<String> = emptyList(),
    /** Status-style `M\tpath` lines for local changes carried across a checkout. */
    val carriedOverLocalChanges: List<String> = emptyList()
)

/**
 * Thrown when the worktree or index publication fails after a plan has started
 * to mutate the working tree, and a best-effort rollback could not fully undo it.
 */
class WorktreeUpdateException(message: String, cause: Throwable) : RuntimeException(message, cause)

/**
 * Applies tree snapshots to the index and working tree.
 *
 * `updateToTree` implements checkout semantics:
 *
 * - paths whose content is identical between the current HEAD tree and the
 *   target are left completely alone, so staged and unstaged work on them
 *   survives a branch switch;
 * - changed paths are updated only when the index still matches HEAD and the
 *   working-tree file matches the index; otherwise the update is refused
 *   unless [WorktreeUpdatePolicy.force] is set;
 * - untracked files are preserved unless the target needs their path, in which
 *   case checkout refuses (or overwrites them with `force`);
 * - with `force`, every target path is restored and every tracked path absent
 *   from the target is removed, matching `checkout -f` and `reset --hard`;
 * - every path in the target, index and HEAD baseline is checked against Git's
 *   `verify_path` rules before anything is written or deleted, so a malicious
 *   tree cannot write into `.git`.
 *
 * The index is published through [Repository.indexFile] so the lock protocol is
 * respected and readers never observe a partially written index.
 */
class WorktreeUpdater(private val repository: Repository) {
    private val workTree = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val objects = repository.objectDatabase
    private val ignoreCase: Boolean = repository.ignoreCase
    private val ignoreRules = IgnoreRules(
        repository.gitDir,
        workTree,
        repository.config,
        repository.externalFileReader,
        repository.homeDirectory,
        repository.xdgConfigHome,
        ignoreCase = repository.ignoreCase
    )
    private val attributes = GitAttributes(
        workTree,
        repository.config,
        repository.isWindows,
        gitDir = repository.gitDir
    )
    private val fileModeTrusted: Boolean =
        repository.config.getBoolean("core", null, "filemode") ?: true
    private val workingTree = WorkingTree(
        workTree,
        ignoreRules,
        ignoreCase = repository.ignoreCase,
        attributes = attributes,
        fileModeTrusted = fileModeTrusted
    )

    /**
     * Updates the working tree and index to [targetTree].
     *
     * All target blobs, path encodings and collision rules are checked before
     * the first file is changed. Existing files are snapshotted, the index lock
     * is held for the whole operation, and the index is published only after
     * every worktree write has succeeded. A failure during application or index
     * publication rolls the working tree back to its previous contents.
     *
     * @throws WorktreeConflictException when local changes or untracked files
     * would be lost and [policy] does not force the update.
     */
    fun updateToTree(
        targetTree: ObjectId,
        policy: WorktreeUpdatePolicy = WorktreeUpdatePolicy()
    ): WorktreeUpdateResult {
        val transaction = updateToTreeWithRollback(targetTree, policy)
        transaction.commit()
        return transaction.result
    }

    /**
     * Applies [targetTree] like [updateToTree] but keeps the exact pre-update
     * index bytes and working-tree snapshot until the caller publishes its refs.
     *
     * The returned transaction is already applied but not finalized. The caller
     * must call [WorktreeUpdateTransaction.commit] after ref publication
     * succeeds, or [WorktreeUpdateTransaction.rollback] when publication fails.
     * Rollback restores the original index file byte-for-byte (including stat
     * fields and extensions) and the original working-tree contents, symlink
     * targets and executable bits for every path the update could have touched.
     * File timestamps, ownership and permission bits other than the executable
     * bit are not part of the snapshot.
     *
     * If applying the update itself fails, this method rolls back immediately and
     * throws exactly like [updateToTree]; no transaction is returned.
     */
    fun updateToTreeWithRollback(
        targetTree: ObjectId,
        policy: WorktreeUpdatePolicy = WorktreeUpdatePolicy()
    ): WorktreeUpdateTransaction {
        workingTree.invalidatePathIndex()
        var result: WorktreeUpdateResult? = null
        var originalIndex: ByteArray? = null
        var indexCaptured = false
        var snapshots: Map<String, WorktreeSnapshot> = emptyMap()
        var mutationRoots: Set<String> = emptySet()
        repository.indexFile.updateTransaction { currentIndex, publish ->
            originalIndex = repository.indexFile.readRaw()
            indexCaptured = true
            val plan = prepareUpdate(currentIndex, targetTree, policy)
            snapshots = WorktreeTransactions.capture(workTree, plan.mutationRoots, repository.isWindows)
            mutationRoots = plan.mutationRoots
            val mutatedRoots = LinkedHashSet<String>()
            try {
                val newIndex = applyUpdate(plan, mutatedRoots)
                publish(newIndex)
                result = plan.result
            } catch (failure: Throwable) {
                val rollbackErrors = WorktreeTransactions.rollback(
                    workTree,
                    snapshots,
                    mutatedRoots
                )
                val indexErrors = restoreIndexIfChanged(originalIndex, indexCaptured)
                val allErrors = rollbackErrors + indexErrors
                if (failure is WorktreeConflictException && allErrors.isEmpty()) {
                    throw failure
                }
                throw WorktreeUpdateException(
                    buildString {
                        append("unable to complete the worktree update")
                        failure.message?.let { append(": ").append(it) }
                        if (allErrors.isNotEmpty()) {
                            append("; rollback also failed: ")
                            append(allErrors.joinToString("; "))
                        }
                    },
                    failure
                )
            }
        }
        val completed = result
            ?: throw IllegalStateException("index update completed without a result")
        check(indexCaptured) { "index snapshot was not captured" }
        return WorktreeUpdateTransaction(
            repository = repository,
            workTree = workTree,
            result = completed,
            originalIndex = originalIndex,
            snapshots = snapshots,
            mutationRoots = mutationRoots
        )
    }

    private fun restoreIndexIfChanged(
        original: ByteArray?,
        captured: Boolean
    ): List<String> {
        if (!captured) return emptyList()
        return try {
            val current = repository.indexFile.readRaw()
            if (bytesEqual(current, original)) {
                emptyList()
            } else {
                repository.indexFile.restoreRaw(original)
                emptyList()
            }
        } catch (failure: Throwable) {
            val current = try {
                repository.indexFile.readRaw()
            } catch (_: Throwable) {
                null
            }
            if (bytesEqual(current, original)) {
                emptyList()
            } else {
                listOf(
                    "unable to restore the index: " +
                        (failure.message ?: failure::class.simpleName ?: "unknown error")
                )
            }
        }
    }

    private fun bytesEqual(left: ByteArray?, right: ByteArray?): Boolean = when {
        left == null -> right == null
        right == null -> false
        else -> left.contentEquals(right)
    }

    private fun prepareUpdate(
        currentIndex: DirCache,
        targetTree: ObjectId,
        policy: WorktreeUpdatePolicy
    ): UpdatePlan {
        val conflicts = currentIndex.entries.filter { it.stage != 0 }
        if (conflicts.isNotEmpty() && !policy.force) {
            throw WorktreeConflictException(
                "error: you need to resolve your current index first\n" +
                    conflicts.map { it.path }.distinct().joinToString("\n") { "\t$it" }
            )
        }

        val current = stageZero(currentIndex)
        val skipped = skippedPaths(currentIndex)
        val targetItems = TreeFlattener(objects).flatten(targetTree)
        val baseline = baselineItems()
        WorktreePathValidator.validate(
            targetItems.map { it.pathBytes } +
                currentIndex.entries.map { it.pathBytes } +
                baseline.values.map { it.pathBytes },
            "checkout target",
            repository.isWindows
        )
        val target = targetItems.associateBy { it.path }
        // Checkout applies the target tree's attributes to the files it writes.
        // The target's .gitattributes may not exist in the working tree yet
        // (clone) or may differ from the current branch.
        val writeAttributes = attributesForTree(targetItems)

        // With core.ignorecase HEAD, index and target are paired by casefolded
        // path. The actions below still use concrete spellings so the worktree
        // and index end up with the target's spelling.
        val currentByFold = foldByPath(current.values) { it.path }
        val targetByFold = foldByPath(target.values) { it.path }
        val baselineByFold = foldByPath(baseline.values) { it.path }
        val conflictsByFold = foldByPath(conflicts) { it.path }

        val affected = LinkedHashSet(
            affectedPaths(
                baselineByFold,
                currentByFold,
                targetByFold,
                policy.force,
                skipped
            )
        )
        if (policy.force) {
            // Unmerged entries are not stage 0, so they are absent from
            // `current`; a forced reset must still remove their working-tree
            // files when the target has no such path. Skip-worktree entries
            // stay outside the working-tree update.
            affected.addAll(
                conflicts.map { foldPath(it.path) }.filter { it !in skipped }
            )
        }
        val warnings = ArrayList<String>()
        val carried = if (policy.force) {
            emptyList()
        } else {
            carriedOver(baselineByFold, current, affected, skipped)
        }

        if (!policy.force) {
            checkConflicts(baselineByFold, currentByFold, targetByFold, affected)
        }

        val removals = affected
            .filter { it !in targetByFold }
            .mapNotNull { key ->
                val currentPath = currentByFold[key]?.path
                val baselinePath = baselineByFold[key]?.path
                // A path staged for deletion but left on disk is untracked.
                // Git preserves it when it is ignored instead of removing it
                // during a branch switch.
                if (!policy.force &&
                    currentPath == null &&
                    baselinePath != null &&
                    !workTree.isDirectory(baselinePath) &&
                    workTree.exists(baselinePath) &&
                    ignoreRules.isIgnored(baselinePath, isDirectory = false)
                ) {
                    null
                } else {
                    currentPath ?: baselinePath ?: conflictsByFold[key]?.path
                }
            }
            .sortedWith(PATH_COMPARATOR.reversed())
        val writeItems = target.values
            .filter { item ->
                val folded = foldPath(item.path)
                folded !in skipped && (policy.force || folded in affected)
            }
            .sortedWith { left, right -> PATH_COMPARATOR.compare(left.path, right.path) }

        // A case-only rename needs the old spelling removed before the target
        // spelling is written; otherwise a case-insensitive filesystem would
        // keep the old directory entry and the index would disagree with it.
        val caseRenames = if (ignoreCase) {
            affected.mapNotNull { key ->
                val targetPath = targetByFold[key]?.path ?: return@mapNotNull null
                val oldPath = currentByFold[key]?.path
                    ?: baselineByFold[key]?.path
                    ?: return@mapNotNull null
                if (oldPath == targetPath) null else oldPath to targetPath
            }
        } else {
            emptyList()
        }

        // Read every target blob before deleting or overwriting anything, so a
        // missing/corrupt/oversized object cannot leave a half-applied checkout.
        val writes = writeItems.map { item ->
            PlannedWrite(
                item = item,
                data = if (item.mode.isGitlink) {
                    null
                } else {
                    WorktreeFiles.readBlob(objects, item.id, policy.maxBlobBytes)
                }
            )
        }

        val mutationRoots = LinkedHashSet<String>()
        mutationRoots.addAll(removals)
        for ((oldPath, _) in caseRenames) mutationRoots.add(oldPath)
        for (write in writes) {
            mutationRoots.add(write.item.path)
            var slash = write.item.path.indexOf('/')
            while (slash >= 0) {
                val ancestor = write.item.path.substring(0, slash)
                if (workTree.exists(ancestor) && !workTree.isDirectory(ancestor)) {
                    mutationRoots.add(ancestor)
                }
                slash = write.item.path.indexOf('/', slash + 1)
            }
        }

        return UpdatePlan(
            currentIndex = currentIndex,
            policy = policy,
            target = target,
            skipped = skipped,
            affected = affected,
            removals = removals,
            writes = writes,
            caseRenames = caseRenames,
            warnings = warnings,
            carriedOverLocalChanges = carried,
            mutationRoots = mutationRoots,
            attributes = writeAttributes
        )
    }

    private fun applyUpdate(
        plan: UpdatePlan,
        mutatedRoots: MutableSet<String>
    ): DirCache {
        var updated = 0
        var removed = 0

        // Remove first, deepest paths first, so a file replacing a directory
        // sees an empty parent and a directory replacing a file sees the file
        // gone. Empty ancestors are pruned as part of each deletion.
        for (path in plan.removals) {
            val actual = workingTree.resolvePath(path)
            if (actual == null) {
                WorktreeFiles.deleteEmptyParents(workTree, path)
                continue
            }
            mutatedRoots.add(actual)
            val deleted = WorktreeFiles.deletePath(workTree, actual, recursive = false)
            when {
                deleted -> if (!workTree.isDirectory(actual)) removed++
                workTree.isDirectory(actual) -> plan.warnings.add(
                    "unable to remove directory '$path' (not empty); leaving it in place"
                )
                else -> plan.warnings.add("unable to remove '$path'")
            }
        }

        // Delete the old spelling of a case-only rename before writing the
        // target spelling. Without this a case-insensitive filesystem keeps the
        // old directory entry (and the index would contain the new path only).
        for ((oldPath, newPath) in plan.caseRenames) {
            val actual = workingTree.resolvePath(oldPath) ?: continue
            if (actual == newPath || workTree.isDirectory(actual)) continue
            mutatedRoots.add(actual)
            WorktreeFiles.deletePath(workTree, actual, recursive = false)
            WorktreeFiles.deleteEmptyParents(workTree, actual)
        }

        val previousByFold = foldByPath(
            plan.currentIndex.entries.filter { it.stage == 0 }
        ) { it.path }

        val writtenEntries = LinkedHashMap<String, DirCacheEntry>()
        for (write in plan.writes) {
            val item = write.item
            val folded = foldPath(item.path)
            val previous = previousByFold[folded]
            if (item.mode.isGitlink) {
                val replacesTrackedBlob = plan.currentIndex.entries.any {
                    it.stage == 0 && foldPath(it.path) == folded && it.mode.isBlob
                }
                mutatedRoots.add(item.path)
                ensureGitlinkDirectory(
                    item.path,
                    allowReplace = plan.policy.force || replacesTrackedBlob
                )
                writtenEntries[item.path] = DirCacheEntry(
                    pathBytes = item.pathBytes,
                    objectId = item.id,
                    mode = item.mode
                ).withFlags(
                    // Checkout and reset retain assume-unchanged; a write
                    // turns an intent-to-add entry into real staged content.
                    assumeValid = previous?.assumeValid ?: false,
                    intentToAdd = false
                )
                continue
            }
            mutatedRoots.add(item.path)
            var ancestor = FileStorePaths.parent(item.path)
            while (ancestor.isNotEmpty()) {
                if (workTree.exists(ancestor) && !workTree.isDirectory(ancestor)) {
                    mutatedRoots.add(ancestor)
                }
                ancestor = FileStorePaths.parent(ancestor)
            }
            prepareWritePath(item.path, plan.policy.force)
            val data = write.data
                ?: throw IllegalStateException("missing preloaded blob for ${item.path}")
            WorktreeFiles.writeFile(workTree, item.path, item.mode, data, plan.attributes)
            val mtime = workTree.lastModified(item.path)
            val size = workTree.size(item.path)
            writtenEntries[item.path] = WorktreeFiles.indexEntry(item, mtime, size)
                .withFlags(
                    assumeValid = previous?.assumeValid ?: false,
                    intentToAdd = false
                )
            updated++
        }

        val newEntries = ArrayList<DirCacheEntry>(plan.currentIndex.entries.size + writtenEntries.size)
        for (entry in plan.currentIndex.entries) {
            val key = foldPath(entry.path)
            // Skip-worktree entries never take part in the working-tree update.
            // Their index data is refreshed from the target below so HEAD and
            // the index stay consistent after a branch switch.
            if (key in plan.skipped) continue
            if (entry.stage != 0) continue
            if (key !in plan.affected) newEntries.add(entry)
        }
        newEntries.addAll(writtenEntries.values)
        // Keep skip-worktree entries in the index with the target tree's object
        // id and mode, but without materialising or deleting the worktree path.
        for (item in plan.target.values) {
            val key = foldPath(item.path)
            if (key !in plan.skipped) continue
            val previous = previousByFold[key]
            newEntries.add(
                DirCacheEntry(
                    pathBytes = item.pathBytes,
                    objectId = item.id,
                    mode = item.mode,
                    assumeValid = previous?.assumeValid ?: false,
                    skipWorktree = true,
                    intentToAdd = previous?.intentToAdd ?: false
                )
            )
        }
        // A force update may include target paths that were skipped (gitlinks);
        // they must still appear in the index with the tree's id and mode.
        if (plan.policy.force) {
            val present = newEntries.mapTo(HashSet()) { foldPath(it.path) }
            for (item in plan.target.values) {
                val key = foldPath(item.path)
                if (key in plan.skipped) continue
                if (key !in present) {
                    newEntries.add(
                        DirCacheEntry(
                            pathBytes = item.pathBytes,
                            objectId = item.id,
                            mode = item.mode
                        )
                    )
                    present.add(key)
                }
            }
        }

        plan.result = WorktreeUpdateResult(
            updated = updated,
            removed = removed,
            warnings = plan.warnings,
            carriedOverLocalChanges = plan.carriedOverLocalChanges
        )
        return DirCache(
            newEntries,
            plan.currentIndex.version,
            plan.currentIndex.extensions
        )
    }

    /**
     * Convenience overload for callers that only need the force switch.
     */
    fun updateToTree(targetTree: ObjectId, force: Boolean): WorktreeUpdateResult =
        updateToTree(targetTree, WorktreeUpdatePolicy(force = force))

    /**
     * Restores selected paths from the index ([source] is null) or from a
     * commit/tree into both the working tree and the index.
     *
     * A pathspec selects only paths present in [source] (or in the stage-0
     * index when [source] is null). Index paths that are absent from the source
     * are not selected and are never deleted, matching Git:
     * `checkout HEAD -- <new-file>` fails with a pathspec error and leaves the
     * staged file alone. Unrelated paths are never touched.
     *
     * When [stage] is 2 or 3, the working-tree file is taken from that conflict
     * stage (`checkout --ours` / `--theirs`), but the index is left untouched.
     * Git keeps the stage 1/2/3 entries until the user stages the chosen side,
     * so the conflict remains visible in `status`; replacing them here would
     * silently mark the path resolved.
     *
     * @return the number of paths written or deleted.
     * @throws PathspecNotMatchedException when a pathspec selects no path at all.
     * @throws WorktreeConflictException when `--ours`/`--theirs` selects an
     * unmerged path that has no such stage.
     */
    fun restorePaths(
        pathspecs: List<String>,
        source: ObjectId? = null,
        stage: Int? = null
    ): Int {
        require(stage == null || stage == 2 || stage == 3) {
            "checkout stage must be 2 or 3, was $stage"
        }
        require(source == null || stage == null) {
            "a checkout source and a conflict stage cannot be combined"
        }
        workingTree.invalidatePathIndex()
        val normalized = pathspecs.map { Pathspec.normalize(it) }.distinct()
        if (normalized.isEmpty()) {
            throw IllegalArgumentException("No pathspec was given. Which paths should be restored?")
        }
        var restored = 0
        repository.indexFile.updateTransaction { currentIndex, publish ->
            val plan = prepareRestore(currentIndex, normalized, source, stage)
            val snapshots = WorktreeTransactions.capture(workTree, plan.mutationRoots, repository.isWindows)
            val mutatedRoots = LinkedHashSet<String>()
            try {
                val newIndex = applyRestore(currentIndex, plan, mutatedRoots)
                publish(newIndex)
                restored = plan.count
            } catch (failure: Throwable) {
                val rollbackErrors = WorktreeTransactions.rollback(
                    workTree,
                    snapshots,
                    mutatedRoots
                )
                if (failure is WorktreeConflictException && rollbackErrors.isEmpty()) {
                    throw failure
                }
                throw WorktreeUpdateException(
                    buildString {
                        append("unable to restore paths")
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
        return restored
    }

    private fun prepareRestore(
        currentIndex: DirCache,
        normalized: List<String>,
        source: ObjectId?,
        stage: Int?
    ): RestorePlan {
        val compiled = normalized.map { Pathspec.compile(it) }
        val current = stageZero(currentIndex)
        val conflictStages = LinkedHashMap<String, MutableSet<Int>>()
        for (entry in currentIndex.entries) {
            if (entry.stage != 0) {
                conflictStages.getOrPut(entry.path) { LinkedHashSet() }.add(entry.stage)
            }
        }
        val skipped = skippedPaths(currentIndex)
        val sourceItems = source?.let {
            TreeFlattener(objects).flatten(resolveTree(it)).associateBy { item -> item.path }
        }
        val writeAttributes = if (sourceItems != null) {
            attributesForTree(sourceItems.values, fallbackToWorkTree = true)
        } else {
            attributesForIndex(currentIndex)
        }
        WorktreePathValidator.validate(
            currentIndex.entries.map { it.pathBytes } +
                sourceItems?.values?.map { it.pathBytes }.orEmpty(),
            "path checkout",
            repository.isWindows
        )

        // When a source tree is given, only its paths are candidates. The index
        // may contain staged additions and deletions that do not exist in the
        // source; Git reports a pathspec mismatch for those instead of
        // deleting them from the index and working tree. A conflict-stage
        // checkout can name any index path: Git ignores stage-0 paths selected
        // by `--ours`/`--theirs` and fails for an unmerged path that lacks the
        // requested stage.
        val candidates: Collection<String> = when {
            sourceItems != null -> sourceItems.keys
            stage != null -> currentIndex.entries.map { it.path }.distinct()
            else -> current.keys
        }.filter { foldPath(it) !in skipped }
        val selected = LinkedHashSet<String>()
        for (spec in compiled) {
            val matches = candidates.filter { spec.matches(it) }
            if (matches.isEmpty()) throw PathspecNotMatchedException(spec.pattern)
            selected.addAll(matches)
        }

        val actions = LinkedHashMap<String, RestoreAction>()
        for (path in selected.sortedWith(PATH_COMPARATOR)) {
            if (stage != null) {
                val conflicting = conflictStages[path].orEmpty()
                val staged = currentIndex.getEntry(path, stage)
                if (staged == null) {
                    if (conflicting.isNotEmpty()) {
                        throw WorktreeConflictException(
                            "error: path '$path' does not have " +
                                (if (stage == 2) "our" else "their") + " version"
                        )
                    }
                    // A path that is not unmerged has no conflict stage. Git
                    // reports it as updated with no paths changed.
                    continue
                }
                actions[path] = RestoreAction.Write(
                    TreeItem(staged.path, staged.mode, staged.objectId, staged.pathBytes),
                    if (staged.mode.isGitlink) {
                        null
                    } else {
                        WorktreeFiles.readBlob(objects, staged.objectId)
                    }
                )
                continue
            }
            val target = when {
                sourceItems != null -> sourceItems[path]
                else -> current[path]?.let {
                    TreeItem(it.path, it.mode, it.objectId, it.pathBytes)
                }
            }
            actions[path] = if (target == null) {
                RestoreAction.Delete
            } else {
                RestoreAction.Write(
                    target,
                    if (target.mode.isGitlink) {
                        null
                    } else {
                        WorktreeFiles.readBlob(objects, target.id)
                    }
                )
            }
        }

        val mutationRoots = LinkedHashSet<String>()
        for ((path, action) in actions) {
            mutationRoots.add(path)
            if (action is RestoreAction.Write) {
                var slash = path.indexOf('/')
                while (slash >= 0) {
                    val ancestor = path.substring(0, slash)
                    if (workTree.exists(ancestor) && !workTree.isDirectory(ancestor)) {
                        mutationRoots.add(ancestor)
                    }
                    slash = path.indexOf('/', slash + 1)
                }
            }
        }
        return RestorePlan(
            actions,
            mutationRoots,
            // `--ours`/`--theirs` writes only the selected conflict stages;
            // stage-0 paths selected by the same pathspec are left alone.
            if (stage != null) actions.size else selected.size,
            writeAttributes,
            // Restoring from the index keeps an intent-to-add entry as it is;
            // restoring from a tree replaces it with real content.
            preserveIntentToAdd = sourceItems == null,
            // A conflict-stage checkout never edits the index: the conflict is
            // resolved only when the user runs `add`.
            preserveIndex = stage != null
        )
    }

    private fun applyRestore(
        currentIndex: DirCache,
        plan: RestorePlan,
        mutatedRoots: MutableSet<String>
    ): DirCache {
        val previous = LinkedHashMap<String, DirCacheEntry>()
        for (entry in currentIndex.entries) {
            if (entry.stage == 0) previous[entry.path] = entry
        }
        val replacement = LinkedHashMap<String, DirCacheEntry>()
        for (path in plan.actions.keys.sortedWith(PATH_COMPARATOR)) {
            when (val action = plan.actions.getValue(path)) {
                is RestoreAction.Delete -> {
                    if (workTree.exists(path)) {
                        mutatedRoots.add(path)
                        val deleted = WorktreeFiles.deletePath(workTree, path)
                        if (!deleted && workTree.isDirectory(path)) {
                            throw WorktreeConflictException(
                                "error: cannot remove '$path': directory is not empty"
                            )
                        }
                    }
                }
                is RestoreAction.Write -> {
                    val target = action.item
                    val old = previous[path]
                    // Path checkout keeps assume-unchanged so Git's "trust the
                    // index" contract survives the rewrite.
                    val flags = old?.assumeValid ?: false
                    if (target.mode.isGitlink) {
                        mutatedRoots.add(path)
                        ensureGitlinkDirectory(path, allowReplace = true)
                        replacement[path] = DirCacheEntry(
                            pathBytes = target.pathBytes,
                            objectId = target.id,
                            mode = target.mode
                        ).withFlags(
                            assumeValid = flags,
                            intentToAdd = plan.preserveIntentToAdd && old?.intentToAdd == true
                        )
                        continue
                    }
                    mutatedRoots.add(path)
                    prepareWritePath(path, force = false, explicit = true)
                    val data = action.data
                        ?: throw IllegalStateException("missing preloaded blob for $path")
                    WorktreeFiles.writeFile(
                        workTree,
                        path,
                        target.mode,
                        data,
                        plan.attributes
                    )
                    replacement[path] = WorktreeFiles.indexEntry(
                        target,
                        workTree.lastModified(path),
                        workTree.size(path)
                    ).withFlags(
                        assumeValid = flags,
                        intentToAdd = plan.preserveIntentToAdd && old?.intentToAdd == true
                    )
                }
            }
        }

        // `checkout --ours`/`--theirs` is a working-tree-only operation.
        // Returning the original index keeps the stage 1/2/3 entries (and even
        // the stat data) byte-for-byte intact.
        if (plan.preserveIndex) return currentIndex

        // Keep every untouched entry, including all conflict stages. Keying
        // only by path would collapse stages 1/2/3 of an unselected file into
        // a single entry. Selected paths are replaced by stage-0 entries (or
        // removed entirely when they are deleted).
        val newEntries = ArrayList<DirCacheEntry>(currentIndex.entries.size + replacement.size)
        for (entry in currentIndex.entries) {
            if (entry.path !in plan.actions) newEntries.add(entry)
        }
        newEntries.addAll(replacement.values)
        return DirCache(newEntries, currentIndex.version, currentIndex.extensions)
    }

    private fun stageZero(index: DirCache): Map<String, DirCacheEntry> {
        val result = LinkedHashMap<String, DirCacheEntry>()
        for (entry in index.entries) {
            if (entry.stage == 0) result[entry.path] = entry
        }
        return result
    }

    /**
     * Returns the casefolded paths whose index entries carry skip-worktree.
     *
     * Git treats these paths as outside the working tree: checkout and reset
     * must neither write nor delete them, whatever the update policy says.
     */
    private fun skippedPaths(index: DirCache): Set<String> {
        val result = LinkedHashSet<String>()
        for (entry in index.entries) {
            if (entry.skipWorktree) result.add(foldPath(entry.path))
        }
        return result
    }

    private fun foldPath(path: String): String =
        if (ignoreCase) path.lowercase() else path

    private fun <V> foldByPath(
        values: Collection<V>,
        path: (V) -> String
    ): Map<String, V> {
        val result = LinkedHashMap<String, V>()
        for (value in values) {
            val key = foldPath(path(value))
            if (!result.containsKey(key)) result[key] = value
        }
        return result
    }

    /**
     * Builds attribute rules from the tree being checked out. Attribute files
     * are read from the target blobs, so checkout and clone do not depend on a
     * previous working-tree checkout.
     */
    private fun attributesForTree(
        items: Collection<TreeItem>,
        fallbackToWorkTree: Boolean = false
    ): GitAttributes =
        attributesFrom(
            items.mapNotNull { item ->
                if (!isAttributeFile(item.path) || item.mode.isGitlink || item.mode.isSymlink) {
                    null
                } else {
                    val raw = objects.readRaw(item.id)
                    if (raw.type == ObjectType.BLOB) item.path to raw.data else null
                }
            },
            fallbackToWorkTree
        )

    private fun attributesForIndex(index: DirCache): GitAttributes =
        attributesFrom(
            index.entries.mapNotNull { entry ->
                if (entry.stage != 0 || !isAttributeFile(entry.path) ||
                    entry.mode.isGitlink || entry.mode.isSymlink
                ) {
                    null
                } else {
                    val raw = objects.readRaw(entry.objectId)
                    if (raw.type == ObjectType.BLOB) entry.path to raw.data else null
                }
            },
            fallbackToWorkTree = true
        )

    private fun attributesFrom(
        entries: List<Pair<String, ByteArray>>,
        fallbackToWorkTree: Boolean
    ): GitAttributes =
        GitAttributes(
            workTree,
            repository.config,
            repository.isWindows,
            entries.toMap(),
            fallbackToWorkTree,
            repository.gitDir
        )

    private fun isAttributeFile(path: String): Boolean =
        path == ATTRIBUTES_FILE || path.endsWith("/$ATTRIBUTES_FILE")

    /**
     * Compares the working-tree object with an index entry by content and mode.
     *
     * Unlike [WorkingTree.isUpToDate] this deliberately ignores the cached size
     * and mtime: an index built by `reset --mixed` has zero stat data, and a
     * clean file must not look modified merely because that cache is empty.
     */
    private fun worktreeMatches(entry: DirCacheEntry): Boolean {
        val path = workingTree.resolvePath(entry.path) ?: return false
        if (entry.mode.isGitlink) return workTree.isDirectory(path)
        if (workTree.isDirectory(path)) return false
        val symbolicLink = workTree.isSymbolicLink(path)
        if (entry.mode.isSymlink != symbolicLink) return false
        if (!symbolicLink && !workTree.isRegularFile(path)) {
            // A tracked file replaced by a FIFO/socket/device is a local
            // modification, not something to read: opening a FIFO can block.
            return false
        }
        if (!symbolicLink && fileModeTrusted &&
            entry.mode.isExecutableFile != workTree.isExecutable(path)
        ) {
            return false
        }
        if (symbolicLink) return workingTree.contentEquals(entry)
        return cleanedContentMatches(entry)
    }

    /**
     * Hashes the working-tree file after the clean filter so a CRLF checkout is
     * not mistaken for a local modification.
     */
    private fun cleanedContentMatches(entry: DirCacheEntry): Boolean {
        val path = workingTree.resolvePath(entry.path) ?: return false
        val content = try {
            workTree.read(path)
        } catch (_: NoSuchFileException) {
            return false
        } catch (_: Exception) {
            return false
        }
        val cleaned = attributes.clean(entry.path, content)
        return GitObjectCodec.hashObject(ObjectType.BLOB, cleaned) == entry.objectId
    }

    /**
     * Returns the HEAD tree used as the checkout baseline.
     *
     * An unborn HEAD has no baseline. The index must not stand in for it: a
     * staged addition that the target branch does not contain is local work and
     * has to survive the checkout.
     */
    private fun baselineItems(): Map<String, SnapshotEntry> {
        val head = repository.headCommitId() ?: return emptyMap()
        val raw = objects.readRaw(head)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalStateException(
                "HEAD points at ${head.name()}, which is a ${raw.type.label}, not a commit"
            )
        }
        val tree = Commit.parse(raw.data).tree
        return TreeFlattener(objects).flatten(tree).associate {
            it.path to SnapshotEntry(it.path, it.mode, it.id, it.pathBytes)
        }
    }

    private fun affectedPaths(
        baseline: Map<String, SnapshotEntry>,
        current: Map<String, DirCacheEntry>,
        target: Map<String, TreeItem>,
        force: Boolean,
        skipped: Set<String>
    ): Set<String> {
        if (force) {
            val result = LinkedHashSet<String>()
            result.addAll(baseline.keys)
            result.addAll(current.keys)
            result.addAll(target.keys)
            result.removeAll(skipped)
            return result
        }
        val result = LinkedHashSet<String>()
        val paths = LinkedHashSet<String>()
        paths.addAll(baseline.keys)
        paths.addAll(target.keys)
        for (path in paths) {
            if (path in skipped) continue
            val base = baseline[path]
            val targetItem = target[path]
            if (!sameSnapshot(base, targetItem)) {
                result.add(path)
            } else if (ignoreCase && base != null && targetItem != null &&
                base.path != targetItem.path
            ) {
                // A case-only rename changes the path the index must record even
                // when the blob and mode are identical.
                result.add(path)
            }
        }
        return result
    }

    private fun checkConflicts(
        baseline: Map<String, SnapshotEntry>,
        current: Map<String, DirCacheEntry>,
        target: Map<String, TreeItem>,
        affected: Set<String>
    ) {
        val local = ArrayList<String>()
        val untrackedFiles = ArrayList<String>()
        val untrackedDirectories = ArrayList<String>()
        val untrackedRemovals = ArrayList<String>()

        for (path in affected.sortedWith(PATH_COMPARATOR)) {
            val targetItem = target[path]
            val entry = current[path]
            val base = baseline[path]

            if (targetItem == null) {
                if (entry != null) {
                    val stagedLoss = !sameSnapshot(base, entry)
                    val exists = workingTree.resolvePath(entry.path) != null
                    val localLoss = exists && !worktreeMatches(entry)
                    if (stagedLoss || localLoss) local.add(entry.path)
                } else if (base != null) {
                    // HEAD tracked the path but the index stages its deletion.
                    // Any file left in the worktree is untracked, so checkout
                    // must not delete it silently.
                    val actual = workingTree.resolvePath(base.path)
                    if (actual != null) {
                        if (workTree.isDirectory(actual)) {
                            untrackedDirectories.add(base.path)
                        } else if (!ignoreRules.isIgnored(base.path, isDirectory = false)) {
                            untrackedRemovals.add(base.path)
                        }
                    }
                }
                continue
            }

            if (entry == null) {
                if (base != null) {
                    // The path is tracked in HEAD but staged for deletion.
                    // Updating it to the target branch would silently discard
                    // that staged removal, so refuse like Git does.
                    local.add(targetItem.path)
                    continue
                }
                val exactCollision = untrackedCollision(targetItem.path, current)
                if (exactCollision != null) {
                    val actual = workingTree.resolvePath(exactCollision)
                    if (actual != null && workTree.isDirectory(actual)) {
                        untrackedDirectories.add(exactCollision)
                    } else {
                        untrackedFiles.add(exactCollision)
                    }
                }
                blockingAncestor(targetItem.path, current)?.let { ancestor ->
                    if (ancestor !in untrackedFiles) untrackedFiles.add(ancestor)
                }
                continue
            }

            val stagedLoss = !sameSnapshot(base, entry) && !sameSnapshot(entry, targetItem)
            val exists = workingTree.resolvePath(entry.path) != null
            val localLoss = exists && !worktreeMatches(entry)
            // Report the index spelling, as Git does, even when the target
            // branch spells the path with different case.
            if (stagedLoss || localLoss) local.add(entry.path)
        }

        if (local.isNotEmpty()) {
            throw WorktreeConflictException(
                buildString {
                    append("error: Your local changes to the following files would be overwritten by checkout:\n")
                    for (path in local) append("\t").append(path).append('\n')
                    append("Please commit your changes or stash them before you switch branches.\n")
                    append("Aborting")
                }
            )
        }
        if (untrackedDirectories.isNotEmpty()) {
            throw WorktreeConflictException(
                buildString {
                    append("error: Updating the following directories would lose untracked files in them:\n")
                    for (path in untrackedDirectories) append("\t").append(path).append('\n')
                    append("\nAborting")
                }
            )
        }
        if (untrackedRemovals.isNotEmpty()) {
            throw WorktreeConflictException(
                buildString {
                    append("error: The following untracked working tree files would be removed by checkout:\n")
                    for (path in untrackedRemovals) append("\t").append(path).append('\n')
                    append("Please move or remove them before you switch branches.\n")
                    append("Aborting")
                }
            )
        }
        if (untrackedFiles.isNotEmpty()) {
            throw WorktreeConflictException(
                buildString {
                    append("error: The following untracked working tree files would be overwritten by checkout:\n")
                    for (path in untrackedFiles) append("\t").append(path).append('\n')
                    append("Please move or remove them before you switch branches.\n")
                    append("Aborting")
                }
            )
        }
    }

    private fun carriedOver(
        baseline: Map<String, SnapshotEntry>,
        current: Map<String, DirCacheEntry>,
        affected: Set<String>,
        skipped: Set<String>
    ): List<String> {
        val result = ArrayList<String>()
        for ((path, entry) in current) {
            val key = foldPath(path)
            if (key in affected || key in skipped) continue
            val base = baseline[foldPath(path)]
            val staged = base == null || !sameSnapshot(base, entry)
            val local = workingTree.resolvePath(path) != null && !worktreeMatches(entry)
            when {
                staged && base == null -> result.add("A\t$path")
                staged || local -> result.add("M\t$path")
            }
        }
        return result
    }

    /**
     * Finds an untracked file that occupies [path]. A directory counts only when
     * it contains at least one file not present in the index; tracked files that
     * are being removed by the same checkout are not untracked, and ignored
     * untracked paths are overwritten like Git does.
     */
    private fun untrackedCollision(
        path: String,
        current: Map<String, DirCacheEntry>
    ): String? {
        val actual = workingTree.resolvePath(path) ?: return null
        if (!workTree.isDirectory(actual)) {
            if (foldPath(path) !in current && ignoreRules.isIgnored(path, isDirectory = false)) {
                return null
            }
            return path
        }
        val offending = listFilesUnder(actual).firstOrNull {
            foldPath(it) !in current && !ignoreRules.isIgnored(it, isDirectory = false)
        }
        return if (offending != null) path else null
    }

    private fun blockingAncestor(
        path: String,
        current: Map<String, DirCacheEntry>
    ): String? {
        var slash = path.indexOf('/')
        while (slash >= 0) {
            val ancestor = path.substring(0, slash)
            val actual = workingTree.resolvePath(ancestor)
            if (actual != null &&
                !workTree.isDirectory(actual) &&
                foldPath(ancestor) !in current &&
                !ignoreRules.isIgnored(ancestor, isDirectory = false)
            ) {
                return ancestor
            }
            slash = path.indexOf('/', slash + 1)
        }
        return null
    }

    /**
     * Clears a file, symlink, or directory that blocks writing [path].
     *
     * With [force], or for an explicit path checkout ([explicit]), any blocker
     * is removed. During a normal checkout the conflict checks have already
     * refused non-ignored untracked blockers, so ignored files and ignored
     * directory contents can be discarded here without losing user data.
     */
    private fun prepareWritePath(
        path: String,
        force: Boolean,
        explicit: Boolean = false
    ) {
        clearBlockingAncestors(path, allowReplace = force || explicit)

        if (!workTree.exists(path)) return
        if (workTree.isDirectory(path)) {
            when {
                force || explicit -> workTree.deleteRecursively(path)
                workTree.list(path).isEmpty() -> workTree.delete(path)
                containsOnlyIgnoredFiles(path) -> workTree.deleteRecursively(path)
                else -> throw WorktreeConflictException(
                    "error: unable to write '$path': directory is not empty\nAborting"
                )
            }
        } else if (workTree.isSymbolicLink(path)) {
            workTree.delete(path)
        }
    }

    /**
     * Creates the empty working-tree directory Git leaves behind for a gitlink
     * entry. Submodule contents are never initialised by checkout or clone.
     */
    private fun ensureGitlinkDirectory(path: String, allowReplace: Boolean) {
        clearBlockingAncestors(path, allowReplace)
        if (!workTree.exists(path)) {
            workTree.mkdirs(path)
            return
        }
        if (workTree.isDirectory(path)) return
        if (!allowReplace && !ignoreRules.isIgnored(path, isDirectory = false)) {
            throw WorktreeConflictException(
                "error: '$path' is in the way of the submodule directory\nAborting"
            )
        }
        WorktreeFiles.deletePath(workTree, path, recursive = true)
        workTree.mkdirs(path)
    }

    private fun clearBlockingAncestors(path: String, allowReplace: Boolean) {
        var slash = path.indexOf('/')
        while (slash >= 0) {
            val ancestor = path.substring(0, slash)
            if (workTree.exists(ancestor) && !workTree.isDirectory(ancestor)) {
                if (!allowReplace &&
                    !ignoreRules.isIgnored(ancestor, isDirectory = false)
                ) {
                    throw WorktreeConflictException(
                        "error: '$ancestor' is in the way of '$path'\nAborting"
                    )
                }
                WorktreeFiles.deletePath(workTree, ancestor, recursive = true)
            }
            slash = path.indexOf('/', slash + 1)
        }
    }

    /** True when every file below [directory] is ignored by an ignore rule. */
    private fun containsOnlyIgnoredFiles(directory: String): Boolean =
        listFilesUnder(directory).all {
            ignoreRules.isIgnored(it, isDirectory = false)
        }

    private fun listFilesUnder(directory: String): List<String> {
        val result = ArrayList<String>()
        fun visit(path: String) {
            val children = try {
                workTree.list(path)
            } catch (_: NoSuchFileException) {
                return
            }
            for (info in children) {
                val child = "$path/${info.name}"
                if (info.isDirectory) {
                    visit(child)
                } else {
                    result.add(child)
                }
            }
        }
        visit(directory)
        return result
    }

    private fun resolveTree(source: ObjectId): ObjectId {
        var current = source
        var depth = 0
        while (true) {
            val raw = objects.readRaw(current)
            when (raw.type) {
                ObjectType.TAG -> {
                    if (depth++ >= 64) throw IllegalArgumentException("tag chain is too deep at $source")
                    current = Tag.parse(raw.data).objectId
                }
                ObjectType.TREE -> return current
                ObjectType.COMMIT -> return Commit.parse(raw.data).tree
                else -> throw IllegalArgumentException(
                    "${source.name()} is a ${raw.type.label}, not a tree or commit"
                )
            }
        }
    }

    private fun sameSnapshot(left: SnapshotEntry?, right: SnapshotEntry?): Boolean =
        if (left == null || right == null) {
            left == null && right == null
        } else {
            left.mode == right.mode && left.id == right.id
        }

    private fun sameSnapshot(left: SnapshotEntry?, right: DirCacheEntry?): Boolean =
        if (left == null || right == null) {
            left == null && right == null
        } else {
            left.mode == right.mode && left.id == right.objectId
        }

    private fun sameSnapshot(left: DirCacheEntry?, right: TreeItem?): Boolean =
        if (left == null || right == null) {
            left == null && right == null
        } else {
            left.mode == right.mode && left.objectId == right.id
        }

    private fun sameSnapshot(left: SnapshotEntry?, right: TreeItem?): Boolean =
        if (left == null || right == null) {
            left == null && right == null
        } else {
            left.mode == right.mode && left.id == right.id
        }

    private class SnapshotEntry(
        val path: String,
        val mode: FileMode,
        val id: ObjectId,
        val pathBytes: ByteArray
    )

    private class PlannedWrite(val item: TreeItem, val data: ByteArray?)

    private class UpdatePlan(
        val currentIndex: DirCache,
        val policy: WorktreeUpdatePolicy,
        val target: Map<String, TreeItem>,
        val skipped: Set<String>,
        val affected: Set<String>,
        val removals: List<String>,
        val writes: List<PlannedWrite>,
        val caseRenames: List<Pair<String, String>>,
        val warnings: MutableList<String>,
        val carriedOverLocalChanges: List<String>,
        val mutationRoots: Set<String>,
        val attributes: GitAttributes
    ) {
        lateinit var result: WorktreeUpdateResult
    }

    private sealed interface RestoreAction {
        data object Delete : RestoreAction
        class Write(val item: TreeItem, val data: ByteArray?) : RestoreAction
    }

    private class RestorePlan(
        val actions: Map<String, RestoreAction>,
        val mutationRoots: Set<String>,
        val count: Int,
        val attributes: GitAttributes,
        val preserveIntentToAdd: Boolean,
        val preserveIndex: Boolean
    )

    private companion object {
        const val ATTRIBUTES_FILE = ".gitattributes"

        val PATH_COMPARATOR = Comparator<String> { left, right ->
            val a = left.encodeToByteArray()
            val b = right.encodeToByteArray()
            val common = minOf(a.size, b.size)
            var index = 0
            while (index < common) {
                val difference = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
                if (difference != 0) return@Comparator difference
                index++
            }
            a.size - b.size
        }
    }
}

/**
 * A successfully applied [WorktreeUpdater.updateToTreeWithRollback] that still
 * retains its pre-update snapshots.
 *
 * Exactly one of [commit] or [rollback] must be called. The transaction holds no
 * filesystem lock between those calls, so another process may still change the
 * repository before a rollback; the rollback restores the captured snapshot
 * byte-for-byte but does not detect such concurrent changes.
 */
class WorktreeUpdateTransaction internal constructor(
    private val repository: Repository,
    private val workTree: FileStore,
    val result: WorktreeUpdateResult,
    private val originalIndex: ByteArray?,
    private val snapshots: Map<String, WorktreeSnapshot>,
    private val mutationRoots: Set<String>
) {
    private var finished = false

    /** Accepts the applied update and releases the retained snapshots. */
    fun commit() {
        check(!finished) { "worktree update transaction is already finished" }
        finished = true
    }

    /**
     * Restores the exact original index bytes and working-tree contents.
     *
     * Both the index and the working tree are attempted even when one of them
     * fails. Returns human-readable errors; an empty list means the rollback
     * completed.
     */
    fun rollback(): List<String> {
        check(!finished) { "worktree update transaction is already finished" }
        finished = true
        val errors = ArrayList<String>()
        try {
            val current = repository.indexFile.readRaw()
            if (!bytesEqual(current, originalIndex)) {
                repository.indexFile.restoreRaw(originalIndex)
            }
        } catch (failure: Throwable) {
            errors.add(
                "unable to restore the index: " +
                    (failure.message ?: failure::class.simpleName ?: "unknown error")
            )
        }
        errors.addAll(
            WorktreeTransactions.rollback(workTree, snapshots, mutationRoots)
        )
        return errors
    }

    private fun bytesEqual(left: ByteArray?, right: ByteArray?): Boolean = when {
        left == null -> right == null
        right == null -> false
        else -> left.contentEquals(right)
    }
}
