package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.storage.ObjectReader

/**
 * Builds index snapshots from Git trees.
 *
 * The resulting [DirCache] contains only stage-0 entries, in canonical index
 * order, with the tree's modes and blob/gitlink ids. Stat data is deliberately
 * left at zero: callers that materialise the working tree fill it from the files
 * they write, while callers that only reset the index (for example
 * `reset --mixed`) leave Git to refresh it on the next status invocation.
 *
 * When [fromTree] is given a previous index, `skip-worktree` flags are carried
 * over for paths that remain in the tree, while `assume-unchanged` is kept only
 * when the path's object id and mode are unchanged (matching Git's
 * `reset --mixed`), and optional trailing extensions are kept.
 */
object IndexBuilder {
    /**
     * Returns a complete stage-0 index for [treeId].
     *
     * When [previousIndex] is supplied, `skip-worktree` is inherited for paths
     * that exist at stage 0 in both the old index and the new tree,
     * `assume-unchanged` is inherited only when the entry's object id and mode
     * also match, and optional trailing extensions are preserved.
     */
    fun fromTree(
        objectReader: ObjectReader,
        treeId: ObjectId,
        previousIndex: DirCache? = null
    ): DirCache {
        // The canonical empty tree is often absent from a fresh repository's
        // object database, yet an empty index is the correct representation.
        val version = previousIndex?.version ?: 2
        val extensions = previousIndex?.extensions.orEmpty()
        if (treeId == TreeBuilder.EMPTY_TREE_ID) {
            return DirCache(emptyList(), version = version, extensions = extensions)
        }
        val previous = previousIndex?.entries
            ?.filter { it.stage == 0 }
            ?.associateBy { it.path }
            .orEmpty()
        val entries = TreeFlattener(objectReader).flatten(treeId).map { item ->
            val old = previous[item.path]
            DirCacheEntry(
                pathBytes = item.pathBytes,
                objectId = item.id,
                mode = item.mode,
                assumeValid = old
                    ?.takeIf { it.objectId == item.id && it.mode == item.mode }
                    ?.assumeValid
                    ?: false,
                skipWorktree = old?.skipWorktree ?: false
            )
        }
        return DirCache(entries, version = version, extensions = extensions)
    }

    /** Alias for [fromTree]. */
    fun build(objectReader: ObjectReader, treeId: ObjectId): DirCache =
        fromTree(objectReader, treeId)
}
