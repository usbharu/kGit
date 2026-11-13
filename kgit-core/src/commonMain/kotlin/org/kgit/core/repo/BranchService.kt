package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.revwalk.RevisionParser
import org.kgit.core.util.WildMatch

/** Thrown when creating a branch whose ref already exists without `-f`. */
class BranchAlreadyExistsException(message: String) : RuntimeException(message)

/** Thrown when a branch name does not resolve. */
class BranchNotFoundException(message: String) : RuntimeException(message)

/** Thrown by `branch -d` when the branch tip is not reachable from HEAD. */
class BranchNotMergedException(
    val branchName: String,
    message: String = "the branch '$branchName' is not fully merged"
) : RuntimeException(message)

/** Thrown when an operation would modify or delete the checked-out branch. */
class BranchInUseException(
    val branchName: String,
    message: String
) : RuntimeException(message)

/** One branch shown by `branch`/`branch -a`. */
data class BranchInfo(
    /** Short local name, or `remotes/<name>` for a remote-tracking branch. */
    val name: String,
    val refName: String,
    val objectId: ObjectId,
    val current: Boolean,
    val remote: Boolean,
    /** For a remote-tracking symbolic ref (e.g. `origin/HEAD`), its short target. */
    val symbolicTarget: String? = null
)

/** Observable result of creating or force-updating a branch. */
data class BranchWriteResult(
    val name: String,
    val objectId: ObjectId,
    val previousId: ObjectId?,
    val forced: Boolean,
    val warnings: List<String> = emptyList()
)

/** Observable result of deleting a branch. */
data class BranchDeleteResult(
    val name: String,
    val objectId: ObjectId,
    val warnings: List<String> = emptyList()
)

/**
 * Local and remote-tracking branch listing and ref maintenance.
 *
 * Creation and deletion follow Git's ref rules: branch names are validated as
 * `refs/heads/<name>`, updates use an expected-old guard, and the checked-out
 * branch cannot be force-updated or deleted. `-d` checks reachability from HEAD
 * instead of merely comparing commit ids.
 */
class BranchService(private val repository: Repository) {
    private val refs = repository.refDatabase
    private val objects = repository.objectDatabase
    private val parser = RevisionParser(repository)

    /** Lists branches sorted by their displayed short name. */
    fun list(includeRemotes: Boolean = false, pattern: String? = null): List<BranchInfo> {
        val current = repository.headBranchName()
        val locals = ArrayList<BranchInfo>()
        for (ref in refs.list("refs/heads/")) {
            val id = refs.resolve(ref.name) ?: continue
            val name = ref.name.removePrefix("refs/heads/")
            if (!matches(pattern, name)) continue
            locals.add(BranchInfo(name, ref.name, id, name == current, remote = false))
        }
        val sortedLocals = locals.sortedWith { left, right ->
            compareRefNames(left.name, right.name)
        }
        if (!includeRemotes) return sortedLocals

        val remotes = ArrayList<BranchInfo>()
        for (ref in refs.list("refs/remotes/")) {
            val id = refs.resolve(ref.name) ?: continue
            val short = ref.name.removePrefix("refs/remotes/")
            val display = "remotes/$short"
            if (!matches(pattern, short) && !matches(pattern, display)) continue
            val target = (refs.get(ref.name) as? SymbolicRef)?.target
                ?.removePrefix("refs/remotes/")
            remotes.add(
                BranchInfo(
                    display,
                    ref.name,
                    id,
                    current = false,
                    remote = true,
                    symbolicTarget = target
                )
            )
        }
        val sortedRemotes = remotes.sortedWith { left, right ->
            compareRefNames(left.name, right.name)
        }
        return sortedLocals + sortedRemotes
    }

