package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.repo.Repository
import org.kgit.core.repo.RepositoryLimits

/**
 * Result of verifying one pack/index pair.
 *
 * @property indexPath path of the verified `.idx` file.
 * @property entries every object with its resolved type, size, packed size,
 * offset and delta-chain metadata, in pack-offset order.
 * @property nonDeltaCount number of entries that are not deltas.
 * @property chainLengths count of delta entries per chain length, sorted by
 * length. A chain length of 1 means a delta directly against a non-delta base.
 * @property packPath display path of the matching `.pack`, derived from the
 * `.idx` path supplied to [VerifyPackService.verify]. When the input was a bare
 * file name and the store is rooted, the rooted path is shown instead of losing
 * the location.
 */
data class VerifyPackResult(
    val indexPath: String,
    val packPath: String,
    val packChecksum: ObjectId,
    val indexChecksum: ObjectId,
    val entries: List<PackEntryInfo>,
    val nonDeltaCount: Int,
    val chainLengths: Map<Int, Int>
)

/**
 * Verifies a `.idx` and its matching `.pack` and exposes entry metadata.
 *
 * Opening the pair validates the index checksum and fanout table, the pack
 * version/count, the pack SHA-1 trailer, and that the index points at the same
 * pack checksum. Walking every entry then verifies its CRC-32, zlib stream,
 * declared size, object hash, and delta chain. A corrupted pack therefore fails
 * with [org.kgit.core.errors.CorruptPackException] rather than producing
 * plausible-looking metadata.
 *
 * The limits normally come from [RepositoryLimits] so `verify-pack` validates a
 * pack with the same object-size, index-size, delta-depth, and cumulative
 * inflation budgets as normal repository reads. The primitive constructor keeps
 * the historical `(store, maxObjectSizeBytes)` call shape.
 *
 * The output format intentionally follows Git's `verify-pack` shape but is not
 * promised to be byte-for-byte identical.
 */
