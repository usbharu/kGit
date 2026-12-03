package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.index.DirCache
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.worktree.TreeBuilder

/** Thrown when a commit would have no changes relative to its first parent. */
class NothingToCommitException(
    message: String = "nothing to commit, working tree clean"
) : RuntimeException(message)

/** Thrown when `--amend` is requested but HEAD does not name a commit. */
class NothingToAmendException(
    message: String = "You have nothing to amend."
) : RuntimeException(message)

/** Observable result of a successful commit operation. */
data class CommitResult(
    val id: ObjectId,
    val tree: ObjectId,
    val parents: List<ObjectId>,
    val previousHead: ObjectId?,
    /**
     * Non-fatal problems after the ref was already advanced, such as a failed
     * reflog publication. The commit itself succeeded; callers should report
     * these as warnings rather than failures.
     */
    val warnings: List<String> = emptyList()
) {
    val isRoot: Boolean get() = parents.isEmpty()
}

/**
 * High-level commit creation: build a tree from the index, refuse empty commits
 * unless allowed, write the commit object, then advance `HEAD` with an
 * expected-old guard and append reflogs for the branch and `HEAD`.
 */
class CommitService(private val repository: Repository) {
    private val objects = repository.objectDatabase
    private val treeBuilder = TreeBuilder(objects)
    private val commitBuilder = CommitBuilder(objects)

    /** Builds and writes a commit without touching refs. */
    fun createCommitFromIndex(
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean = false
    ): ObjectId = create(parents, author, committer, messageBytes, allowEmpty).commitId

    /** Builds a tree/commit from [index] without touching refs. */
    fun createCommit(
        index: DirCache,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean = false
    ): ObjectId = create(index, parents, author, committer, messageBytes, allowEmpty).commitId

    /** Builds a commit from the current index without touching refs. */
    fun createCommit(
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean = false
    ): ObjectId = createCommitFromIndex(
        parents, author, committer, messageBytes, allowEmpty
    )

    /**
     * Creates a commit from the current index and advances `HEAD`.
     *
     * When `MERGE_HEAD` exists, its ids are appended after `HEAD` as additional
     * parents, an empty tree relative to the first parent is permitted (a merge
     * whose resolution kept ours is still a merge), and the merge state files
     * are removed after the ref update succeeds.
     *
     * @param allowEmpty permit a commit whose tree equals its first parent's
     * tree (or the empty tree for a root commit).
     * @param reflogMessage human-readable reflog action; when omitted,
     * `commit (merge): <subject>` is used during a merge and `commit: <subject>`
     * otherwise.
     */
    fun commit(
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean = false,
        reflogMessage: String? = null
    ): CommitResult {
        val previousHeadRef = repository.refDatabase.head()
        val previousHead = when (previousHeadRef) {
            is DirectRef -> previousHeadRef.objectId
            is SymbolicRef -> repository.refDatabase.resolve(previousHeadRef.target)
            null -> null
        }
        val mergeState = MergeState(repository.gitDir)
        val hadSquashMessage = mergeState.hasSquashMessage()
        val mergeHeads = mergeState.mergeHeads().filter { it != previousHead }
        // Octopus merges that started with a fast-forward leave HEAD at the old
        // tip and record every named head in MERGE_HEAD. Git drops that first
        // parent when the merge command was allowed to fast-forward; --no-ff
        // records its intent in MERGE_MODE and keeps HEAD.
        val fastForwardedOctopus = mergeHeads.size > 1 &&
            mergeState.mergeMode()?.equals("no-ff", ignoreCase = true) != true &&
            previousHead != null &&
            mergeHeads.all { MergeBase.isAncestor(repository, previousHead, it) }
        val parents = if (fastForwardedOctopus) {
            mergeHeads
        } else {
            listOfNotNull(previousHead) + mergeHeads
        }
        val created = create(
            repository.indexFile.read(),
            parents,
            author,
            committer,
            messageBytes,
            allowEmpty || mergeHeads.isNotEmpty()
        )
        val defaultReflog = if (mergeHeads.isNotEmpty()) {
            "commit (merge): ${CommitMessage.firstLine(messageBytes)}"
        } else {
            "commit: ${CommitMessage.firstLine(messageBytes)}"
        }
        val warnings = updateHead(
            previousHead,
            previousHeadRef,
            created.commitId,
            committer,
            reflogMessage ?: defaultReflog
        )
        if (mergeHeads.isNotEmpty() || hadSquashMessage) {
            mergeState.clearMergeFiles()
        }
        return CommitResult(
            id = created.commitId,
            tree = created.treeId,
            parents = parents,
            previousHead = previousHead,
            warnings = warnings
        )
    }

