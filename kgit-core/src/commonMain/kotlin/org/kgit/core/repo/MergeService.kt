package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.diff.MergeResult as FileMergeResult
import org.kgit.core.diff.ThreeWayMerge
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.objects.TreeItem
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.revwalk.RevisionParser
import org.kgit.core.worktree.StatusService
import org.kgit.core.worktree.TreeBuilder
import org.kgit.core.worktree.UntrackedFilesMode
import org.kgit.core.worktree.WorktreeConflictException
import org.kgit.core.worktree.WorktreeFiles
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
    /** False only for `--no-commit`, where the merge state is left in place. */
    val committed: Boolean = true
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

/** The two histories have no common ancestor. */
class UnrelatedHistoriesException :
    RuntimeException("refusing to merge unrelated histories")

/** Local state makes the merge unsafe to start. The message is user-facing. */
class MergeRefusedException(message: String) : RuntimeException(message)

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
 * Criss-cross histories can have several best merge bases. This implementation
 * deterministically uses the first (newest committer time, then object id) for
 * the tree merge; recursive base merging is intentionally left for a later
 * stage.
 */
class MergeService(private val repository: Repository) {
    private val objects = repository.objectDatabase
    private val workTree = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val state = MergeState(repository.gitDir)
    private val parser = RevisionParser(repository)
    private val contentMerge = ThreeWayMerge()
    private val commitBuilder = CommitBuilder(objects)

    /**
     * Merges [target] into the current branch.
     *
     * @param targetArg the spelling supplied by the user, used in reflog
     * messages (`merge <target>: ...`); defaults to the full object id.
     * @param targetLabel label for the `>>>>>>>` conflict marker; defaults to
     * [targetArg].
     * @param commit false for `--no-commit`; a clean three-way merge then leaves
     * `MERGE_HEAD`/`MERGE_MSG` for a later `commit`.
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
        commit: Boolean = true
    ): MergeResult {
        val targetName = targetArg ?: target.name()
        val label = targetLabel ?: targetName
        val targetCommitId = parser.peelToCommit(target, targetName)
        val targetCommit = readCommit(targetCommitId)
        val previousHead = repository.headCommitId()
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

        // Already up to date is safe even with other local modifications, and
        // Git does not write ORIG_HEAD or a reflog entry in that case.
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

        ensureClean()
        val canFastForward = MergeBase.isAncestor(repository, previousHead, targetCommitId)
        if (canFastForward && !noFf) {
            return fastForward(
                previousHead,
                targetCommitId,
                targetCommit.tree,
                targetName,
                committer
            )
        }
        if (ffOnly) throw MergeNotFastForwardException()

        val bases = MergeBase.findBest(repository, previousHead, targetCommitId)
        if (bases.isEmpty()) throw UnrelatedHistoriesException()
        val baseTree = readCommit(bases.first()).tree
        val baseItems = flatten(baseTree)
        val ourItems = flatten(headCommit.tree)
        val theirItems = flatten(targetCommit.tree)

        val autoMerging = ArrayList<String>()
        val warnings = ArrayList<String>()
        val keys = LinkedHashSet<PathKey>()
        keys.addAll(baseItems.keys)
        keys.addAll(ourItems.keys)
        keys.addAll(theirItems.keys)
        val sortedKeys = keys.sortedWith(PATH_ORDER)
        val outcomes = LinkedHashMap<PathKey, Outcome>()
        for (key in sortedKeys) {
            outcomes[key] = classify(
                key,
                baseItems[key],
                ourItems[key],
                theirItems[key],
                label,
                autoMerging
            )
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
        if (conflicts.isNotEmpty()) {
            preflightWrites(outcomes, ourItems)
            state.writeOrigHead(previousHead)
            val messageBytes = normalizeMergeMessage(message, targetCommitId)
            state.writeMergeFiles(targetCommitId, messageBytes)
            applyConflictOutcomes(outcomes, ourItems)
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
                committed = false
            )
        }

        val entries = ArrayList<DirCacheEntry>()
        for ((key, outcome) in outcomes) {
            when (outcome) {
                is Outcome.Clean -> entries.add(stageZeroEntry(outcome.item))
                is Outcome.Delete -> Unit
                is Outcome.Conflict -> error("conflicts were handled above")
            }
        }
        val mergedIndex = DirCache(entries)
        val mergedTree = TreeBuilder(objects).writeTree(mergedIndex)
        val messageBytes = normalizeMergeMessage(message, targetCommitId)
        val parents = listOf(previousHead, targetCommitId)

        state.writeOrigHead(previousHead)
        if (!commit) {
            val update = updateWorktree(mergedTree)
            warnings.addAll(update)
            state.writeMergeFiles(targetCommitId, messageBytes)
            return MergeResult(
                status = MergeStatus.MERGED,
                target = targetCommitId,
                previousHead = previousHead,
                newHead = previousHead,
                mergeCommit = null,
                tree = mergedTree,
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
            tree = mergedTree,
            parents = parents,
            author = author,
            committer = committer,
            messageBytes = messageBytes
        )
        val update = updateWorktree(mergedTree)
        warnings.addAll(update)
        warnings.addAll(
            HeadUpdater(repository).moveCurrent(
                mergeCommit,
                committer,
                "merge $targetName: Merge made by the 'ort' strategy."
            )
        )
        state.clearMergeFiles()
        return MergeResult(
            status = MergeStatus.MERGED,
            target = targetCommitId,
            previousHead = previousHead,
            newHead = mergeCommit,
            mergeCommit = mergeCommit,
            tree = mergedTree,
            parents = parents,
            conflicts = emptyList(),
            autoMerging = autoMerging,
            warnings = warnings,
            committed = true
        )
    }

    /**
     * Aborts the merge recorded by `MERGE_HEAD`, restoring `ORIG_HEAD` and
     * removing the merge state. The reflog entry is `reset: moving to
     * ORIG_HEAD`, as required for a recognisable abort.
     */
    fun abort(ident: PersonIdent = DEFAULT_IDENT): MergeAbortResult {
        if (!state.isMergeInProgress()) {
            throw IllegalStateException("There is no merge to abort (MERGE_HEAD missing).")
        }
        val orig = state.origHead()
            ?: throw IllegalStateException("ORIG_HEAD is missing; cannot abort the merge")
        val reset = ResetService(repository).reset(
            mode = ResetMode.HARD,
            target = orig,
            targetArg = "ORIG_HEAD",
            ident = ident
        )
        state.clearMergeFiles()
        return MergeAbortResult(
            restoredHead = orig,
            previousHead = reset.previousHead,
            warnings = reset.warnings
        )
    }