class VerifyPackService(
    private val store: FileStore,
    private val maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
    private val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    private val maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
    private val maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
) {
    /** Creates a verifier that uses exactly the repository's configured limits. */
    constructor(store: FileStore, limits: RepositoryLimits) : this(
        store = store,
        maxObjectSizeBytes = limits.maxObjectSizeBytes,
        maxIndexSizeBytes = limits.maxIndexSizeBytes,
        maxDeltaDepth = limits.maxDeltaDepth,
        maxCumulativeDeltaBytes = limits.maxCumulativeDeltaBytes
    )

    /** Creates a verifier for [repository]'s Git directory and configured limits. */
    constructor(repository: Repository) : this(repository.gitDir, repository.limits)

    /**
     * Reads and verifies [indexPath].
     *
     * @throws org.kgit.core.errors.CorruptPackException for malformed data,
     * checksum/CRC failures, an exceeded limit, or an unresolved delta base.
     * @throws org.kgit.core.errors.UnsupportedPackException for unsupported
     * pack or index versions.
     */
    fun verify(indexPath: String): VerifyPackResult {
        val actualIndex = if (indexPath.endsWith(".pack")) {
            indexPath.removeSuffix(".pack") + ".idx"
        } else {
            indexPath
        }
        require(actualIndex.endsWith(".idx")) {
            "pack index path must end with .idx: $indexPath"
        }
        val pack = PackFile.open(
            store = store,
            indexPath = actualIndex,
            maxObjectSizeBytes = maxObjectSizeBytes,
            maxIndexSizeBytes = maxIndexSizeBytes,
            maxDeltaDepth = maxDeltaDepth,
            maxCumulativeDeltaBytes = maxCumulativeDeltaBytes
        )
        val entries = pack.entryInfos()
        var nonDelta = 0
        val chains = LinkedHashMap<Int, Int>()
        for (entry in entries) {
            if (entry.deltaDepth == 0) {
                nonDelta++
            } else {
                chains[entry.deltaDepth] = (chains[entry.deltaDepth] ?: 0) + 1
            }
        }
        val sortedChains = chains.entries.sortedBy { it.key }.associate { it.key to it.value }
        return VerifyPackResult(
            indexPath = actualIndex,
            packPath = displayPackPath(pack.packPath),
            packChecksum = pack.index.packChecksum,
            indexChecksum = pack.index.indexChecksum,
            entries = entries,
            nonDeltaCount = nonDelta,
            chainLengths = sortedChains
        )
    }

    /**
     * Keeps the user-supplied location in the `: ok` line.
     *
     * A relative path with directories is already shown as given. Bare file
     * names (the CLI passes the index basename after rooting the store) are
     * joined to a [RootedFileStore]'s root so the final line does not degrade to
     * just `pack-....pack`.
     */
    private fun displayPackPath(packPath: String): String {
        if ('/' in packPath || '\\' in packPath) return packPath
        val root = (store as? RootedFileStore)?.rootPath ?: return packPath
        if (root.isEmpty() || root == ".") return packPath
        val separator = if (root.endsWith('/') || root.endsWith('\\')) "" else "/"
        return "$root$separator$packPath"
    }

    companion object {
        private const val DEFAULT_MAX_OBJECT_SIZE_BYTES = 256 * 1024 * 1024

        /** Convenience form for callers that do not need a reusable service. */
        fun verify(
            store: FileStore,
            indexPath: String,
            maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
            maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
            maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
            maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
        ): VerifyPackResult =
            VerifyPackService(
                store,
                maxObjectSizeBytes,
                maxIndexSizeBytes,
                maxDeltaDepth,
                maxCumulativeDeltaBytes
            ).verify(indexPath)

        /** Convenience form that applies a repository's configured limits. */
        fun verify(
            store: FileStore,
            indexPath: String,
            limits: RepositoryLimits
        ): VerifyPackResult =
            VerifyPackService(store, limits).verify(indexPath)

        /** Convenience form that verifies a pack with [repository]'s limits. */
        fun verify(
            repository: Repository,
            indexPath: String
        ): VerifyPackResult =
            VerifyPackService(repository).verify(indexPath)

        /**
         * Renders a [VerifyPackResult] in Git-like form.
         *
         * An empty pack has no summary counters in Git: `-s` prints nothing and
         * `-v` prints only the final `: ok` line.
         *
         * @param verbose include one line per object and the final `: ok` line.
         * @param summaryOnly only render the non-delta/chain-length summary.
         * When both are false (Git's default) verification is silent.
         */
        fun render(
            result: VerifyPackResult,
            verbose: Boolean = false,
            summaryOnly: Boolean = false
        ): String {
            val output = StringBuilder()
            if (!summaryOnly && verbose) {
                for (entry in result.entries) {
                    output.append(entry.id.name())
                    output.append(' ')
                    output.append(entry.type.label.padEnd(6))
                    output.append(' ')
                    output.append(entry.size)
                    output.append(' ')
                    output.append(entry.compressedSize)
                    output.append(' ')
                    output.append(entry.offset)
                    if (entry.deltaDepth > 0) {
                        output.append(' ')
                        output.append(entry.deltaDepth)
                        output.append(' ')
                        output.append(entry.baseId?.name() ?: "")
                    }
                    output.append('\n')
                }
            }
            if (result.entries.isNotEmpty() && (verbose || summaryOnly)) {
                appendCount(output, "non delta", result.nonDeltaCount)
                for ((length, count) in result.chainLengths) {
                    appendCount(output, "chain length = $length", count)
                }
            }
            if (!summaryOnly && verbose) {
                output.append(result.packPath).append(": ok\n")
            }
            return output.toString()
        }

        private fun appendCount(output: StringBuilder, label: String, count: Int) {
            output.append(label)
            output.append(": ")
            output.append(count)
            output.append(if (count == 1) " object" else " objects")
            output.append('\n')
        }

        /** Object type values are exposed for callers that format custom reports. */
        fun objectTypeLabel(type: ObjectType): String = type.label
    }
}
