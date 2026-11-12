package org.kgit.core.repo

import org.kgit.core.pack.PackFile
import org.kgit.core.pack.PackWriter
import org.kgit.core.storage.ObjectDatabase

/**
 * Size and traversal limits used by a repository's object database and pack
 * writer.
 *
 * Defaults match the historical hard-coded values. A caller may pass this
 * object to [Repository.open], [Repository.init], or the `JvmRepository`
 * factories, or set the equivalent `kgit.*` configuration keys before opening
 * the repository:
 *
 * ```
 * [kgit]
 *     maxObjectSizeBytes = 268435456
 *     maxIndexSizeBytes = 1073741824
 *     maxDeltaDepth = 4095
 *     maxCumulativeDeltaBytes = 1073741824
 *     maxPackSizeBytes = 1073741824
 *     maxPackObjects = 2147483647
 * ```
 *
 * The pack writer assembles one complete pack in memory and never emits deltas.
 * Raising [maxPackSizeBytes] therefore raises peak memory use roughly in
 * proportion; very large repositories need either a raised limit and a matching
 * heap or an external repack.
 */
data class RepositoryLimits(
    /** Largest loose or packed object payload read or written. */
    val maxObjectSizeBytes: Int = ObjectDatabase.DEFAULT_MAX_OBJECT_SIZE_BYTES,
    /** Largest `.idx` file read from disk. */
    val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    /** Maximum delta links including bases resolved in another pack. */
    val maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
    /** Maximum bytes inflated while resolving one object across packs. */
    val maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES,
    /** Maximum single pack assembled by [PackWriter]. */
    val maxPackSizeBytes: Long = PackWriter.DEFAULT_MAX_PACK_SIZE_BYTES,
    /** Maximum objects in one written pack. */
    val maxPackObjects: Int = PackWriter.DEFAULT_MAX_OBJECT_COUNT
) {
    init {
        require(maxObjectSizeBytes > 0) {
            "maxObjectSizeBytes must be positive, was $maxObjectSizeBytes"
        }
        require(maxIndexSizeBytes >= 0) {
            "maxIndexSizeBytes must not be negative: $maxIndexSizeBytes"
        }
        require(maxDeltaDepth >= 0) {
            "maxDeltaDepth must not be negative: $maxDeltaDepth"
        }
        require(maxCumulativeDeltaBytes >= 0) {
            "maxCumulativeDeltaBytes must not be negative: $maxCumulativeDeltaBytes"
        }
        require(maxPackSizeBytes >= PackWriter.EMPTY_PACK_SIZE) {
            "maxPackSizeBytes must be at least ${PackWriter.EMPTY_PACK_SIZE}: $maxPackSizeBytes"
        }
        require(maxPackObjects >= 0) {
            "maxPackObjects must not be negative: $maxPackObjects"
        }
    }

    companion object {
        private const val SECTION = "kgit"

        /** Reads overrides from [config], retaining the default for absent keys. */
        fun fromConfig(config: GitConfig): RepositoryLimits {
            val defaults = RepositoryLimits()
            return RepositoryLimits(
                maxObjectSizeBytes = intValue(
                    config,
                    "maxObjectSizeBytes",
                    defaults.maxObjectSizeBytes
                ),
                maxIndexSizeBytes = config.getLong(SECTION, null, "maxIndexSizeBytes")
                    ?: defaults.maxIndexSizeBytes,
                maxDeltaDepth = intValue(
                    config,
                    "maxDeltaDepth",
                    defaults.maxDeltaDepth
                ),
                maxCumulativeDeltaBytes = config
                    .getLong(SECTION, null, "maxCumulativeDeltaBytes")
                    ?: defaults.maxCumulativeDeltaBytes,
                maxPackSizeBytes = config.getLong(SECTION, null, "maxPackSizeBytes")
                    ?: defaults.maxPackSizeBytes,
                maxPackObjects = intValue(
                    config,
                    "maxPackObjects",
                    defaults.maxPackObjects
                )
            )
        }

        private fun intValue(config: GitConfig, key: String, default: Int): Int {
            val value = config.getLong(SECTION, null, key) ?: return default
            require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                "kgit.$key is outside the Int range: $value"
            }
            return value.toInt()
        }
    }
}
