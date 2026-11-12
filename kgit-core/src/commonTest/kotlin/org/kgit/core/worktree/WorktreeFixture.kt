package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.CommitBuilder
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef

/** One file/symlink used to build a test tree. */
internal data class TestFile(
    val path: String,
    val content: ByteArray,
    val mode: FileMode
) {
    companion object {
        fun text(path: String, value: String, executable: Boolean = false): TestFile =
            TestFile(
                path,
                value.encodeToByteArray(),
                if (executable) FileMode.EXECUTABLE_FILE else FileMode.REGULAR_FILE
            )

        fun symlink(path: String, target: String): TestFile =
            TestFile(path, target.encodeToByteArray(), FileMode.SYMLINK)
    }
}

/**
 * In-memory repository fixture for checkout/reset/branch/tag tests.
 *
 * Trees and commits are built directly, so tests can create divergent history
 * without depending on the commit command's working-tree handling.
 */
internal class WorktreeFixture(ignoreCase: Boolean = false) {
    private var clock = 1_700_000_000_000L
    val gitStore = MemoryFileStore { clock }
    val workTree = MemoryFileStore { clock }
    val repository = Repository.init(
        gitStore,
        workTree,
        ignoreCase = if (ignoreCase) true else null
    )
    val objects = repository.objectDatabase
    val ident = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)

    fun advance(): Long {
        clock += 1_000
        return clock
    }

    fun tree(files: List<TestFile>): ObjectId {
        val entries = files.map { file ->
            DirCacheEntry(
                path = file.path,
                objectId = objects.insert(ObjectType.BLOB, file.content),
                mode = file.mode
            )
        }
        return TreeBuilder(objects).writeTree(DirCache(entries))
    }

    fun commit(
        tree: ObjectId,
        parents: List<ObjectId> = emptyList(),
        message: String = "commit"
    ): ObjectId = CommitBuilder(objects).createCommit(
        tree = tree,
        parents = parents,
        author = ident,
        committer = ident,
        messageBytes = "$message\n".encodeToByteArray()
    )

    fun setMain(commit: ObjectId) {
        val old = repository.refDatabase.resolve("refs/heads/main")
        repository.refDatabase.update(
            "refs/heads/main",
            commit,
            old ?: ObjectId.ZERO
        )
    }

    fun setBranch(name: String, commit: ObjectId) {
        val ref = "refs/heads/$name"
        val old = repository.refDatabase.resolve(ref)
        repository.refDatabase.update(ref, commit, old ?: ObjectId.ZERO)
    }

    fun setDetached(commit: ObjectId) {
        repository.refDatabase.setHeadDetached(commit)
    }

    fun setIndex(tree: ObjectId) {
        val index = IndexBuilder.fromTree(objects, tree)
        repository.indexFile.update { index }
    }

    /** Publishes [commit] as main and materialises its tree in the working tree. */
    fun initialise(commit: ObjectId, tree: ObjectId) {
        setMain(commit)
        WorktreeUpdater(repository).updateToTree(
            tree,
            WorktreeUpdatePolicy(force = true)
        )
    }

    fun headId(): ObjectId? = repository.headCommitId()

    fun headRef(): String? =
        (repository.refDatabase.head() as? SymbolicRef)?.target

    fun indexEntry(path: String): DirCacheEntry? =
        repository.indexFile.read().getEntry(path)

    fun read(path: String): String = workTree.read(path).decodeToString()

    fun exists(path: String): Boolean = workTree.exists(path)
}