    private fun fastForward(
        previousHead: ObjectId,
        targetCommitId: ObjectId,
        targetTree: ObjectId,
        targetName: String,
        committer: PersonIdent
    ): MergeResult {
        val warnings = ArrayList<String>()
        state.writeOrigHead(previousHead)
        warnings.addAll(updateWorktree(targetTree))
        warnings.addAll(
            HeadUpdater(repository).moveCurrent(
                targetCommitId,
                committer,
                "merge $targetName: Fast-forward"
            )
        )
        state.clearMergeFiles()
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

    private fun updateWorktree(targetTree: ObjectId): List<String> {
        return try {
            WorktreeUpdater(repository).updateToTree(targetTree).warnings
        } catch (exception: WorktreeConflictException) {
            throw MergeRefusedException(exception.message ?: "unable to update the working tree")
        }
    }

    private fun unmergedIndexFailure(): MergeRefusedException = MergeRefusedException(
        buildString {
            append("error: Merging is not possible because you have unmerged files.\n")
            append("hint: Fix them up in the work tree, and then use 'git add/rm <file>'\n")
            append("hint: as appropriate to mark resolution and make a commit.\n")
            append("fatal: Exiting because of an unresolved conflict.")
        }
    )

    private fun ensureClean() {
        val status = StatusService(repository).compute(UntrackedFilesMode.NO)
        if (status.changed.isEmpty()) return
        if (status.unmerged.isNotEmpty()) {
            throw unmergedIndexFailure()
        }
        throw MergeRefusedException(
            buildString {
                append("error: Your local changes to the following files would be overwritten by merge:\n")
                for (entry in status.changed) append("\t").append(entry.path).append('\n')
                append("Please commit your changes or stash them before you merge.\n")
                append("Aborting")
            }
        )
    }

    private fun classify(
        key: PathKey,
        base: TreeItem?,
        ours: TreeItem?,
        theirs: TreeItem?,
        theirsLabel: String,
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
            return bothAdded(key, ours, theirs, theirsLabel, autoMerging)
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
        autoMerging: MutableList<String>
    ): Outcome {
        if (kind(ours.mode) == KIND_REGULAR && kind(theirs.mode) == KIND_REGULAR) {
            return mergeRegular(
                key,
                base = null,
                ours = ours,
                theirs = theirs,
                theirsLabel = theirsLabel,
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
        val result: FileMergeResult = contentMerge.merge(
            baseData,
            ourData,
            theirData,
            oursLabel = "HEAD",
            theirsLabel = theirsLabel
        )
        if (result.binary) {
            return conflict(
                key,
                if (conflictType == MergeConflictType.ADD_ADD) {
                    MergeConflictType.ADD_ADD
                } else {
                    MergeConflictType.BINARY
                },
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
     * Writes the working tree and conflict index under `index.lock`. Index
     * entries for paths outside the merge result are preserved byte-for-byte,
     * including their stat data.
     */
    private fun applyConflictOutcomes(
        outcomes: Map<PathKey, Outcome>,
        ourItems: Map<PathKey, TreeItem>
    ) {
        repository.indexFile.update { currentIndex ->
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

            val deletions = outcomes.entries
                .filter { (key, outcome) ->
                    key in affected && outcome is Outcome.Delete
                }
                .map { it.key }
                .sortedWith(PATH_ORDER.reversed())
            for (key in deletions) {
                WorktreeFiles.deletePath(workTree, key.path)
            }

            val stageZero = LinkedHashMap<PathKey, DirCacheEntry>()
            val conflictEntries = ArrayList<DirCacheEntry>()
            val orderedOutcomes = outcomes.entries.sortedWith(
                compareBy(PATH_ORDER) { it.key }
            )
            for ((key, outcome) in orderedOutcomes) {
                if (key !in affected) continue
                when (outcome) {
                    is Outcome.Clean -> {
                        val item = outcome.item
                        if (item.mode.isGitlink) {
                            stageZero[key] = DirCacheEntry(
                                pathBytes = item.pathBytes,
                                objectId = item.id,
                                mode = item.mode
                            )
                            continue
                        }
                        val data = readBlob(item.id)
                        prepareWritePath(item.path)
                        WorktreeFiles.writeFile(workTree, item.path, item.mode, data)
                        stageZero[key] = WorktreeFiles.indexEntry(
                            item,
                            workTree.lastModified(item.path),
                            workTree.size(item.path)
                        )
                    }
                    is Outcome.Delete -> Unit
                    is Outcome.Conflict -> {
                        when (val action = outcome.action) {
                            is WorktreeAction.Markers -> {
                                prepareWritePath(key.path)
                                WorktreeFiles.writeFile(
                                    workTree,
                                    key.path,
                                    action.mode,
                                    action.data
                                )
                            }
                            is WorktreeAction.Write -> {
                                if (!action.item.mode.isGitlink) {
                                    val data = readBlob(action.item.id)
                                    prepareWritePath(key.path)
                                    WorktreeFiles.writeFile(
                                        workTree,
                                        key.path,
                                        action.item.mode,
                                        data
                                    )
                                }
                            }
                            is WorktreeAction.Keep -> Unit
                        }
                        addStage(conflictEntries, outcome.base, 1)
                        addStage(conflictEntries, outcome.ours, 2)
                        addStage(conflictEntries, outcome.theirs, 3)
                    }
                }
            }

            val entries = ArrayList<DirCacheEntry>()
            for (entry in currentIndex.entries) {
                if (entry.stage == 0 && PathKey(entry.pathBytes) !in affected) {
                    entries.add(entry)
                }
            }
            entries.addAll(stageZero.values)
            entries.addAll(conflictEntries)
            DirCache(entries, currentIndex.version)
        }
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
        val result = LinkedHashMap<PathKey, TreeItem>()
        for (item in TreeFlattener(objects).flatten(tree)) {
            result[PathKey(item.pathBytes)] = item
        }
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

    private fun normalizeMergeMessage(message: String?, target: ObjectId): ByteArray {
        val text = message?.takeIf { it.isNotBlank() }
            ?: "Merge commit '${abbreviate(target)}'"
        return (text.trimEnd('\r', '\n') + "\n").encodeToByteArray()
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

    private fun same(left: TreeItem?, right: TreeItem?): Boolean =
        if (left == null || right == null) {
            left == null && right == null
        } else {
            left.mode == right.mode && left.id == right.id
        }

    private fun kind(mode: FileMode): Int = when {
        mode.isSymlink -> KIND_SYMLINK
        mode.isGitlink -> KIND_GITLINK
        else -> KIND_REGULAR
    }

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
