package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree

/**
 * Computes the set of objects reachable from refs, `HEAD`, the index, reflogs,
 * and in-progress operation state files (`MERGE_HEAD`, `ORIG_HEAD`, etc.).
 *
 * The walk follows Git's object graph:
 *
 * - a commit reaches its tree and all parents;
 * - a tree reaches every non-gitlink entry, recursively;
 * - an annotated tag reaches its target (which may be another tag);
 * - a blob reaches nothing.
 *
 * A shallow boundary commit reaches its tree but not its parents. Those objects
 * were never fetched, and treating them as missing would make `gc`, clone and
 * reachability checks fail on every shallow clone.
 *
 * Gitlink (submodule) entries are deliberately not followed: the referenced
 * commit lives in the submodule's object database, not this repository. Missing
 * objects are reported, since silently treating a broken graph as complete would
 * let `gc` drop data that a future repair could recover.
 *
 * Visited-object tracking makes shared subtrees and self-referential graphs safe;
 * [maxObjects] additionally bounds hostile histories.
 */
class Reachability(
    private val repository: Repository,
    private val maxObjects: Int = DEFAULT_MAX_OBJECTS
) {
    init {
        require(maxObjects >= 0) { "maxObjects must not be negative: $maxObjects" }
    }

    /** Walks [roots] and returns every reachable object id. */
    fun collect(roots: Collection<ObjectId>): Set<ObjectId> {
        val visited = LinkedHashSet<ObjectId>()
        val pending = ArrayDeque<ObjectId>()
        val shallow = repository.shallowCommits
        for (id in roots.sortedBy { it.name() }) {
            if (id != ObjectId.ZERO) pending.addLast(id)
        }
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            if (visited.size > maxObjects) {
                throw IllegalStateException(
                    "object graph exceeds the reachability limit of $maxObjects objects"
                )
            }
            val raw = repository.objectDatabase.readRaw(id)
            when (raw.type) {
                ObjectType.COMMIT -> {
                    val commit = try {
                        Commit.parse(raw.data)
                    } catch (exception: IllegalArgumentException) {
                        throw CorruptObjectException(
                            "reachable commit ${id.name()} is malformed: ${exception.message}",
                            exception
                        )
                    }
                    pending.addLast(commit.tree)
                    if (id !in shallow) {
                        for (parent in commit.parents) pending.addLast(parent)
                    }
                }
                ObjectType.TREE -> {
                    val tree = try {
                        Tree.parse(raw.data)
                    } catch (exception: IllegalArgumentException) {
                        throw CorruptObjectException(
                            "reachable tree ${id.name()} is malformed: ${exception.message}",
                            exception
                        )
                    }
                    for (entry in tree.entries) {
                        if (entry.mode.isGitlink) continue
                        pending.addLast(entry.id)
                    }
                }
                ObjectType.TAG -> {
                    val tag = try {
                        Tag.parse(raw.data)
                    } catch (exception: IllegalArgumentException) {
                        throw CorruptObjectException(
                            "reachable tag ${id.name()} is malformed: ${exception.message}",
                            exception
                        )
                    }
                    pending.addLast(tag.objectId)
                }
                ObjectType.BLOB -> Unit
            }
        }
        return visited
    }

    /**
     * Collects the roots Git's own `gc` considers reachable: all refs, `HEAD`,
     * stage entries in the index, and both old and new ids in reflogs. Reflog
     * roots keep objects recoverable through `git reflog` even after a branch
     * moved.
     */
    fun collectAll(): Set<ObjectId> {
        val roots = LinkedHashSet<ObjectId>()
        addRefRoots(roots)
        addHeadRoot(roots)
        addIndexRoots(roots)
        addReflogRoots(roots)
        addOperationStateRoots(roots)
        return collect(roots)
    }

    /**
     * Adds ids recorded by in-progress or recovery operations. These files are
     * not refs, but deleting their objects would make `merge --abort`,
     * cherry-pick, revert or rebase recovery impossible.
     */
    private fun addOperationStateRoots(roots: MutableSet<ObjectId>) {
        for (path in OPERATION_STATE_FILES) {
            if (!repository.gitDir.isFile(path)) continue
            val text = try {
                repository.gitDir.read(path).decodeToString(throwOnInvalidSequence = false)
            } catch (_: NoSuchFileException) {
                continue
            }
            for (token in text.split(' ', '\t', '\r', '\n')) {
                if (token.length != ObjectId.HEX_CHARS) continue
                ObjectId.fromHexOrNull(token)?.let { roots.add(it) }
            }
        }
    }

    private fun addRefRoots(roots: MutableSet<ObjectId>) {
        val refs = repository.refDatabase.list("refs/")
        for (ref in refs) {
            when (ref) {
                is DirectRef -> roots.add(ref.objectId)
                is SymbolicRef -> repository.refDatabase.resolve(ref.name)?.let { roots.add(it) }
            }
        }
    }

    private fun addHeadRoot(roots: MutableSet<ObjectId>) {
        when (val head = repository.refDatabase.head()) {
            is DirectRef -> roots.add(head.objectId)
            is SymbolicRef -> repository.refDatabase.resolve("HEAD")?.let { roots.add(it) }
            null -> Unit
        }
    }

    private fun addIndexRoots(roots: MutableSet<ObjectId>) {
        for (entry in repository.indexFile.read().entries) {
            if (entry.intentToAdd) continue
            if (entry.mode.isGitlink) continue
            if (entry.objectId != ObjectId.ZERO) roots.add(entry.objectId)
        }
    }

    private fun addReflogRoots(roots: MutableSet<ObjectId>) {
        val gitDir = repository.gitDir
        if (!gitDir.isDirectory(LOG_DIRECTORY)) return
        visitReflogDirectory(gitDir, LOG_DIRECTORY, roots)
    }

    private fun visitReflogDirectory(
        gitDir: FileStore,
        directory: String,
        roots: MutableSet<ObjectId>
    ) {
        val entries = try {
            gitDir.list(directory)
        } catch (_: NoSuchFileException) {
            return
        }
        for (entry in entries) {
            val path = "$directory/${entry.name}"
            if (entry.isDirectory) {
                visitReflogDirectory(gitDir, path, roots)
                continue
            }
            if (entry.isSymbolicLink) continue
            // An in-flight reflog transaction's lock is not published content.
            if (entry.name.endsWith(".lock")) continue
            val text = try {
                gitDir.read(path).decodeToString(throwOnInvalidSequence = false)
            } catch (_: NoSuchFileException) {
                continue
            }
            for (line in text.lineSequence()) {
                val fields = line.trim().split(' ')
                if (fields.size < 2) continue
                // A reflog line is "<old> <new> ...". Both ids are roots: the
                // old id may be the only remaining reference to a commit that
                // was reset or force-updated away.
                for (position in 0..1) {
                    val id = ObjectId.fromHexOrNull(fields[position]) ?: continue
                    if (id != ObjectId.ZERO) roots.add(id)
                }
            }
        }
    }

    companion object {
        private const val LOG_DIRECTORY = "logs"
        private const val DEFAULT_MAX_OBJECTS = 10_000_000

        /** Files whose object ids keep an in-progress operation recoverable. */
        val OPERATION_STATE_FILES: List<String> = listOf(
            "MERGE_HEAD",
            "ORIG_HEAD",
            "CHERRY_PICK_HEAD",
            "REVERT_HEAD",
            "REBASE_HEAD"
        )

        /**
         * Convenience form of [Reachability.collect] that creates a walker with
         * the default object limit.
         */
        fun collect(repository: Repository, roots: Collection<ObjectId>): Set<ObjectId> =
            Reachability(repository).collect(roots)
    }
}
