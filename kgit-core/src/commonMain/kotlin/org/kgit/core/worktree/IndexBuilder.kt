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
 */
object IndexBuilder {
    /** Returns a complete stage-0 index for [treeId]. */
    fun fromTree(objectReader: ObjectReader, treeId: ObjectId): DirCache {
        // The canonical empty tree is often absent from a fresh repository's
        // object database, yet an empty index is the correct representation.
        if (treeId == TreeBuilder.EMPTY_TREE_ID) return DirCache(emptyList())
        val entries = TreeFlattener(objectReader).flatten(treeId).map { item ->
            DirCacheEntry(
                pathBytes = item.pathBytes,
                objectId = item.id,
                mode = item.mode
            )
        }
        return DirCache(entries)
    }

    /** Alias for [fromTree]. */
    fun build(objectReader: ObjectReader, treeId: ObjectId): DirCache =
        fromTree(objectReader, treeId)
}
