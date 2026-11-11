package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.revwalk.RevisionParser
import org.kgit.core.worktree.IndexBuilder
import org.kgit.core.worktree.StatusService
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

        when (mode) {
            ResetMode.SOFT -> {
                updater.verify(headState)
            }
            ResetMode.MIXED -> {
                // Publish the new index before moving the branch: an index lock
                // failure must leave HEAD and its reflog untouched.
                updater.verify(headState)
                val index = IndexBuilder.fromTree(objects, tree)
                repository.indexFile.update { index }
                if (repository.workTree != null) {
                    unstaged = StatusService(repository).compute().unstaged.map {
                        "${it.workTreeStatus}\t${it.path}"
                    }
                }
                warnings.addAll(
                    updater.moveCurrent(
                        commit,
                        ident,
                        "reset: moving to $targetArg",
                        expected = headState
                    )
                )
            }
            ResetMode.HARD -> {
                updater.verify(headState)
                val update = WorktreeUpdater(repository).updateToTree(
                    tree,
                    WorktreeUpdatePolicy(force = true)
                )
                updated = update.updated
                removed = update.removed
                warnings.addAll(update.warnings)
                warnings.addAll(
                    updater.moveCurrent(
                        commit,
                        ident,
                        "reset: moving to $targetArg",
                        expected = headState
                    )
                )
            }
        }

        if (mode == ResetMode.SOFT) {
            warnings.addAll(
                updater.moveCurrent(
                    commit,
                    ident,
                    "reset: moving to $targetArg",
                    expected = headState
                )
            )
        }

        // A successful reset always records the previous HEAD and concludes any
        // in-progress merge, so a later commit cannot inherit stale MERGE_HEAD
        // parents. Detached HEAD resets do the same.
        headState.headId?.let { mergeState.writeOrigHead(it) }
        mergeState.clearMergeFiles()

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
