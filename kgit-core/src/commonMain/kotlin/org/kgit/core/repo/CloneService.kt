package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.fs.FileStore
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
 * @property copiedRefs number of refs copied from the source plus any generated
 * `refs/remotes/origin/<branch>` refs.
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
 * Only committed history is copied: the source's refs and `HEAD` are the roots,
 * never its index or reflogs. Objects are read in their raw form (loose or
 * packed) and inserted into the target as loose objects, so the source may have
 * been garbage-collected into packs. Direct refs under `refs/` are copied first
 * with expected-absent updates. A non-bare target additionally gets
 * `refs/remotes/origin/<branch>` tracking refs, `remote.origin` configuration, a
 * `branch.<head>` upstream, and a checked-out working tree/index.
 *
 * The target must be empty. A source with a detached `HEAD` is attached to a
 * local branch pointing at the same commit when one exists, mirroring Git;
 * otherwise the target `HEAD` is detached at that commit. Detached sources and
 * packed-only sources are both supported.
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

        val sourceHeadBranch = source.headBranchName()
        val initialBranch = sourceHeadBranch?.takeIf { isValidBranch(it) } ?: "main"
        val target = Repository.init(
            gitDir = targetGitDir,
            workTree = targetWorkTree,
            initialBranch = initialBranch
        )

        val reachable = Reachability(source).collect(sourceRoots())
        for (id in reachable.sortedBy { it.name() }) {
            val raw = source.objectDatabase.readRaw(id)
            if (raw.id != id) {
                throw CorruptObjectException(
                    "source returned ${raw.id.name()} while copying object ${id.name()}"
                )
            }
            target.objectDatabase.insert(raw.type, raw.data)
        }

        val sourceRefs = source.refDatabase.list("refs/")
        val branches = LinkedHashMap<String, ObjectId>()
        var copiedRefs = 0
        for (ref in sourceRefs) {
            val id = when (ref) {
                is DirectRef -> ref.objectId
                is SymbolicRef -> source.refDatabase.resolve(ref.name) ?: continue
            }
            target.refDatabase.update(ref.name, id, ObjectId.ZERO)
            copiedRefs++
            if (ref.name.startsWith("refs/heads/")) {
                branches[ref.name.removePrefix("refs/heads/")] = id
            }
        }

        val finalHeadBranch = configureHead(target, branches)
        if (!bare) {
            copiedRefs += createOriginTrackingRefs(target, branches, finalHeadBranch)
        }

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

        return CloneResult(
            repository = target,
            headCommitId = headCommit,
            headBranch = finalHeadBranch,
            copiedObjects = reachable.size,
            copiedRefs = copiedRefs,
            checkoutUpdated = checkoutUpdated,
            bare = bare
        )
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

    private fun sourceRoots(): Set<ObjectId> {
        val roots = LinkedHashSet<ObjectId>()
        for (ref in source.refDatabase.list("refs/")) {
            when (ref) {
                is DirectRef -> roots.add(ref.objectId)
                is SymbolicRef -> source.refDatabase.resolve(ref.name)?.let { roots.add(it) }
            }
        }
        when (val head = source.refDatabase.head()) {
            is DirectRef -> roots.add(head.objectId)
            is SymbolicRef -> source.refDatabase.resolve("HEAD")?.let { roots.add(it) }
            null -> Unit
        }
        return roots
    }

    /**
     * Points target `HEAD` at the same branch as the source when possible. A
     * detached source is attached to the first branch at the same commit, which
     * is what `git clone` does for local detached sources.
     */
    private fun configureHead(
        target: Repository,
        branches: Map<String, ObjectId>
    ): String? {
        return when (val head = source.refDatabase.head()) {
            is SymbolicRef -> {
                target.refDatabase.link("HEAD", head.target)
                head.target
                    .takeIf { it.startsWith("refs/heads/") }
                    ?.removePrefix("refs/heads/")
            }
            is DirectRef -> {
                val matching = branches.entries
                    .sortedBy { it.key }
                    .firstOrNull { it.value == head.objectId }
                if (matching != null) {
                    target.refDatabase.link("HEAD", "refs/heads/${matching.key}")
                    matching.key
                } else {
                    target.refDatabase.setHeadDetached(head.objectId)
                    null
                }
            }
            null -> null
        }
    }

    private fun createOriginTrackingRefs(
        target: Repository,
        branches: Map<String, ObjectId>,
        headBranch: String?
    ): Int {
        var count = 0
        for ((branch, id) in branches.entries.sortedBy { it.key }) {
            val name = "refs/remotes/origin/$branch"
            val existing = target.refDatabase.resolve(name)
            target.refDatabase.update(name, id, existing ?: ObjectId.ZERO)
            count++
        }
        if (headBranch != null && branches.containsKey(headBranch)) {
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
