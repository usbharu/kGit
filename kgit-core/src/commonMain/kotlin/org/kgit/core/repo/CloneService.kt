package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.OwnedPathsFileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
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
 * Clones a repository from a local source using kGit's object/ref APIs.
 *
 * Only committed history is copied: the source's heads and tags plus `HEAD` are
 * the roots, never its index, reflogs, custom refs, or `refs/remotes/...`. Objects
 * are read in their raw form (loose or packed) and inserted into the target as
 * loose objects, so the source may have been garbage-collected into packs.
 *
 * A non-bare target mirrors Git's local clone layout:
 *
 * - only the source `HEAD` branch becomes a local branch (a detached source is
 *   attached to the alphabetically first branch at the same commit, when one
 *   exists);
 * - every source head becomes `refs/remotes/origin/<name>` and `origin/HEAD`
 *   points at the same branch as the target `HEAD`;
 * - tags are copied verbatim and source `refs/remotes/...` are not copied;
 * - `remote.origin`, `branch.<head>`, the worktree and the index are created.
 *
 * A bare clone copies source heads as local heads and copies tags, with no
 * worktree, index, tracking refs, or reflogs. In both modes the target `HEAD`
 * follows the source `HEAD`, detaching when no matching branch exists.
 *
 * The target must be empty. If any step fails, every file and directory created
 * under the target Git directory and working tree is removed again.
 */
class CloneService(
    private val source: Repository,
    private val targetGitDir: FileStore,
    private val targetWorkTree: FileStore?,
    private val bare: Boolean,
    private val sourceUrl: String,
    private val ident: PersonIdent = PersonIdent("kGit", "kgit@localhost", 0, 0)
) {
    init {
        require(sourceUrl.isNotEmpty()) { "source URL must not be empty" }
        require(!sourceUrl.contains("://") && !sourceUrl.startsWith("git@")) {
            "local clone requires a filesystem path, not a URL: $sourceUrl"
        }
        require(bare == (targetWorkTree == null)) {
            "bare clones must not have a working tree, and non-bare clones require one"
        }
    }

    /** Performs the clone. */
    fun clone(): CloneResult {
        ensureTargetEmpty()

        // Track exactly what this clone creates. Cleanup after a failure never
        // recurses over the destination as a whole, so a concurrent file is
        // preserved instead of being deleted with the clone's own files.
        val ownedGit = OwnedPathsFileStore(targetGitDir)
        val ownedWork = targetWorkTree?.let { OwnedPathsFileStore(it) }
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
                sourceRefs.heads.entries
                    .sortedBy { it.key }
                    .firstOrNull { it.value == sourceHead.objectId }
                    ?.key
            } else {
                null
            }
            val finalHeadBranch = when (sourceHead) {
                is SymbolicRef -> sourceHeadBranch
                is DirectRef -> matchingBranch
                null -> sourceHeadBranch
            }
            val initialBranch = finalHeadBranch
                ?: sourceHeadBranch
                ?: DEFAULT_BRANCH

            val target = Repository.init(
                gitDir = ownedGit,
                workTree = ownedWork,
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
                    finalHeadBranch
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

            configureHead(target, sourceHead, sourceHeadId, finalHeadBranch)

            val headCommit = target.refDatabase.resolve("HEAD")
            var checkoutUpdated = 0
            if (!bare && headCommit != null) {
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
            writeInitialReflogs(target, headCommit, finalHeadBranch)

            // Return a repository backed by the caller's stores, not the
            // ownership-tracking decorator used during construction.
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
            val cleanupFailures = ArrayList<String>()
            cleanupFailures.addAll(ownedGit.cleanupOwned())
            ownedWork?.let { cleanupFailures.addAll(it.cleanupOwned()) }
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

    private data class SourceRefs(
        val heads: Map<String, ObjectId>,
        val tags: Map<String, ObjectId>
    )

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
        sourceHead: Ref?,
        sourceHeadId: ObjectId?,
        headBranch: String?
    ) {
        when (sourceHead) {
            is SymbolicRef -> {
                if (headBranch != null) {
                    target.refDatabase.link("HEAD", "refs/heads/$headBranch")
                } else if (sourceHeadId != null) {
                    target.refDatabase.setHeadDetached(sourceHeadId)
                }
            }
            is DirectRef -> {
                if (headBranch != null) {
                    target.refDatabase.link("HEAD", "refs/heads/$headBranch")
                } else {
                    target.refDatabase.setHeadDetached(sourceHead.objectId)
                }
            }
            null -> Unit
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
        headBranch: String?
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
        } catch (_: Throwable) {
            // Reflog creation is a convenience; the clone's refs and objects are
            // already complete and must not be reported as failed for this.
        }
    }

    private fun isValidBranch(name: String): Boolean =
        RefDatabase(targetGitDir).isValidRefName("refs/heads/$name")

    companion object {
        private const val DEFAULT_BRANCH = "main"

        /** Convenience wrapper matching the service-style call shape. */
        fun clone(
            source: Repository,
            targetGitDir: FileStore,
            targetWorkTree: FileStore?,
            bare: Boolean,
            sourceUrl: String,
            ident: PersonIdent = PersonIdent("kGit", "kgit@localhost", 0, 0)
        ): CloneResult = CloneService(
            source = source,
            targetGitDir = targetGitDir,
            targetWorkTree = targetWorkTree,
            bare = bare,
            sourceUrl = sourceUrl,
            ident = ident
        ).clone()
    }
}
