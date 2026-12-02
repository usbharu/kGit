package org.kgit.core.index

/**
 * Mutable helper for updating a [DirCache].
 *
 * Conflict stages follow Git's index rules: adding a stage-0 entry replaces
 * every stage for that path, while adding a stage 1..3 entry only replaces that
 * same stage and leaves the other stages untouched.
 */
class DirCacheBuilder(
    private val version: Int = 2,
    extensions: List<IndexExtension> = emptyList()
) {
    private val extensions: List<IndexExtension> = extensions.toList()
    private val entries = LinkedHashMap<EntryKey, DirCacheEntry>()

    init {
        require(version == 2 || version == 3 || version == 4) {
            "index version must be 2, 3 or 4, was $version"
        }
    }

    /** Adds or replaces [entry], applying conflict-stage semantics. */
    fun add(entry: DirCacheEntry): DirCacheBuilder {
        val key = EntryKey(entry.rawPathBytes())
        if (entry.stage == 0) {
            entries.keys.removeAll { it.path.contentEquals(key.path) }
        } else {
            entries.remove(EntryKey(key.path, entry.stage))
        }
        entries[EntryKey(key.path, entry.stage)] = entry
        return this
    }

    /** Adds every entry in [batch] in order. */
    fun addAll(batch: Iterable<DirCacheEntry>): DirCacheBuilder {
        for (entry in batch) add(entry)
        return this
    }

    /**
     * Removes the entry for [path] at [stage], or every stage when [stage] is
     * `null`.
     */
    fun remove(path: String, stage: Int? = null): DirCacheBuilder {
        require(stage == null || stage in 0..3) {
            "index stage must be null or in 0..3, was $stage"
        }
        val pathBytes = path.encodeToByteArray()
        if (stage == null) {
            entries.keys.removeAll { it.path.contentEquals(pathBytes) }
        } else {
            entries.remove(EntryKey(pathBytes, stage))
        }
        return this
    }

    /** Removes all entries, keeping the configured version and extensions. */
    fun clear(): DirCacheBuilder {
        entries.clear()
        return this
    }

    /** Builds an immutable, sorted and validated [DirCache]. */
    fun build(): DirCache = DirCache(entries.values.toList(), version, extensions)

    private class EntryKey(val path: ByteArray, val stage: Int = 0) {
        override fun equals(other: Any?): Boolean =
            other is EntryKey &&
                stage == other.stage &&
                path.contentEquals(other.path)

        override fun hashCode(): Int = 31 * path.contentHashCode() + stage
    }
}
