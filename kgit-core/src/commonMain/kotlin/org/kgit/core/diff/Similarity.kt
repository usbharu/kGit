package org.kgit.core.diff

/**
 * Git's rename similarity estimator (`diffcore-delta.c`).
 *
 * Files are split into chunks terminated by LF or 64 bytes, each chunk is
 * hashed into a 2^17-ish table, and the number of destination bytes that can be
 * matched against source chunks is divided by the larger file size.
 */
object Similarity {
    private const val HASH_BASE = 107927L

    /** True when Git treats [data] as binary for diff purposes. */
    fun isBinary(data: ByteArray): Boolean {
        val limit = minOf(data.size, 8000)
        for (index in 0 until limit) {
            if (data[index] == 0.toByte()) return true
        }
        return false
    }

    /**
     * Returns a 0..100 score, or 0 when [minimumScore] cannot possibly be
     * reached because the sizes differ too much.
     */
    fun score(
        source: ByteArray,
        destination: ByteArray,
        minimumScore: Int = 50
    ): Int {
        val maxSize = maxOf(source.size, destination.size)
        val baseSize = minOf(source.size, destination.size)
        if (maxSize == 0) return 0
        val deltaSize = maxSize - baseSize
        if (maxSize.toLong() * (100 - minimumScore).toLong() < deltaSize.toLong() * 100L) {
            return 0
        }
        val isText = !isBinary(source) && !isBinary(destination)
        val sourceCounts = hashChunks(source, isText)
        val destinationCounts = hashChunks(destination, isText)
        val sourceKeys = sourceCounts.keys.sorted()
        val destinationKeys = destinationCounts.keys.sorted()
        var sourceIndex = 0
        var destinationIndex = 0
        var copied = 0L
        while (sourceIndex < sourceKeys.size) {
            val hash = sourceKeys[sourceIndex]
            while (destinationIndex < destinationKeys.size &&
                destinationKeys[destinationIndex] < hash
            ) {
                destinationIndex++
            }
            val sourceCount = sourceCounts.getValue(hash).toLong()
            var destinationCount = 0L
            if (destinationIndex < destinationKeys.size &&
                destinationKeys[destinationIndex] == hash
            ) {
                destinationCount = destinationCounts.getValue(
                    destinationKeys[destinationIndex]
                ).toLong()
                destinationIndex++
            }
            copied += minOf(sourceCount, destinationCount)
            sourceIndex++
        }
        return (copied * 100L / maxSize.toLong()).toInt()
    }

    private fun hashChunks(data: ByteArray, isText: Boolean): Map<Int, Int> {
        val counts = HashMap<Int, Int>()
        var position = 0
        var chunkLength = 0
        var accum1 = 0
        var accum2 = 0
        while (position < data.size) {
            val value = data[position].toInt() and 0xFF
            val old1 = accum1
            position++
            // Git ignores CR in a CRLF pair when the file is text.
            if (isText && value == '\r'.code && position < data.size &&
                data[position] == '\n'.code.toByte()
            ) {
                continue
            }
            accum1 = (accum1 shl 7) xor (accum2 ushr 25)
            accum2 = (accum2 shl 7) xor (old1 ushr 25)
            accum1 += value
            chunkLength++
            if (chunkLength < 64 && value != '\n'.code) continue
            val hash = chunkHash(accum1, accum2)
            counts[hash] = (counts[hash] ?: 0) + chunkLength
            chunkLength = 0
            accum1 = 0
            accum2 = 0
        }
        if (chunkLength > 0) {
            val hash = chunkHash(accum1, accum2)
            counts[hash] = (counts[hash] ?: 0) + chunkLength
        }
        return counts
    }

    private fun chunkHash(accum1: Int, accum2: Int): Int {
        val mixed = (
            (accum2.toLong() and 0xFFFFFFFFL) * 0x61L +
                (accum1.toLong() and 0xFFFFFFFFL)
            ) and 0xFFFFFFFFL
        return (mixed % HASH_BASE).toInt()
    }
}
