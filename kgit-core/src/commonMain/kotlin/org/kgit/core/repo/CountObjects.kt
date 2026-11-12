package org.kgit.core.repo

/**
 * Storage statistics matching the fields of `git count-objects`.
 *
 * Sizes use the same KiB convention as Git: one KiB is 1024 bytes. The loose
 * `size` field is the sum of logical file sizes; Git on many filesystems reports
 * allocated blocks instead, so the value can differ (documented in the command's
 * tests and architecture notes).
 *
 * @property count number of loose objects.
 * @property sizeKiB loose-object size in KiB.
 * @property inPack number of objects indexed by pack files.
 * @property packs number of pack/index pairs.
 * @property sizePackKiB total pack plus index file size in KiB.
 * @property prunePackable loose objects that also exist in a pack.
 * @property garbage files below `objects/xx` or `objects/pack` that are not
 * recognized object or pack files.
 * @property sizeGarbageKiB garbage size in KiB.
 */
data class CountObjectsStats(
    val count: Long,
    val sizeKiB: Long,
    val inPack: Long,
    val packs: Int,
    val sizePackKiB: Long,
    val prunePackable: Long,
    val garbage: Long,
    val sizeGarbageKiB: Long,
    val looseBytes: Long,
    val packBytes: Long,
    val garbageBytes: Long
)

/**
 * Computes the counters printed by `kgit count-objects`.
 *
 * The scan does not read object payloads. Pack indexes are parsed to count their
 * objects and to detect loose objects that are already packed; the pack files
 * themselves are only measured. A corrupt index is reported rather than counted
 * as empty.
 */
class CountObjects(private val repository: Repository) {
    /** Collects the current statistics. */
    fun count(): CountObjectsStats {
        val snapshot = ObjectStorageScan.scan(
            repository.gitDir,
            repository.limits.maxIndexSizeBytes
        )
        var inPack = 0L
        for (pack in snapshot.packs) inPack += pack.index.objectCount.toLong()
        var prunePackable = 0L
        for (loose in snapshot.loose) {
            if (snapshot.packs.any { it.index.contains(loose.id) }) prunePackable++
        }
        val looseBytes = snapshot.loose.sumOf { it.size }
        val packBytes = snapshot.packs.sumOf { it.packSize + it.indexSize }
        val garbageBytes = snapshot.garbage.sumOf { it.size }
        return CountObjectsStats(
            count = snapshot.loose.size.toLong(),
            sizeKiB = looseBytes / KIB,
            inPack = inPack,
            packs = snapshot.packs.size,
            sizePackKiB = packBytes / KIB,
            prunePackable = prunePackable,
            garbage = snapshot.garbage.size.toLong(),
            sizeGarbageKiB = garbageBytes / KIB,
            looseBytes = looseBytes,
            packBytes = packBytes,
            garbageBytes = garbageBytes
        )
    }

    /** Alias for [count]. */
    fun stats(): CountObjectsStats = count()

    companion object {
        private const val KIB = 1024L

        /**
         * Formats [stats] like `git count-objects`.
         *
         * @param verbose the `-v`/`--verbose` field list rather than the short
         * summary.
         * @param human the `-H` human-readable byte counts instead of KiB.
         */
        fun format(
            stats: CountObjectsStats,
            verbose: Boolean = false,
            human: Boolean = false
        ): String {
            if (!verbose) {
                // Git always uses the plural in the short form, even for one
                // object; only the verbose counters are singular.
                val sizeText = if (human) {
                    humanBytes(stats.looseBytes)
                } else {
                    "${stats.sizeKiB} kilobytes"
                }
                return "${stats.count} objects, $sizeText\n"
            }
            return buildString {
                append("count: ").append(stats.count).append('\n')
                append("size: ").append(sizeField(stats.looseBytes, stats.sizeKiB, human)).append('\n')
                append("in-pack: ").append(stats.inPack).append('\n')
                append("packs: ").append(stats.packs).append('\n')
                append("size-pack: ")
                    .append(sizeField(stats.packBytes, stats.sizePackKiB, human))
                    .append('\n')
                append("prune-packable: ").append(stats.prunePackable).append('\n')
                append("garbage: ").append(stats.garbage).append('\n')
                append("size-garbage: ")
                    .append(sizeField(stats.garbageBytes, stats.sizeGarbageKiB, human))
                    .append('\n')
            }
        }

        private fun sizeField(bytes: Long, kib: Long, human: Boolean): String =
            if (human) humanBytes(bytes) else kib.toString()

        /** Formats bytes using Git's binary units and two decimal places. */
        fun humanBytes(bytes: Long): String {
            if (bytes < KIB) return "$bytes bytes"
            var value = bytes.toDouble()
            var unit = 0
            while (value >= KIB.toDouble() && unit < UNITS.size - 1) {
                value /= KIB.toDouble()
                unit++
            }
            return "${twoDecimals(value)} ${UNITS[unit]}"
        }

        private fun twoDecimals(value: Double): String {
            val scaled = ((value * 100.0) + 0.5).toLong()
            val whole = scaled / 100L
            val fraction = scaled % 100L
            return "$whole.${fraction.toString().padStart(2, '0')}"
        }

        private val UNITS = listOf("bytes", "KiB", "MiB", "GiB", "TiB", "PiB")
    }
}
