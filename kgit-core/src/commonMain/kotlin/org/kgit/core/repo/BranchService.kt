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

/**
 * Resolves local remote-tracking refs by reversing a remote's configured
 * `remote.<name>.fetch` refspecs.
 *
 * Git does not require tracking refs to live under
 * `refs/remotes/<remote>/<branch>`: the fetch refspec may map any source
 * pattern to any local namespace (for example a wildcard heads mapping into
 * `refs/remotes/origin/mirror/`). Upstream lookup and push tracking updates
 * therefore ask this helper instead of constructing the conventional name.
 */
internal object RemoteTrackingRefs {
    /** Maps a remote ref such as `refs/heads/main` to its local tracking ref. */
    fun resolve(repository: Repository, remote: String, remoteRef: String): String? {
        if (remote == ".") return remoteRef
        for (raw in repository.config.getAll("remote", remote, "fetch")) {
            if (raw.startsWith("^")) continue
            val spec = raw.removePrefix("+")
            val colon = spec.indexOf(':')
            if (colon < 0) continue
            val sourcePattern = spec.substring(0, colon)
            val destinationPattern = spec.substring(colon + 1)
            if (sourcePattern.isEmpty() || destinationPattern.isEmpty()) continue
            mapRefspec(sourcePattern, destinationPattern, remoteRef)?.let { return it }
        }
        return null
    }

