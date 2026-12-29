package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.worktree.WorktreeUpdatePolicy
import org.kgit.core.worktree.WorktreeUpdater

/**
 * Result of a local clone.
 *
 * @property repository the newly initialized target repository.
 * @property headCommitId commit checked out (or pointed at by a bare clone), or
 * `null` for an empty source.
 * @property headBranch target branch name when HEAD is attached, otherwise
 * `null` for a detached clone.
 * @property copiedObjects number of reachable objects copied.
 * @property copiedRefs number of target refs created: the local head branch (or
 * all heads for a bare clone), tags, and any `refs/remotes/origin/...` tracking
 * refs.
 * @property checkoutUpdated files written to the target working tree.
 */
data class CloneResult(
    val repository: Repository,
    val headCommitId: ObjectId?,
    val headBranch: String?,
    val copiedObjects: Int,
    val copiedRefs: Int,
    val checkoutUpdated: Int,
    val bare: Boolean
)

/**
 * Thrown when a non-owned clone destination fails after partial writes.
 *
 * The destination is deliberately left in place so this service never deletes
 * files it cannot prove it owns. [partialContents] lists the top-level entries
 * observed when the failure was reported.
 */
class CloneDestinationNotOwnedException(
    message: String,
    cause: Throwable,
    val partialContents: List<String>
) : RuntimeException(message, cause)

/**
 * Clones a repository from a local source using kGit's object/ref APIs.
 *
 * Only committed history is copied: the source's heads and tags plus `HEAD` are
 * the roots, never its index, reflogs, custom refs, or `refs/remotes/...`. Objects
 * are read in their raw form (loose or packed) and inserted into the target as
 * loose objects, so the source may have been garbage-collected into packs.
 *
 * When the source is shallow, the target gets a matching `<gitDir>/shallow`
 * file for every copied boundary commit. The parents beyond that boundary are
 * not present in the source and are not requested, so both Git and kGit can
 * walk the cloned history and `git fsck` accepts the result.
 *
 * A non-bare target mirrors Git's local clone layout:
 *
 * - only the source `HEAD` branch becomes a local branch (a detached source is
 *   attached to the configured default branch when it points at the same
 *   commit, otherwise to the alphabetically first branch at that commit, when
 *   one exists);
 * - every source head becomes `refs/remotes/origin/<name>` and `origin/HEAD`
 *   points at the same branch as the target `HEAD`;
 * - tags are copied verbatim and source `refs/remotes/...` are not copied;
 * - `remote.origin`, `branch.<head>`, the worktree and the index are created.
 *
 * A bare clone copies source heads as local heads and copies tags, with no
 * worktree, index, tracking refs, or reflogs. In both modes the target `HEAD`
 * follows the source `HEAD`, detaching when no matching branch exists.
 *
 * The destination must be empty. Cleanup follows an explicit ownership contract:
 * with [ownsDestination] `false` (the default), a failure leaves partial contents
 * untouched and throws [CloneDestinationNotOwnedException]; with `true`, the
 * caller promises exclusive ownership of both stores, and every path under them
 * is removed on failure. The CLI always builds in a private sibling directory and
 * passes `true`; other callers must not use `true` for a shared destination.
 */
