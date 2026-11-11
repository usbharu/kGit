package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.index.DirCache
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.worktree.TreeBuilder

/** Thrown when a commit would have no changes relative to its first parent. */
class NothingToCommitException(
    message: String = "nothing to commit, working tree clean"
) : RuntimeException(message)

/** Observable result of a successful commit operation. */
data class CommitResult(
    val id: ObjectId,
    val tree: ObjectId,
    val parents: List<ObjectId>,
    val previousHead: ObjectId?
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
     * @param allowEmpty permit a commit whose tree equals its first parent's
     * tree (or the empty tree for a root commit).
     * @param reflogMessage human-readable reflog action; a generic
     * `commit: <subject>` is used when omitted.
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
        val parents = listOfNotNull(previousHead)
        val created = create(
            repository.indexFile.read(),
            parents,
            author,
            committer,
            messageBytes,
            allowEmpty
        )
        updateHead(
            previousHead,
            previousHeadRef,
            created.commitId,
            committer,
            reflogMessage ?: "commit: ${CommitMessage.subject(messageBytes)}"
        )
        return CommitResult(
            id = created.commitId,
            tree = created.treeId,
            parents = parents,
            previousHead = previousHead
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
    ) {
        val database = repository.refDatabase
        val reflog = ReflogWriter(repository.gitDir)
        val gitDir = repository.gitDir
        val expectedOld = previousHead ?: ObjectId.ZERO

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
                        branchLog.commit()
                        headLog.commit()
                    } catch (exception: Throwable) {
                        branchLog.abort()
                        headLog.abort()
                        throw exception
                    }
                }
                is DirectRef, null -> {
                    val headLog = reflog.open("HEAD")
                    try {
                        headLog.append(expectedOld, newHead, committer, reflogMessage)
                        headLog.prepare()
                        // HEAD.lock is owned by this operation, so writing the
                        // file directly is the locked equivalent of writeDirect.
                        gitDir.write("HEAD", (newHead.name() + "\n").encodeToByteArray())
                        headLog.commit()
                    } catch (exception: Throwable) {
                        headLog.abort()
                        throw exception
                    }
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
    }
}