    private fun mapRefspec(
        sourcePattern: String,
        destinationPattern: String,
        ref: String
    ): String? {
        val star = sourcePattern.indexOf('*')
        if (star < 0) return if (sourcePattern == ref) destinationPattern else null
        val prefix = sourcePattern.substring(0, star)
        val suffix = sourcePattern.substring(star + 1)
        if (ref.length < prefix.length + suffix.length) return null
        if (!ref.startsWith(prefix) || !ref.endsWith(suffix)) return null
        val matched = ref.substring(prefix.length, ref.length - suffix.length)
        return destinationPattern.replace("*", matched)
    }
}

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
        val detached = if (current == null) detachedHead(pattern) else null
        if (!includeRemotes) return listOfNotNull(detached) + sortedLocals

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
        return listOfNotNull(detached) + sortedLocals + sortedRemotes
    }

    /**
     * Builds Git's pseudo-entry for a detached HEAD, e.g.
     * `(HEAD detached at v1)` or `(HEAD detached from 1234abc)`.
     *
     * Git matches the list pattern against the literal name `HEAD` for this
     * entry, not against the whole parenthesized description. The most recent
     * checkout entry supplies both the detach point and its display name: HEAD
     * still at that point is "at", and a later commit/reset is "from". Without
     * a checkout entry (for example after reflog expiry) Git prints
     * `(no branch)`.
     */
    private fun detachedHead(pattern: String?): BranchInfo? {
        val head = repository.headCommitId() ?: return null
        if (pattern != null && !matches(pattern, "HEAD")) return null
        val reflog = ReflogWriter(repository.gitDir, repository.config).read("HEAD")
            ?.lineSequence()
            ?.filter { it.isNotBlank() }
            ?.toList()
            .orEmpty()
        val lastCheckout = reflog.asReversed()
            .firstOrNull { it.substringAfter('\t', "").startsWith("checkout: moving from ") }
            // Git prints `(no branch)` when the reflog cannot describe the
            // detach point (for example after reflog expiry by `gc`).
            ?: return BranchInfo(
                name = "(no branch)",
                refName = "HEAD",
                objectId = head,
                current = true,
                remote = false
            )
        val message = lastCheckout.substringAfter('\t', "")
        val target = checkoutTarget(message)
        val detachedAt = reflogNewId(lastCheckout)
            ?: return BranchInfo(
                name = "(no branch)",
                refName = "HEAD",
                objectId = head,
                current = true,
                remote = false
            )
        val display = if (detachedAt == head) {
            // HEAD may have moved away and come back (for example a reset to
            // the branch we detached from); Git still calls that "at".
            "at " + describeTarget(head, target)
        } else {
            "from " + describeTarget(detachedAt, target)
        }
        return BranchInfo(
            name = "(HEAD detached $display)",
            refName = "HEAD",
            objectId = head,
            current = true,
            remote = false
        )
    }

    private fun reflogNewId(line: String): ObjectId? =
        line.split(' ').getOrNull(1)?.let(ObjectId::fromHexOrNull)

    private fun checkoutTarget(message: String): String? {
        val rest = message.removePrefix("checkout: moving from ")
        val marker = rest.indexOf(" to ")
        if (marker < 0) return null
        return rest.substring(marker + 4).takeIf { it.isNotEmpty() }
    }

    private fun describeTarget(id: ObjectId, target: String?): String {
        if (target != null) {
            // The checkout target decides the label: `checkout v1` shows the
            // tag, `checkout main` shows refs/heads/main, and `checkout main~1`
            // shows the abbreviated commit even when a tag points there.
            if (isExactTagTarget(target, id)) {
                return target.removePrefix("refs/tags/")
            }
            val branchName = target.removePrefix("refs/heads/")
            if ((target.startsWith("refs/heads/") || isPlainRefName(target)) &&
                refs.resolve("refs/heads/$branchName") == id
            ) {
                return "refs/heads/$branchName"
            }
        }
        return abbreviate(id)
    }
    private fun isExactTagTarget(target: String, id: ObjectId): Boolean {
        val name = target.removePrefix("refs/tags/")
        if (name.contains('^') || name.contains('~') || name.contains('@') ||
            name.contains(':') || name.isEmpty()
        ) {
            return false
        }
        val tagId = refs.resolve("refs/tags/$name") ?: return false
        return runCatching { parser.peelToCommit(tagId) }.getOrNull() == id
    }

    private fun isPlainRefName(target: String): Boolean =
        target.isNotEmpty() &&
            !target.contains('^') && !target.contains('~') &&
            !target.contains('@') && !target.contains(':')

    private fun abbreviate(id: ObjectId): String {
        val configured = runCatching {
            repository.config.getInt("core", null, "abbrev")
        }.getOrNull() ?: 7
        var length = maxOf(4, minOf(configured, ObjectId.HEX_CHARS))
        while (length < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, length)
            if (objects.resolveAbbrev(prefix).size <= 1) return prefix
            length++
        }
        return id.name()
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
        if (previous != null && force) {
            val inUse = LinkedWorktree.branchInUse(repository, name)
            if (inUse != null) {
                throw BranchInUseException(
                    name,
                    "cannot force update the branch '$name' used by worktree" +
                        worktreeLocation(inUse)
                )
            }
        }

        val warnings = ArrayList<String>()
        refs.update(refName, target, previous ?: ObjectId.ZERO)
        // A forced update to the same commit does not append a reflog entry.
        if (previous != target) {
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
        }
        return BranchWriteResult(name, target, previous, previous != null, warnings)
    }

    /**
     * Deletes a branch after checking that it is reachable from its configured
     * upstream when `branch.<name>.remote`/`branch.<name>.merge` exist, or from
     * `HEAD` otherwise. The checked-out branch is refused even with force.
     */
    fun delete(name: String, force: Boolean = false): BranchDeleteResult {
        if (LinkedWorktree.branchInUse(repository, name) != null) {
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
                val upstreamRef = if (remote == ".") {
                    merge
                } else {
                    RemoteTrackingRefs.resolve(repository, remote, merge)
                }
                val upstream = upstreamRef?.let { refs.resolve(it) }
                if (upstreamRef == null || upstream == null) {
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
        val previous = refs.resolve(newRef)
        if (previous != null && !force) {
            throw BranchAlreadyExistsException("a branch named '$newName' already exists")
        }
        // Git refuses to overwrite a branch checked out in any worktree, even
        // with -M: the old commit would become unreachable while the worktree
        // stays put.
        val destinationUse = LinkedWorktree.branchInUse(repository, newName)
        if (destinationUse != null) {
            throw BranchInUseException(
                newName,
                "cannot force update the branch '$newName' used by worktree" +
                    worktreeLocation(destinationUse)
            )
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
        LinkedWorktree.retargetBranchHead(repository.commonDir, oldRef, newRef)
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

    private fun worktreeLocation(use: WorktreeBranchUse): String =
        use.worktreePath?.let { " at '$it'" } ?: ""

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