    /**
     * Replaces the current HEAD commit with a new commit made from the index.
     *
     * The new commit inherits HEAD's parents, so amending a merge keeps every
     * parent. When [author] is omitted the original commit's author identity
     * (including its timestamp) is preserved, matching Git's `--amend` default.
     * Unless [allowEmpty] is set, an amendment whose tree equals its first
     * parent is rejected just like an ordinary empty commit. Git distinguishes
     * this from the non-amend case with a dedicated message at the CLI layer.
     *
     * @throws NothingToAmendException when HEAD does not point at a commit.
     */
    fun amend(
        author: PersonIdent? = null,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean = false,
        reflogMessage: String? = null
    ): CommitResult {
        val previousHeadRef = repository.refDatabase.head()
        val previousHead = when (previousHeadRef) {
            is DirectRef -> previousHeadRef.objectId
            is SymbolicRef -> repository.refDatabase.resolve(previousHeadRef.target)
            null -> null
        } ?: throw NothingToAmendException()
        if (MergeState(repository.gitDir).isMergeInProgress()) {
            throw IllegalStateException("You are in the middle of a merge -- cannot amend.")
        }
        val original = parentCommit(previousHead)
        val created = create(
            repository.indexFile.read(),
            original.parents,
            author ?: original.author,
            committer,
            messageBytes,
            allowEmpty = allowEmpty
        )
        val warnings = updateHead(
            previousHead,
            previousHeadRef,
            created.commitId,
            committer,
            reflogMessage ?: "commit (amend): ${CommitMessage.firstLine(messageBytes)}"
        )
        return CommitResult(
            id = created.commitId,
            tree = created.treeId,
            parents = original.parents,
            previousHead = previousHead,
            warnings = warnings
        )
    }

    private data class Created(val treeId: ObjectId, val commitId: ObjectId)

    private fun create(
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean
    ): Created = create(
        repository.indexFile.read(),
        parents,
        author,
        committer,
        messageBytes,
        allowEmpty
    )

    private fun create(
        index: DirCache,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        allowEmpty: Boolean
    ): Created {
        val treeId = treeBuilder.writeTree(index)
        if (!allowEmpty) {
            val baseTree = if (parents.isEmpty()) {
                TreeBuilder.EMPTY_TREE_ID
            } else {
                parentCommit(parents.first()).tree
            }
            if (treeId == baseTree) throw NothingToCommitException()
        }
        val commitId = commitBuilder.createCommit(
            tree = treeId,
            parents = parents,
            author = author,
            committer = committer,
            messageBytes = messageBytes
        )
        return Created(treeId, commitId)
    }

    private fun parentCommit(id: ObjectId): Commit {
        val raw = objects.readRaw(id)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalArgumentException(
                "parent ${id.name()} is a ${raw.type.label}, not a commit"
            )
        }
        return Commit.parse(raw.data)
    }

    private fun updateHead(
        previousHead: ObjectId?,
        previousHeadRef: Ref?,
        newHead: ObjectId,
        committer: PersonIdent,
        reflogMessage: String
    ): List<String> {
        val database = repository.refDatabase
        val reflog = ReflogWriter(repository.gitDir, repository.config)
        val gitDir = repository.gitDir
        val expectedOld = previousHead ?: ObjectId.ZERO
        val warnings = ArrayList<String>()

        // Git serializes a commit's HEAD/ref update against checkout and other
        // HEAD writers through HEAD.lock. Holding it also makes the check below
        // meaningful after the commit object has already been written.
        if (!gitDir.createNew("HEAD.lock", ByteArray(0))) {
            throw RefUpdateException("cannot lock HEAD: HEAD.lock already exists")
        }
        try {
            val currentHead = database.head()
            if (currentHead != previousHeadRef) {
                throw RefUpdateException(
                    "HEAD changed while preparing the commit (expected $previousHeadRef, " +
                        "found $currentHead)"
                )
            }
            when (previousHeadRef) {
                is SymbolicRef -> {
                    val branchRef = previousHeadRef.target
                    val branchLog = reflog.open(branchRef)
                    val headLog = try {
                        reflog.open("HEAD")
                    } catch (exception: Throwable) {
                        branchLog.abort()
                        throw exception
                    }
                    try {
                        branchLog.append(expectedOld, newHead, committer, reflogMessage)
                        headLog.append(expectedOld, newHead, committer, reflogMessage)
                        // Stage reflog bytes before moving the ref: a disk-full
                        // error must not leave an advanced ref with no reflog.
                        branchLog.prepare()
                        headLog.prepare()
                        database.update(branchRef, newHead, expectedOld)
                    } catch (exception: Throwable) {
                        branchLog.abort()
                        headLog.abort()
                        throw exception
                    }
                    // The ref is published. From here on a reflog failure must
                    // not be reported as a failed commit or roll back the ref.
                    publishReflog(branchLog, branchRef, warnings)
                    publishReflog(headLog, "HEAD", warnings)
                }
                is DirectRef, null -> {
                    val headLog = reflog.open("HEAD")
                    try {
                        headLog.append(expectedOld, newHead, committer, reflogMessage)
                        headLog.prepare()
                        // Publish through the HEAD.lock we already own, exactly
                        // like RefDatabase.publish: never truncate HEAD in place.
                        gitDir.write("HEAD.lock", (newHead.name() + "\n").encodeToByteArray())
                        gitDir.move("HEAD.lock", "HEAD")
                    } catch (exception: Throwable) {
                        headLog.abort()
                        throw exception
                    }
                    publishReflog(headLog, "HEAD", warnings)
                }
            }
        } finally {
            try {
                if (gitDir.isFile("HEAD.lock")) gitDir.delete("HEAD.lock")
            } catch (_: Exception) {
                // The ref update result is more important than a stale lock
                // cleanup failure.
            }
        }
        return warnings
    }

    private fun publishReflog(
        transaction: ReflogWriter.ReflogTransaction,
        label: String,
        warnings: MutableList<String>
    ) {
        try {
            transaction.commit()
        } catch (exception: Throwable) {
            // Abort only removes this transaction's own lock; an already
            // published reflog file is never touched.
            transaction.abort()
            warnings.add(
                "unable to update reflog for $label: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
        }
    }
}
