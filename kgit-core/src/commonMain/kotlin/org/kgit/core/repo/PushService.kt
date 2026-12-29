package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.revwalk.MergeBase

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
                val name = spec.removePrefix("refs/heads/")
                addUpdate(null, name, force = true, displaySource = name)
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
                        addUpdate(null, destination, force = true, displaySource = null)
                    } else {
                        addUpdate(source, destination, force)
                    }
                } else {
                    val sourceRef = normalizeSource(spec)
                    val destination = sourceRef ?: spec
                    addUpdate(spec, destination, force)
                }
            }
        } else {
            val branch = local.headBranchName()
            if (branch == null) {
                stderr.add("fatal: You are not currently on a branch.")
                return PushResult(128, stdout, stderr)
            }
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
            addUpdate(branch, merge, options.force)
        }

        if (updates.isEmpty()) {
            return PushResult(if (stderr.isEmpty()) 0 else 1, stdout, stderr)
        }

        var rejected = false
        var changed = false
        var attempted = false
        val hints = ArrayList<String>()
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
                if (isCheckedOutTargetBranch(update.destinationRef)) {
                    stderr.add(
                        " ! [remote rejected] ${update.destinationDisplay} " +
                            "(branch is currently checked out)"
                    )
                    attempted = true
                    rejected = true
                    continue
                }
                attempted = true
                if (!options.dryRun) {
                    target.refDatabase.delete(update.destinationRef)
                    removeTracking(update)
                }
                changed = true
                if (!options.quiet) {
                    stderr.add(" - [deleted]         ${update.destinationDisplay}")
                }
                continue
            }

            val raw = local.objectDatabase.readRaw(sourceId)
            val isTagRef = update.destinationRef.startsWith("refs/tags/")
            if (!isTagRef && isCheckedOutTargetBranch(update.destinationRef)) {
                stderr.add(
                    " ! [remote rejected] ${update.sourceDisplay} -> " +
                        "${update.destinationDisplay} (branch is currently checked out)"
                )
                attempted = true
                rejected = true
                continue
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
            if (current != null && !isTagRef && !update.force) {
                val oldCommit = peelToCommit(current)
                val newCommit = peelToCommit(sourceId)
                if (oldCommit == null || newCommit == null ||
                    !MergeBase.isAncestor(local, oldCommit, newCommit)
                ) {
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
            }

            if (!options.dryRun) {
                copyObjects(sourceId)
                val expected = current ?: ObjectId.ZERO
                target.refDatabase.update(update.destinationRef, sourceId, expected)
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
            if (attempted && !options.quiet) stderr.add(0, "To $remoteUrl")
            return PushResult(1, stdout, stderr)
        }
        if (!attempted && !options.quiet) {
            stderr.add("Everything up-to-date")
        } else if (!options.quiet && attempted) {
            stderr.add(0, "To $remoteUrl")
        }
        return PushResult(0, stdout, stderr)
    }

    /** True when [ref] is a branch checked out in any worktree of the non-bare target. */
    private fun isCheckedOutTargetBranch(ref: String): Boolean {
        if (target.isBare || !ref.startsWith("refs/heads/")) return false
        val branch = ref.removePrefix("refs/heads/")
        return LinkedWorktree.branchInUse(target, branch) != null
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
        val branch = update.destinationRef.removePrefix("refs/heads/")
        val tracking = "refs/remotes/$remote/$branch"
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
        if (!update.destinationRef.startsWith("refs/heads/")) return
        val branch = update.destinationRef.removePrefix("refs/heads/")
        val tracking = "refs/remotes/$remote/$branch"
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
}
