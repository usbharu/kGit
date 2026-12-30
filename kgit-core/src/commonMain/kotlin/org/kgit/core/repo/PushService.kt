package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.worktree.StatusService
import org.kgit.core.worktree.WorktreeConflictException
import org.kgit.core.worktree.WorktreeUpdatePolicy
import org.kgit.core.worktree.WorktreeUpdateTransaction
import org.kgit.core.worktree.WorktreeUpdater

/** One requested push refspec. */
data class PushRefSpec(
    val source: String?,
    val destination: String,
    val force: Boolean = false
)

data class PushOptions(
    val remoteName: String?,
    val remoteUrl: String,
    val refspecs: List<String> = emptyList(),
    val all: Boolean = false,
    val tags: Boolean = false,
    val delete: Boolean = false,
    val force: Boolean = false,
    val dryRun: Boolean = false,
    val quiet: Boolean = false,
    val setUpstream: Boolean = false
)

data class PushResult(
    val exitCode: Int,
    val stdout: List<String>,
    val stderr: List<String>
)

/**
 * Pushes to a local repository. Only local filesystem remotes are supported;
 * network URLs are rejected by the CLI before this service is called.
 */
class PushService(
    private val local: Repository,
    private val target: Repository,
    private val remoteName: String?,
    private val remoteUrl: String,
    private val ident: PersonIdent
) {
    private data class Update(
        val sourceRef: String?,
        val destinationRef: String,
        val sourceId: ObjectId?,
        val force: Boolean,
        val sourceDisplay: String,
        val destinationDisplay: String
    )

    fun push(options: PushOptions): PushResult {
        val stderr = ArrayList<String>()
        val stdout = ArrayList<String>()
        val updates = ArrayList<Update>()
        var resolutionFailed = false

        fun normalizeSource(value: String): String? {
            if (value.startsWith("refs/")) {
                return if (local.refDatabase.resolve(value) != null) value else null
            }
            return listOf("refs/heads/$value", "refs/tags/$value")
                .firstOrNull { local.refDatabase.resolve(it) != null }
        }

        fun addUpdate(
            source: String?,
            destination: String,
            force: Boolean,
            displaySource: String? = null
        ) {
            val sourceRef = source?.let { normalizeSource(it) }
            if (source != null && sourceRef == null) {
                stderr.add("error: src refspec $source does not match any")
                return
            }
            val sourceId = sourceRef?.let { local.refDatabase.resolve(it) }
            val destinationRef = when {
                destination.startsWith("refs/") -> destination
                source == null -> {
                    // Deletions accept a short name from either namespace on
                    // the receiving repository, like Git's ref dwim.
                    val branchRef = "refs/heads/$destination"
                    val tagRef = "refs/tags/$destination"
                    val branchExists = target.refDatabase.resolve(branchRef) != null
                    val tagExists = target.refDatabase.resolve(tagRef) != null
                    if (branchExists && tagExists) {
                        stderr.add("error: dst refspec $destination matches more than one")
                        resolutionFailed = true
                        return
                    }
                    if (tagExists) tagRef else branchRef
                }
                sourceRef?.startsWith("refs/tags/") == true -> "refs/tags/$destination"
                else -> "refs/heads/$destination"
            }
            updates.add(
                Update(
                    sourceRef = sourceRef,
                    destinationRef = destinationRef,
                    sourceId = sourceId,
                    force = force,
                    sourceDisplay = displaySource ?: shortName(sourceRef ?: destinationRef),
                    destinationDisplay = shortName(destinationRef)
                )
            )
        }

        if (options.delete) {
            if (options.refspecs.isEmpty()) {
                stderr.add("fatal: --delete doesn't make sense without any refs")
                return PushResult(128, stdout, stderr)
            }
            for (spec in options.refspecs) {
                if ('*' in spec) {
                    val rendered = if (spec.startsWith(":")) spec else ":$spec"
                    stderr.add("fatal: invalid refspec '$rendered'")
                    return PushResult(128, stdout, stderr)
                }
                addUpdate(null, spec, force = true)
            }
        } else if (options.all) {
            for (ref in local.refDatabase.list("refs/heads/")) {
                addUpdate(ref.name, ref.name, options.force)
            }
        } else if (options.tags) {
            for (ref in local.refDatabase.list("refs/tags/")) {
                addUpdate(ref.name, ref.name, options.force)
            }
        } else if (options.refspecs.isNotEmpty()) {
            val localRefs = local.refDatabase.list("refs/").map { it.name }.sorted()
            for (raw in options.refspecs) {
                var spec = raw
                var force = options.force
                if (spec.startsWith("+")) {
                    force = true
                    spec = spec.drop(1)
                }
                val colon = spec.indexOf(':')
                if (colon >= 0) {
                    val source = spec.substring(0, colon)
                    val destination = spec.substring(colon + 1)
                    if (source.isEmpty()) {
                        if ('*' in destination) {
                            stderr.add("fatal: invalid refspec '$raw'")
                            return PushResult(128, stdout, stderr)
                        }
                        addUpdate(null, destination, force = true, displaySource = null)
                        continue
                    }
                    if (destination.isEmpty()) {
                        stderr.add("fatal: invalid refspec '$raw'")
                        return PushResult(128, stdout, stderr)
                    }
                    val wildcard = '*' in source || '*' in destination
                    if (wildcard) {
                        if (source.count { it == '*' } != 1 ||
                            destination.count { it == '*' } != 1
                        ) {
                            stderr.add("fatal: invalid refspec '$raw'")
                            return PushResult(128, stdout, stderr)
                        }
                        for (ref in localRefs) {
                            val mapped = mapWildcardRef(source, destination, ref) ?: continue
                            addUpdate(ref, mapped, force)
                        }
                    } else {
                        addUpdate(source, destination, force)
                    }
                } else if ('*' in spec) {
                    if (spec.count { it == '*' } != 1) {
                        stderr.add("fatal: invalid refspec '$raw'")
                        return PushResult(128, stdout, stderr)
                    }
                    for (ref in localRefs) {
                        val mapped = mapWildcardRef(spec, spec, ref) ?: continue
                        addUpdate(ref, mapped, force)
                    }
                } else {
                    val sourceRef = normalizeSource(spec)
                    val destination = sourceRef ?: spec
                    addUpdate(spec, destination, force)
                }
            }
        } else {
            val pushDefault = (local.config.getString("push", null, "default") ?: "simple")
                .lowercase()
            if (pushDefault == "matching") {
                val localHeads = local.refDatabase.list("refs/heads/")
                    .filter { it !is SymbolicRef }
                val remoteHeads = target.refDatabase.list("refs/heads/")
                    .filter { it !is SymbolicRef }
                    .map { it.name.removePrefix("refs/heads/") }
                    .toHashSet()
                if (localHeads.isNotEmpty() && remoteHeads.isEmpty()) {
                    stderr.add("No refs in common and none specified; doing nothing.")
                    stderr.add("Perhaps you should specify a branch.")
                    stderr.add("fatal: the remote end hung up unexpectedly")
                    stderr.add("error: failed to push some refs to '$remoteUrl'")
                    return PushResult(1, stdout, stderr)
                }
                for (ref in localHeads) {
                    if (ref.name.removePrefix("refs/heads/") in remoteHeads) {
                        addUpdate(ref.name, ref.name, options.force)
                    }
                }
            } else {
                val branch = local.headBranchName()
                if (branch == null) {
                    stderr.add("fatal: You are not currently on a branch.")
                    return PushResult(128, stdout, stderr)
                }
                if (pushDefault == "nothing") {
                    stderr.add(
                        "fatal: You didn't specify any refspecs to push, and " +
                            "push.default is \"nothing\"."
                    )
                    return PushResult(128, stdout, stderr)
                }
                if (pushDefault == "current") {
                    addUpdate(branch, "refs/heads/$branch", options.force)
                } else {
                    val configuredRemote = local.config.getString("branch", branch, "remote")
                    val merge = local.config.getString("branch", branch, "merge")
                    if (configuredRemote == null || merge == null) {
                        stderr.add("fatal: The current branch $branch has no upstream branch.")
                        stderr.add("To push the current branch and set the remote as upstream, use")
                        stderr.add("")
                        stderr.add("    git push --set-upstream $remoteName $branch")
                        stderr.add("")
                        stderr.add("To have this happen automatically for branches without a tracking")
                        stderr.add("upstream, see 'push.autoSetupRemote' in 'git help config'.")
                        stderr.add("")
                        return PushResult(128, stdout, stderr)
                    }
                    if (pushDefault == "simple" && merge != "refs/heads/$branch") {
                        val upstreamBranch = merge.removePrefix("refs/heads/")
                        val pushRemote = remoteName ?: configuredRemote
                        stderr.add("fatal: The upstream branch of your current branch does not match")
                        stderr.add("the name of your current branch.  To push to the upstream branch")
                        stderr.add("on the remote, use")
                        stderr.add("")
                        stderr.add("    git push $pushRemote HEAD:$upstreamBranch")
                        stderr.add("")
                        stderr.add("To push to the branch of the same name on the remote, use")
                        stderr.add("")
                        stderr.add("    git push $pushRemote HEAD")
                        stderr.add("")
                        stderr.add("To avoid automatically configuring an upstream branch when its name")
                        stderr.add("won't match the local branch, see option 'simple' of branch.autoSetupMerge")
                        stderr.add("in 'git help config'.")
                        stderr.add("")
                        return PushResult(128, stdout, stderr)
                    }
                    addUpdate(branch, merge, options.force)
                }
            }
        }

        if (resolutionFailed) {
            stderr.add("error: failed to push some refs to '$remoteUrl'")
            return PushResult(1, stdout, stderr)
        }

        if (updates.isEmpty()) {
            if (stderr.isEmpty()) {
                if (!options.quiet) stderr.add("Everything up-to-date")
                return PushResult(0, stdout, stderr)
            }
            return PushResult(1, stdout, stderr)
        }

        var rejected = false
        var changed = false
        var attempted = false
        val hints = ArrayList<String>()
        val remoteWarnings = ArrayList<String>()
        val denyCurrentBranch = parseDenyCurrentBranch(
            target.config.getString("receive", null, "denyCurrentBranch")
        )
        val denyDeleteCurrent = parseDenyAction(
            target.config.getString("receive", null, "denyDeleteCurrent")
        )
        val denyDeletes = parseConfigBoolean(
            target.config.getString("receive", null, "denyDeletes")
        ) ?: false
        val denyNonFastForwards = target.config.getBoolean(
            "receive",
            null,
            "denyNonFastForwards"
        ) ?: false
        for (update in updates) {
            val current = target.refDatabase.resolve(update.destinationRef)
            val sourceId = update.sourceId
            if (sourceId == null) {
                // Delete.
                if (current == null) {
                    stderr.add(
                        "error: unable to delete '${update.destinationDisplay}': " +
                            "remote ref does not exist"
                    )
                    rejected = true
                    continue
                }
                val isBranch = update.destinationRef.startsWith("refs/heads/")
                val checkedOut = isBranch &&
                    checkedOutTargetUse(update.destinationRef) != null
                if (checkedOut) {
                    when (denyCurrentBranch) {
                        DenyAction.IGNORE, DenyAction.UPDATE_INSTEAD -> Unit
                        DenyAction.WARN -> {
                            remoteWarnings.add("remote: warning: updating the current branch")
                        }
                        DenyAction.REFUSE -> {
                            stderr.add(
                                " ! [remote rejected] ${update.destinationDisplay} " +
                                    "(branch is currently checked out)"
                            )
                            attempted = true
                            rejected = true
                            continue
                        }
                    }
                }
                if (isBranch && denyDeletes) {
                    remoteWarnings.add(
                        "remote: error: denying ref deletion for ${update.destinationRef}"
                    )
                    stderr.add(
                        " ! [remote rejected] ${update.destinationDisplay} " +
                            "(deletion prohibited)"
                    )
                    attempted = true
                    rejected = true
                    continue
                }
                var warnDeleteCurrent = false
                if (checkedOut) {
                    when (denyDeleteCurrent) {
                        DenyAction.IGNORE -> Unit
                        DenyAction.WARN -> warnDeleteCurrent = true
                        DenyAction.REFUSE, DenyAction.UPDATE_INSTEAD -> {
                            remoteWarnings.add(
                                "remote: error: refusing to delete the current branch: " +
                                    update.destinationRef
                            )
                            stderr.add(
                                " ! [remote rejected] ${update.destinationDisplay} " +
                                    "(deletion of the current branch prohibited)"
                            )
                            attempted = true
                            rejected = true
                            continue
                        }
                    }
                }
                attempted = true
                if (!options.dryRun) {
                    target.refDatabase.delete(update.destinationRef)
                    removeTracking(update)
                }
                if (warnDeleteCurrent) {
                    remoteWarnings.add("remote: warning: deleting the current branch")
                }
                changed = true
                if (!options.quiet) {
                    stderr.add(" - [deleted]         ${update.destinationDisplay}")
                }
                continue
            }

            val raw = local.objectDatabase.readRaw(sourceId)
            val isTagRef = update.destinationRef.startsWith("refs/tags/")
            var updateInstead = false
            var warnCheckedOut = false
            if (!isTagRef) {
                val checkedOutUse = checkedOutTargetUse(update.destinationRef)
                if (checkedOutUse != null) {
                    when (denyCurrentBranch) {
                        DenyAction.IGNORE -> Unit
                        DenyAction.WARN -> warnCheckedOut = true
                        DenyAction.UPDATE_INSTEAD -> {
                            if (checkedOutUse.isCurrent) {
                                updateInstead = true
                            } else {
                                stderr.add(
                                    " ! [remote rejected] ${update.sourceDisplay} -> " +
                                        "${update.destinationDisplay} " +
                                        "(branch is currently checked out)"
                                )
                                attempted = true
                                rejected = true
                                continue
                            }
                        }
                        DenyAction.REFUSE -> {
                            stderr.add(
                                " ! [remote rejected] ${update.sourceDisplay} -> " +
                                    "${update.destinationDisplay} (branch is currently checked out)"
                            )
                            attempted = true
                            rejected = true
                            continue
                        }
                    }
                }
            }

            if (current != null && current == sourceId) {
                continue
            }
            attempted = true
            if (current != null && isTagRef && !update.force) {
                stderr.add(
                    " ! [rejected]        ${update.sourceDisplay} -> " +
                        "${update.destinationDisplay} (already exists)"
                )
                hints.add(
                    "hint: Updates were rejected because the tag already exists in the remote."
                )
                rejected = true
                continue
            }
            if (current != null && !isTagRef) {
                val oldCommit = peelToCommit(current)
                val newCommit = peelToCommit(sourceId)
                val fastForward = oldCommit != null && newCommit != null &&
                    MergeBase.isAncestor(local, oldCommit, newCommit)
                if (!update.force) {
                    if (!fastForward) {
                        stderr.add(
                            " ! [rejected]        ${update.sourceDisplay} -> " +
                                "${update.destinationDisplay} (non-fast-forward)"
                        )
                        hints.add(
                            "hint: Updates were rejected because the tip of your current branch is behind"
                        )
                        hints.add(
                            "hint: its remote counterpart. If you want to integrate the remote changes,"
                        )
                        hints.add("hint: use 'git pull' before pushing again.")
                        hints.add(
                            "hint: See the 'Note about fast-forwards' in 'git push --help' for details."
                        )
                        rejected = true
                        continue
                    }
                } else if (denyNonFastForwards && !fastForward) {
                    stderr.add(
                        " ! [remote rejected] ${update.sourceDisplay} -> " +
                            "${update.destinationDisplay} (non-fast-forward)"
                    )
                    rejected = true
                    continue
                }
            }

            if (!options.dryRun) {
                var worktreeTransaction: WorktreeUpdateTransaction? = null
                var objectsReady = false
                if (updateInstead) {
                    val targetTree = peelToCommit(sourceId)?.let { commitId ->
                        val commitRaw = local.objectDatabase.readRaw(commitId)
                        Commit.parse(commitRaw.data).tree
                    }
                    if (targetTree == null) {
                        stderr.add(
                            " ! [remote rejected] ${update.sourceDisplay} -> " +
                                "${update.destinationDisplay} " +
                                "(Could not update working tree to new HEAD)"
                        )
                        rejected = true
                        continue
                    }
                    val status = StatusService(target).compute()
                    val conflict = when {
                        status.unstaged.isNotEmpty() ->
                            "Working directory has unstaged changes"
                        status.staged.isNotEmpty() ->
                            "Working directory has staged changes"
                        else -> null
                    }
                    if (conflict != null) {
                        stderr.add(
                            " ! [remote rejected] ${update.sourceDisplay} -> " +
                                "${update.destinationDisplay} ($conflict)"
                        )
                        rejected = true
                        continue
                    }
                    copyObjects(sourceId)
                    objectsReady = true
                    try {
                        worktreeTransaction = WorktreeUpdater(target).updateToTreeWithRollback(
                            targetTree,
                            WorktreeUpdatePolicy(force = false)
                        )
                    } catch (_: WorktreeConflictException) {
                        stderr.add(
                            " ! [remote rejected] ${update.sourceDisplay} -> " +
                                "${update.destinationDisplay} " +
                                "(Could not update working tree to new HEAD)"
                        )
                        rejected = true
                        continue
                    }
                }
                if (!objectsReady) copyObjects(sourceId)
                val expected = current ?: ObjectId.ZERO
                try {
                    target.refDatabase.update(update.destinationRef, sourceId, expected)
                } catch (failure: Throwable) {
                    worktreeTransaction?.rollback()
                    throw failure
                }
                worktreeTransaction?.commit()
                if (warnCheckedOut) {
                    remoteWarnings.add("remote: warning: updating the current branch")
                }
                if (isTagRef) {
                    ReflogWriter(target.gitDir, target.config).append(
                        update.destinationRef,
                        expected,
                        sourceId,
                        ident,
                        "update by push"
                    )
                } else {
                    ReflogWriter(target.gitDir, target.config).append(
                        update.destinationRef,
                        expected,
                        sourceId,
                        ident,
                        "update by push"
                    )
                    updateTracking(update, sourceId)
                    if (options.setUpstream && update.sourceRef != null &&
                        update.sourceRef.startsWith("refs/heads/")
                    ) {
                        val branch = update.sourceRef.removePrefix("refs/heads/")
                        local.config.setString("branch", branch, "remote", remoteName ?: "origin")
                        local.config.setString("branch", branch, "merge", update.destinationRef)
                        local.saveConfig()
                        stdout.add(
                            "branch '$branch' set up to track " +
                                "'${remoteName ?: "origin"}/${update.destinationDisplay}'."
                        )
                    }
                }
            }
            changed = true
            if (!options.quiet) {
                val oldText = current?.let { abbreviate(local, it, 7) }
                val newText = abbreviate(local, sourceId, 7)
                when {
                    current == null && isTagRef ->
                        stderr.add(" * [new tag]         ${update.destinationDisplay} -> ${update.destinationDisplay}")
                    current == null ->
                        stderr.add(" * [new branch]      ${update.sourceDisplay} -> ${update.destinationDisplay}")
                    update.force && current != sourceId ->
                        stderr.add(
                            " + $oldText...$newText ${update.sourceDisplay} -> " +
                                "${update.destinationDisplay} (forced update)"
                        )
                    else ->
                        stderr.add(
                            "   $oldText..$newText  ${update.sourceDisplay} -> " +
                                update.destinationDisplay
                        )
                }
            }
        }

        if (rejected) {
            stderr.add("error: failed to push some refs to '$remoteUrl'")
            stderr.addAll(hints)
            if (attempted && !options.quiet) {
                stderr.add(0, "To $remoteUrl")
                for (warning in remoteWarnings.asReversed()) stderr.add(0, warning)
            }
            return PushResult(1, stdout, stderr)
        }
        if (!attempted && !options.quiet) {
            stderr.add("Everything up-to-date")
        } else if (!options.quiet && attempted) {
            stderr.add(0, "To $remoteUrl")
            for (warning in remoteWarnings.asReversed()) stderr.add(0, warning)
        }
        return PushResult(0, stdout, stderr)
    }

    /** Returns the worktree that has [ref] checked out, if any. */
    private fun checkedOutTargetUse(ref: String): WorktreeBranchUse? {
        if (target.isBare || !ref.startsWith("refs/heads/")) return null
        val branch = ref.removePrefix("refs/heads/")
        return LinkedWorktree.branchInUse(target, branch)
    }

    /** Maps one ref matched by a wildcard push refspec to its destination. */
    private fun mapWildcardRef(
        sourcePattern: String,
        destinationPattern: String,
        sourceRef: String
    ): String? {
        val star = sourcePattern.indexOf('*')
        if (star < 0) {
            return if (sourcePattern == sourceRef) destinationPattern else null
        }
        val prefix = sourcePattern.substring(0, star)
        val suffix = sourcePattern.substring(star + 1)
        if (sourceRef.length < prefix.length + suffix.length) return null
        if (!sourceRef.startsWith(prefix) || !sourceRef.endsWith(suffix)) return null
        val matched = sourceRef.substring(prefix.length, sourceRef.length - suffix.length)
        return destinationPattern.replace("*", matched)
    }

    private fun peelToCommit(id: ObjectId): ObjectId? {
        var current = id
        repeat(16) {
            if (!local.objectDatabase.has(current)) return null
            val raw = local.objectDatabase.readRaw(current)
            when (raw.type) {
                ObjectType.COMMIT -> return current
                ObjectType.TAG -> current = org.kgit.core.objects.Tag.parse(raw.data).objectId
                else -> return null
            }
        }
        return null
    }

    private fun copyObjects(root: ObjectId) {
        val reachable = Reachability(local).collect(setOf(root))
        for (id in reachable.sortedBy { it.name() }) {
            if (target.objectDatabase.has(id)) continue
            val raw = local.objectDatabase.readRaw(id)
            target.objectDatabase.insert(raw.type, raw.data)
        }
    }

    private fun updateTracking(update: Update, id: ObjectId) {
        val remote = remoteName ?: return
        if (remote == "." || !update.destinationRef.startsWith("refs/heads/")) return
        val tracking = RemoteTrackingRefs.resolve(local, remote, update.destinationRef) ?: return
        val old = local.refDatabase.resolve(tracking)
        local.refDatabase.update(tracking, id, old ?: ObjectId.ZERO)
        ReflogWriter(local.gitDir, local.config).append(
            tracking,
            old ?: ObjectId.ZERO,
            id,
            ident,
            "update by push"
        )
    }

    private fun removeTracking(update: Update) {
        val remote = remoteName ?: return
        if (remote == "." || !update.destinationRef.startsWith("refs/heads/")) return
        val tracking = RemoteTrackingRefs.resolve(local, remote, update.destinationRef) ?: return
        if (local.refDatabase.resolve(tracking) != null) {
            local.refDatabase.delete(tracking)
        }
    }

    private fun shortName(ref: String): String = when {
        ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
        ref.startsWith("refs/tags/") -> ref.removePrefix("refs/tags/")
        ref.startsWith("refs/remotes/") -> ref.removePrefix("refs/remotes/")
        else -> ref
    }

    private fun abbreviate(repository: Repository, id: ObjectId, length: Int): String {
        var current = maxOf(4, length)
        while (current < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, current)
            if (repository.objectDatabase.resolveAbbrev(prefix).size <= 1) return prefix
            current++
        }
        return id.name()
    }

    private enum class DenyAction {
        REFUSE,
        WARN,
        IGNORE,
        UPDATE_INSTEAD
    }

    private fun parseDenyCurrentBranch(raw: String?): DenyAction {
        if (raw == null) return DenyAction.REFUSE
        return when (raw.trim().lowercase()) {
            "ignore" -> DenyAction.IGNORE
            "warn" -> DenyAction.WARN
            "updateinstead" -> DenyAction.UPDATE_INSTEAD
            "refuse" -> DenyAction.REFUSE
            else -> if (parseConfigBoolean(raw) == false) {
                DenyAction.IGNORE
            } else {
                DenyAction.REFUSE
            }
        }
    }

    private fun parseDenyAction(raw: String?): DenyAction {
        if (raw == null) return DenyAction.REFUSE
        return when (raw.trim().lowercase()) {
            "ignore" -> DenyAction.IGNORE
            "warn" -> DenyAction.WARN
            "refuse" -> DenyAction.REFUSE
            else -> if (parseConfigBoolean(raw) == false) {
                DenyAction.IGNORE
            } else {
                DenyAction.REFUSE
            }
        }
    }

    private fun parseConfigBoolean(raw: String?): Boolean? {
        if (raw == null) return null
        return try {
            GitConfig.parseBooleanValue(raw)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
