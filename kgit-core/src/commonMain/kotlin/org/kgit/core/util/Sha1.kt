package org.kgit.core.util

/**
 * Streaming SHA-1 implementation in pure Kotlin.
 *
 * The implementation is written against the FIPS 180-4 description and works on
 * every Kotlin Multiplatform target. Message length is tracked as a [Long], so
 * inputs larger than 2^32 bits are handled correctly (subject to available memory,
 * which is bounded by the final eight-byte bit-length field).
 *
 * Instances are not thread-safe.
 */
class Sha1Digest {
    private val state = intArrayOf(
        0x67452301,
        0xEFCDAB89.toInt(),
        0x98BADCFE.toInt(),
        0x10325476,
        0xC3D2E1F0.toInt()
    )
    private val block = ByteArray(BLOCK_BYTES)
    private var blockLength = 0
    private var totalLength = 0L

    /** Feeds all bytes from [data]. */
    fun update(data: ByteArray) {
        update(data, 0, data.size)
    }

    /** Feeds `data[offset until offset + length]`. */
    fun update(data: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && offset <= data.size && length >= 0 && length <= data.size - offset) {
            "invalid range: offset=$offset, length=$length, size=${data.size}"
        }
        if (length == 0) return

        totalLength += length
        var index = offset
        val end = offset + length

        if (blockLength > 0) {
            val needed = BLOCK_BYTES - blockLength
            val take = if (length < needed) length else needed
            data.copyInto(block, blockLength, index, index + take)
            blockLength += take
            index += take
            if (blockLength == BLOCK_BYTES) {
                processBlock(block, 0, state)
                blockLength = 0
            }
        }

        while (end - index >= BLOCK_BYTES) {
            processBlock(data, index, state)
            index += BLOCK_BYTES
        }

        if (index < end) {
            data.copyInto(block, 0, index, end)
            blockLength = end - index
        }
    }

    /**
     * Returns the SHA-1 digest of all bytes supplied so far.
     *
     * This method does **not** destroy or reset the digest state: it may be called
     * repeatedly, and [update] may be called again afterwards. Each call recomputes
     * the padded final block from a private snapshot, so it is somewhat more
     * expensive than a destructive finalization.
     */
    fun digest(): ByteArray {
        val stateCopy = state.copyOf()
        val blockCopy = block.copyOf()
        var length = blockLength

        blockCopy[length++] = 0x80.toByte()
        if (length > BLOCK_BYTES - 8) {
            while (length < BLOCK_BYTES) blockCopy[length++] = 0
            processBlock(blockCopy, 0, stateCopy)
            length = 0
        }
        while (length < BLOCK_BYTES - 8) blockCopy[length++] = 0

        val bitLength = totalLength * 8L
        var shift = 56
        while (shift >= 0) {
            blockCopy[length++] = (bitLength ushr shift).toByte()
            shift -= 8
        }
        processBlock(blockCopy, 0, stateCopy)

        val output = ByteArray(DIGEST_BYTES)
        var out = 0
        for (word in stateCopy) {
            output[out++] = (word ushr 24).toByte()
            output[out++] = (word ushr 16).toByte()
            output[out++] = (word ushr 8).toByte()
            output[out++] = word.toByte()
        }
        return output
    }

    private fun processBlock(data: ByteArray, offset: Int, h: IntArray) {
        val words = IntArray(80)
        var index = offset
        var word = 0
        while (word < 16) {
            val base = index
            words[word] = ((data[base].toInt() and 0xFF) shl 24) or
                ((data[base + 1].toInt() and 0xFF) shl 16) or
                ((data[base + 2].toInt() and 0xFF) shl 8) or
                (data[base + 3].toInt() and 0xFF)
            index += 4
            word++
        }
        while (word < 80) {
            val value = words[word - 3] xor words[word - 8] xor words[word - 14] xor words[word - 16]
            words[word] = (value shl 1) or (value ushr 31)
            word++
        }

        var a = h[0]
        var b = h[1]
        var c = h[2]
        var d = h[3]
        var e = h[4]

        word = 0
        while (word < 80) {
            val f: Int
            val k: Int
            when {
                word < 20 -> {
                    f = (b and c) or (b.inv() and d)
                    k = 0x5A827999
                }
                word < 40 -> {
                    f = b xor c xor d
                    k = 0x6ED9EBA1
                }
                word < 60 -> {
                    f = (b and c) or (b and d) or (c and d)
                    k = 0x8F1BBCDC.toInt()
                }
                else -> {
                    f = b xor c xor d
                    k = 0xCA62C1D6.toInt()
                }
            }
            val temp = ((a shl 5) or (a ushr 27)) + f + e + k + words[word]
            e = d
            d = c
            c = (b shl 30) or (b ushr 2)
            b = a
            a = temp
            word++
        }

        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
    }

    companion object {
        /** Size of a SHA-1 digest in bytes. */
        const val DIGEST_BYTES: Int = 20

        private const val BLOCK_BYTES = 64
    }
}

/** One-shot SHA-1 helpers. */
object Sha1 {
    /** Computes the SHA-1 digest of [data]. */
    fun digest(data: ByteArray): ByteArray {
        val digest = Sha1Digest()
        digest.update(data)
        return digest.digest()
    }

    /** Computes the SHA-1 digest of `data[offset until offset + length]`. */
    fun digest(data: ByteArray, offset: Int, length: Int): ByteArray {
        val digest = Sha1Digest()
        digest.update(data, offset, length)
        return digest.digest()
    }

    /** Computes the SHA-1 digest of the concatenation of [parts]. */
    fun digest(vararg parts: ByteArray): ByteArray {
        val digest = Sha1Digest()
        for (part in parts) digest.update(part)
        return digest.digest()
    }
}