class CloneService(
    private val source: Repository,
    private val targetGitDir: FileStore,
    private val targetWorkTree: FileStore?,
    private val bare: Boolean,
    private val sourceUrl: String,
    private val ident: PersonIdent = PersonIdent("kGit", "kgit@localhost", 0, 0),
    val ownsDestination: Boolean = false,
    private val requestedBranch: String? = null,
    private val noCheckout: Boolean = false,
    private val defaultBranch: String? = null
) {
    init {
        require(sourceUrl.isNotEmpty()) { "source URL must not be empty" }
        require(
            (!sourceUrl.contains("://") || sourceUrl.startsWith("file://")) &&
                !sourceUrl.startsWith("git@")
        ) {
            "local clone requires a filesystem path or file:// URL: $sourceUrl"
        }
        require(bare == (targetWorkTree == null)) {
            "bare clones must not have a working tree, and non-bare clones require one"
        }
    }

    /** Performs the clone. */
    fun clone(): CloneResult {
        ensureTargetEmpty()

        try {
            val sourceHead = source.refDatabase.head()
            val sourceHeadId = source.refDatabase.resolve("HEAD")
            val sourceRefs = readSourceRefs()
            val sourceHeadBranch = (sourceHead as? SymbolicRef)
                ?.target
                ?.takeIf { it.startsWith("refs/heads/") }
                ?.removePrefix("refs/heads/")
                ?.takeIf { isValidBranch(it) }
            val matchingBranch = if (sourceHead is DirectRef) {
                val matches = sourceRefs.heads.entries
                    .filter { it.value == sourceHead.objectId }
                val preferred = defaultBranch ?: LEGACY_DEFAULT_BRANCH
                (matches.firstOrNull { it.key == preferred }
                    ?: matches.sortedBy { it.key }.firstOrNull())?.key
            } else {
                null
            }
            val sourceDefaultBranch = when (sourceHead) {
                is SymbolicRef -> sourceHeadBranch
                is DirectRef -> matchingBranch
                null -> sourceHeadBranch
            }
            var finalHeadBranch: String? = sourceDefaultBranch
            var detachedHeadTarget: ObjectId? = null
            if (requestedBranch != null) {
                if (sourceRefs.heads.containsKey(requestedBranch)) {
                    finalHeadBranch = requestedBranch
                } else {
                    val tagId = sourceRefs.tags[requestedBranch]
                    if (tagId == null) {
                        throw IllegalArgumentException(
                            "Remote branch '$requestedBranch' not found in upstream origin"
                        )
                    }
                    // `clone -b <tag>` detaches HEAD at the tag's peeled commit.
                    finalHeadBranch = null
                    detachedHeadTarget = peelTagToCommit(tagId, requestedBranch)
                }
            }
            // `origin/HEAD` follows the source's HEAD branch even when `-b`
            // checks out another branch or a tag, as Git does.
            val trackingHeadBranch = sourceDefaultBranch
            val initialBranch = finalHeadBranch
                ?: sourceHeadBranch
                ?: defaultBranch
                ?: DEFAULT_BRANCH

            val target = Repository.init(
                gitDir = targetGitDir,
                workTree = targetWorkTree,
                initialBranch = initialBranch
            )

            val roots = LinkedHashSet<ObjectId>()
            roots.addAll(sourceRefs.heads.values)
            roots.addAll(sourceRefs.tags.values)
            sourceHeadId?.let { roots.add(it) }
            val reachable = Reachability(source).collect(roots)
            for (id in reachable.sortedBy { it.name() }) {
                val raw = source.objectDatabase.readRaw(id)
                if (raw.id != id) {
                    throw CorruptObjectException(
                        "source returned ${raw.id.name()} while copying object ${id.name()}"
                    )
                }
                target.objectDatabase.insert(raw.type, raw.data)
            }
            copyShallowBoundaries(reachable)

            var copiedRefs = 0
            if (!bare) {
                if (finalHeadBranch != null && sourceRefs.heads.containsKey(finalHeadBranch)) {
                    target.refDatabase.update(
                        "refs/heads/$finalHeadBranch",
                        sourceRefs.heads.getValue(finalHeadBranch),
                        ObjectId.ZERO
                    )
                    copiedRefs++
                }
                copiedRefs += createOriginTrackingRefs(
                    target,
                    sourceRefs.heads,
                    trackingHeadBranch
                )
            } else {
                for ((branch, id) in sourceRefs.heads.entries.sortedBy { it.key }) {
                    target.refDatabase.update("refs/heads/$branch", id, ObjectId.ZERO)
                    copiedRefs++
                }
            }
            for ((tag, id) in sourceRefs.tags.entries.sortedBy { it.key }) {
                target.refDatabase.update("refs/tags/$tag", id, ObjectId.ZERO)
                copiedRefs++
            }

            configureHead(target, finalHeadBranch, detachedHeadTarget ?: sourceHeadId)

            val headCommit = target.refDatabase.resolve("HEAD")
            var checkoutUpdated = 0
            if (!bare && !noCheckout && headCommit != null) {
                val raw = target.objectDatabase.readRaw(headCommit)
                if (raw.type != ObjectType.COMMIT) {
                    throw CorruptObjectException(
                        "source HEAD resolves to ${headCommit.name()}, which is a " +
                            "${raw.type.label}, not a commit"
                    )
                }
                val tree = Commit.parse(raw.data).tree
                checkoutUpdated = WorktreeUpdater(target).updateToTree(
                    tree,
                    WorktreeUpdatePolicy(force = true)
                ).updated
            }

            configureRemotes(target, finalHeadBranch)
            writeInitialReflogs(
                target,
                headCommit,
                finalHeadBranch,
                trackingHeadBranch?.let { sourceRefs.heads[it] }
            )

            // Return a repository backed by the caller's stores.
            val finalRepository = Repository.open(
                targetGitDir,
                targetWorkTree,
                target.limits
            )
            return CloneResult(
                repository = finalRepository,
                headCommitId = headCommit,
                headBranch = finalHeadBranch,
                copiedObjects = reachable.size,
                copiedRefs = copiedRefs,
                checkoutUpdated = checkoutUpdated,
                bare = bare
            )
        } catch (failure: Throwable) {
            if (!ownsDestination) {
                val entries = partialContents()
                throw CloneDestinationNotOwnedException(
                    buildString {
                        append("clone failed and the destination is not owned by ")
                        append("this CloneService, so it was left partially written")
                        failure.message?.let { append(": ").append(it) }
                        if (entries.isEmpty()) {
                            append("; no top-level destination entries remain")
                        } else {
                            append("; destination contains: ")
                            append(entries.joinToString(", "))
                        }
                    },
                    failure,
                    entries
                )
            }

            val cleanupFailures = cleanupOwnedDestination()
            if (cleanupFailures.isNotEmpty()) {
                throw IllegalStateException(
                    buildString {
                        append("clone failed")
                        failure.message?.let { append(": ").append(it) }
                        append("; cleanup also failed: ")
                        append(cleanupFailures.joinToString("; "))
                    },
                    failure
                )
            }
            throw failure
        }
    }

    /**
     * Removes every path under the stores this service exclusively owns.
     *
     * The caller must have created and exclusively owned the destination; this
     * intentionally must not be used to clean up an arbitrary existing directory.
     */
    private fun cleanupOwnedDestination(): List<String> {
        val failures = ArrayList<String>()
        try {
            targetGitDir.deleteRecursively("")
        } catch (failure: Throwable) {
            failures.add(
                "Git directory: " +
                    (failure.message ?: failure::class.simpleName ?: "unknown error")
            )
        }
        val workTree = targetWorkTree
        if (workTree != null) {
            try {
                workTree.deleteRecursively("")
            } catch (failure: Throwable) {
                failures.add(
                    "working tree: " +
                        (failure.message ?: failure::class.simpleName ?: "unknown error")
                )
            }
        }
        return failures
    }

    private fun partialContents(): List<String> {
        val entries = ArrayList<String>()
        try {
            for (entry in targetGitDir.list("")) entries.add("Git/${entry.name}")
        } catch (_: Throwable) {
            // Report whatever can be observed; the original failure matters more.
        }
        try {
            targetWorkTree?.let { workTree ->
                for (entry in workTree.list("")) entries.add("worktree/${entry.name}")
            }
        } catch (_: Throwable) {
            // Same as above.
        }
        return entries
    }

    private data class SourceRefs(
        val heads: Map<String, ObjectId>,
        val tags: Map<String, ObjectId>
    )

    /**
     * Writes the target shallow boundary file.
     *
     * Only boundaries that were actually copied are listed. A source may keep
     * stale entries for objects outside the cloned refs; copying those verbatim
     * would make the target reference commits it does not contain.
     */
    private fun copyShallowBoundaries(reachable: Set<ObjectId>) {
        val boundaries = source.shallowCommits
            .filterTo(LinkedHashSet()) { it in reachable }
        if (boundaries.isEmpty()) return
        val text = boundaries
            .sortedBy { it.name() }
            .joinToString(separator = "") { "${it.name()}\n" }
        targetGitDir.write(SHALLOW_FILE, text.encodeToByteArray())
    }

    private fun readSourceRefs(): SourceRefs {
        return SourceRefs(
            heads = readRefMap("refs/heads/", "refs/heads/"),
            tags = readRefMap("refs/tags/", "refs/tags/")
        )
    }

    private fun readRefMap(prefix: String, shortPrefix: String): Map<String, ObjectId> {
        val result = LinkedHashMap<String, ObjectId>()
        for (ref in source.refDatabase.list(prefix)) {
            val id = when (ref) {
                is DirectRef -> ref.objectId
                is SymbolicRef -> source.refDatabase.resolve(ref.name) ?: continue
            }
            val shortName = ref.name.removePrefix(shortPrefix)
            if (shortName.isEmpty()) continue
            result[shortName] = id
        }
        return result
    }

    private fun ensureTargetEmpty() {
        val gitEntries = targetGitDir.list("")
        require(gitEntries.isEmpty()) {
            "destination Git directory is not empty"
        }
        if (bare) return
        val workTree = targetWorkTree ?: return
        val entries = workTree.list("")
        val unexpected = entries.filter { entry ->
            !(entry.name == ".git" && entry.isDirectory)
        }
        require(unexpected.isEmpty()) {
            "destination working tree is not empty: " +
                unexpected.joinToString { it.name }
        }
    }

    /** Points target `HEAD` at the selected branch, or detaches it. */
    private fun configureHead(
        target: Repository,
        headBranch: String?,
        detachedCommit: ObjectId?
    ) {
        if (headBranch != null) {
            target.refDatabase.link("HEAD", "refs/heads/$headBranch")
        } else if (detachedCommit != null) {
            target.refDatabase.setHeadDetached(detachedCommit)
        }
    }

    /** Peels lightweight or annotated tag targets down to a commit. */
    private fun peelTagToCommit(id: ObjectId, tagName: String): ObjectId {
        var current = id
        var depth = 0
        while (true) {
            val raw = source.objectDatabase.readRaw(current)
            when (raw.type) {
                ObjectType.COMMIT -> return current
                ObjectType.TAG -> {
                    if (depth++ >= MAX_TAG_DEPTH) {
                        throw IllegalArgumentException("tag chain is too deep for '$tagName'")
                    }
                    current = Tag.parse(raw.data).objectId
                }
                else -> throw IllegalArgumentException(
                    "object ${current.name()} is a ${raw.type.label}, not a commit; " +
                        "cannot checkout refs/tags/$tagName"
                )
            }
        }
    }

    private fun createOriginTrackingRefs(
        target: Repository,
        heads: Map<String, ObjectId>,
        headBranch: String?
    ): Int {
        var count = 0
        for ((branch, id) in heads.entries.sortedBy { it.key }) {
            target.refDatabase.update("refs/remotes/origin/$branch", id, ObjectId.ZERO)
            count++
        }
        if (headBranch != null && heads.containsKey(headBranch)) {
            target.refDatabase.link(
                "refs/remotes/origin/HEAD",
                "refs/remotes/origin/$headBranch"
            )
            count++
        }
        return count
    }

    private fun configureRemotes(target: Repository, headBranch: String?) {
        target.config.setString("remote", "origin", "url", sourceUrl)
        if (!bare) {
            target.config.setString(
                "remote",
                "origin",
                "fetch",
                "+refs/heads/*:refs/remotes/origin/*"
            )
            if (headBranch != null) {
                target.config.setString("branch", headBranch, "remote", "origin")
                target.config.setString(
                    "branch",
                    headBranch,
                    "merge",
                    "refs/heads/$headBranch"
                )
            }
        }
        target.saveConfig()
    }

    private fun writeInitialReflogs(
        target: Repository,
        headCommit: ObjectId?,
        headBranch: String?,
        originHeadCommit: ObjectId?
    ) {
        // Git leaves bare repositories without reflogs because their config does
        // not enable logallrefupdates.
        if (bare || headCommit == null) return
        val message = "clone: from $sourceUrl"
        try {
            target.writeReflog("HEAD", ObjectId.ZERO, headCommit, ident, message)
            if (headBranch != null) {
                target.writeReflog(
                    "refs/heads/$headBranch",
                    ObjectId.ZERO,
                    headCommit,
                    ident,
                    message
                )
            }
            if (originHeadCommit != null) {
                target.writeReflog(
                    "refs/remotes/origin/HEAD",
                    ObjectId.ZERO,
                    originHeadCommit,
                    ident,
                    message
                )
            }
        } catch (_: Throwable) {
            // Reflog creation is a convenience; the clone's refs and objects are
            // already complete and must not be reported as failed for this.
        }
    }

    private fun isValidBranch(name: String): Boolean =
        RefDatabase(targetGitDir).isValidRefName("refs/heads/$name")

    companion object {
        private const val DEFAULT_BRANCH = "main"

        /** Git's built-in `init.defaultBranch` used when none is configured. */
        private const val LEGACY_DEFAULT_BRANCH = "master"
        private const val SHALLOW_FILE = "shallow"
        private const val MAX_TAG_DEPTH = 64

        /** Convenience wrapper matching the service-style call shape. */
        fun clone(
            source: Repository,
            targetGitDir: FileStore,
            targetWorkTree: FileStore?,
            bare: Boolean,
            sourceUrl: String,
            ident: PersonIdent = PersonIdent("kGit", "kgit@localhost", 0, 0),
            ownsDestination: Boolean = false,
            branch: String? = null,
            noCheckout: Boolean = false,
            defaultBranch: String? = null
        ): CloneResult = CloneService(
            source = source,
            targetGitDir = targetGitDir,
            targetWorkTree = targetWorkTree,
            bare = bare,
            sourceUrl = sourceUrl,
            ident = ident,
            ownsDestination = ownsDestination,
            requestedBranch = branch,
            noCheckout = noCheckout,
            defaultBranch = defaultBranch
        ).clone()
    }
}