    /**
     * Creates or force-updates `refs/heads/[name]` at [startPoint].
     *
     * [startPoint] defaults to `HEAD`. When it is omitted, the reflog wording
     * uses the current branch name (Git's `branch: Created from main`) rather
     * than the literal `HEAD`.
     */
    fun create(
        name: String,
        startPoint: String? = null,
        force: Boolean = false,
        ident: PersonIdent = DEFAULT_IDENT
    ): BranchWriteResult {
        val refName = "refs/heads/$name"
        if (!refs.isValidRefName(refName)) {
            throw IllegalArgumentException("'$name' is not a valid branch name")
        }
        val startDisplay = startPoint ?: repository.headBranchName() ?: "HEAD"
        val target = try {
            parser.resolveCommit(startPoint ?: "HEAD")
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException(
                "not a valid object name: '$startDisplay' (${exception.message})",
                exception
            )
        }
        val previous = refs.resolve(refName)
        if (previous != null && !force) {
            throw BranchAlreadyExistsException("a branch named '$name' already exists")
        }
        if (previous != null && force && repository.headBranchName() == name) {
            throw BranchInUseException(
                name,
                "cannot force update the branch '$name' used by worktree"
            )
        }

        val warnings = ArrayList<String>()
        refs.update(refName, target, previous ?: ObjectId.ZERO)
        val message = if (previous == null) {
            "branch: Created from $startDisplay"
        } else {
            "branch: Reset to $startDisplay"
        }
        try {
            ReflogWriter(repository.gitDir, repository.config).append(
                refName,
                previous ?: ObjectId.ZERO,
                target,
                ident,
                message
            )
        } catch (exception: Throwable) {
            warnings.add(
                "unable to update reflog for $refName: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
        }
        return BranchWriteResult(name, target, previous, previous != null, warnings)
    }

    /**
     * Deletes a branch after checking that it is reachable from its configured
     * upstream when `branch.<name>.remote`/`branch.<name>.merge` exist, or from
     * `HEAD` otherwise. The checked-out branch is refused even with force.
     */
    fun delete(name: String, force: Boolean = false): BranchDeleteResult {
        if (repository.headBranchName() == name) {
            throw BranchInUseException(
                name,
                "cannot delete branch '$name' used by worktree"
            )
        }
        val refName = "refs/heads/$name"
        val target = refs.resolve(refName)
            ?: throw BranchNotFoundException("branch '$name' not found")
        val warnings = ArrayList<String>()
        if (!force) {
            val tip = peelCommit(target, name)
            val head = repository.headCommitId()
            val remote = repository.config.getString("branch", name, "remote")
            val merge = repository.config.getString("branch", name, "merge")
            if (remote != null && merge != null) {
                val upstreamRef = when {
                    remote == "." -> merge
                    else -> "refs/remotes/$remote/" +
                        merge.removePrefix("refs/heads/")
                }
                val upstream = refs.resolve(upstreamRef)
                if (upstream == null) {
                    // Git falls back to HEAD when the configured upstream ref no
                    // longer exists (for example after pruning a remote).
                    val merged = head != null && isAncestor(tip, head)
                    if (!merged) throw BranchNotMergedException(name)
                } else {
                    val mergedToUpstream = isAncestor(tip, upstream)
                    if (!mergedToUpstream) throw BranchNotMergedException(name)
                    if (head == null || !isAncestor(tip, head)) {
                        warnings.add(
                            "deleting branch '$name' that has been merged to\n" +
                                "         '$upstreamRef', but not yet merged to HEAD"
                        )
                    }
                }
            } else {
                val merged = head != null && isAncestor(tip, head)
                if (!merged) throw BranchNotMergedException(name)
            }
        }
        refs.delete(refName, target)
        try {
            if (repository.gitDir.isFile("logs/$refName")) {
                repository.gitDir.delete("logs/$refName")
            }
        } catch (_: Exception) {
            // A stale reflog is harmless; the branch itself is gone.
        }
        return BranchDeleteResult(name, target, warnings)
    }

    /** Observable result of renaming a branch. */
    data class BranchRenameResult(
        val oldName: String,
        val newName: String,
        val objectId: ObjectId,
        val warnings: List<String> = emptyList()
    )

    /**
     * Renames `refs/heads/[oldName]` (or the current branch when omitted) to
     * [newName]. A destination that is the same ref is a no-op; any other
     * existing destination requires [force], matching `branch -m`/`-M`.
     */
    fun rename(
        oldName: String?,
        newName: String,
        force: Boolean = false,
        ident: PersonIdent = DEFAULT_IDENT
    ): BranchRenameResult {
        val source = oldName ?: repository.headBranchName()
            ?: throw BranchNotFoundException("cannot rename the current branch")
        val oldRef = "refs/heads/$source"
        val newRef = "refs/heads/$newName"
        if (!refs.isValidRefName(newRef)) {
            throw IllegalArgumentException("'$newName' is not a valid branch name")
        }
        val target = refs.resolve(oldRef)
            ?: throw BranchNotFoundException("branch '$source' not found")
        if (oldRef == newRef) {
            return BranchRenameResult(source, newName, target)
        }
        // Git refuses to overwrite the branch HEAD is on, even with -M: the
        // old commit would become unreachable while the worktree stays put.
        if (repository.headBranchName() == newName) {
            throw BranchInUseException(
                newName,
                "cannot force update the branch '$newName' used by worktree"
            )
        }
        val previous = refs.resolve(newRef)
        if (previous != null && !force) {
            throw BranchAlreadyExistsException("a branch named '$newName' already exists")
        }
        val wasCurrent = repository.headBranchName() == source
        val warnings = ArrayList<String>()
        val reflog = ReflogWriter(repository.gitDir, repository.config)
        val oldLogPath = "logs/$oldRef"
        val newLogPath = "logs/$newRef"
        // refs.delete() removes the source reflog together with the ref, so the
        // outgoing log has to be captured before the ref updates below.
        var oldLogAvailable = true
        val oldLog = try {
            if (repository.gitDir.isFile(oldLogPath)) {
                repository.gitDir.read(oldLogPath)
            } else {
                null
            }
        } catch (exception: Throwable) {
            oldLogAvailable = false
            warnings.add(
                "unable to read reflog for $oldRef: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
            null
        }
        refs.update(newRef, target, previous ?: ObjectId.ZERO)
        refs.delete(oldRef, target)
        if (wasCurrent) refs.setHeadSymbolic(newRef)
        if (oldLogAvailable) {
            try {
                // Git replaces the destination reflog with the source reflog, so
                // the rename does not leave the overwritten branch's history
                // behind. write() publishes atomically; a missing source log
                // removes the destination log instead.
                if (oldLog != null) {
                    repository.gitDir.write(newLogPath, oldLog)
                } else if (repository.gitDir.isFile(newLogPath)) {
                    repository.gitDir.delete(newLogPath)
                }
            } catch (exception: Throwable) {
                warnings.add(
                    "unable to move reflog for $oldRef to $newRef: " +
                        (exception.message ?: exception::class.simpleName ?: "unknown error")
                )
            }
        }
        val message = "Branch: renamed $oldRef to $newRef"
        try {
            reflog.append(newRef, target, target, ident, message)
        } catch (exception: Throwable) {
            warnings.add(
                "unable to update reflog for $newRef: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
        }
        if (wasCurrent) {
            // Git records the old tip disappearing and the same tip reappearing
            // under the new name in HEAD's reflog.
            try {
                reflog.append("HEAD", target, ObjectId.ZERO, ident, message)
                reflog.append("HEAD", ObjectId.ZERO, target, ident, message)
            } catch (exception: Throwable) {
                warnings.add(
                    "unable to update reflog for HEAD: " +
                        (exception.message ?: exception::class.simpleName ?: "unknown error")
                )
            }
        }
        return BranchRenameResult(source, newName, target, warnings)
    }

    /** Returns true when [ancestor] is reachable from [descendant]. */
    fun isAncestor(ancestor: ObjectId, descendant: ObjectId): Boolean {
        val pending = ArrayDeque<ObjectId>()
        val seen = HashSet<ObjectId>()
        pending.addLast(descendant)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id == ancestor) return true
            if (!seen.add(id)) continue
            val raw = try {
                objects.readRaw(id)
            } catch (_: Exception) {
                continue
            }
            if (raw.type != ObjectType.COMMIT) continue
            for (parent in Commit.parse(raw.data).parents) {
                if (parent !in seen) pending.addLast(parent)
            }
        }
        return false
    }

    private fun peelCommit(id: ObjectId, context: String): ObjectId =
        parser.peelToCommit(id, context)

    private fun matches(pattern: String?, value: String): Boolean =
        pattern == null || WildMatch.matches(pattern, value)

    private fun compareRefNames(left: String, right: String): Int {
        val a = left.encodeToByteArray()
        val b = right.encodeToByteArray()
        val common = minOf(a.size, b.size)
        var index = 0
        while (index < common) {
            val difference = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
            if (difference != 0) return difference
            index++
        }
        return a.size - b.size
    }

    private companion object {
        val DEFAULT_IDENT = PersonIdent("kGit", "kgit@localhost", 0, 0)
    }
}
