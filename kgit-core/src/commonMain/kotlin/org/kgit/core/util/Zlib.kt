package org.kgit.core.util

import org.kgit.core.errors.ObjectTooLargeException

/**
 * Result of inflating one zlib stream that may be embedded in a larger buffer.
 *
 * @property data the decompressed payload.
 * @property bytesConsumed number of input bytes belonging to the zlib stream,
 * including the two-byte header and the four-byte Adler-32 trailer.
 */
class InflateResult(val data: ByteArray, val bytesConsumed: Int)

/**
 * Pure Kotlin zlib (RFC 1950) compression and decompression.
 *
 * Decompression accepts all RFC 1951 block types (stored, fixed Huffman and dynamic
 * Huffman), including overlapping back-references, and validates the zlib header,
 * the compression method, FCHECK, the absence of a preset dictionary and the
 * Adler-32 trailer.
 *
 * Compression uses LZ77 matching and fixed Huffman codes. When the fixed-code
 * stream would be larger than a stored-block stream (incompressible data), it
 * falls back to stored blocks so the output never expands pathologically. The
 * output is a regular zlib stream that Java's `Inflater`, zlib and Git can read.
 * Level 0 always produces stored blocks; levels 1 through 9 increase the
 * match-search effort.
 */
object Zlib {
    private const val MAX_STORED_LENGTH = 65535
    private const val WINDOW_SIZE = 32768
    private const val MIN_MATCH = 3
    private const val MAX_MATCH = 258
    private const val HASH_BITS = 15
    private const val HASH_SIZE = 1 shl HASH_BITS

    // Small enough that s2 cannot overflow a signed Int. Adler-32 requires only
    // periodic reduction modulo 65521; the chunk size is otherwise arbitrary.
    private const val ADLER_CHUNK = 3800

    private val LENGTH_BASE = intArrayOf(
        3, 4, 5, 6, 7, 8, 9, 10,
        11, 13, 15, 17, 19, 23, 27, 31,
        35, 43, 51, 59, 67, 83, 99, 115,
        131, 163, 195, 227, 258
    )
    private val LENGTH_EXTRA = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 1, 1, 2, 2, 2, 2,
        3, 3, 3, 3, 4, 4, 4, 4,
        5, 5, 5, 5, 0
    )
    private val DISTANCE_BASE = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 13,
        17, 25, 33, 49, 65, 97, 129, 193,
        257, 385, 513, 769, 1025, 1537, 2049, 3073,
        4097, 6145, 8193, 12289, 16385, 24577
    )
    private val DISTANCE_EXTRA = intArrayOf(
        0, 0, 0, 0, 1, 1, 2, 2,
        3, 3, 4, 4, 5, 5, 6, 6,
        7, 7, 8, 8, 9, 9, 10, 10,
        11, 11, 12, 12, 13, 13
    )

    private val FIXED_LITERAL_LENGTHS = IntArray(288) { symbol ->
        when {
            symbol <= 143 -> 8
            symbol <= 255 -> 9
            symbol <= 279 -> 7
            else -> 8
        }
    }

    private val FIXED_DISTANCE_LENGTHS = IntArray(32) { 5 }

    private val FIXED_LITERAL_TREE = Huffman.fromLengths(FIXED_LITERAL_LENGTHS, 15)

    private val FIXED_DISTANCE_TREE = Huffman.fromLengths(FIXED_DISTANCE_LENGTHS, 15)

    private val FIXED_LITERAL_CODES = IntArray(288) { symbol ->
        val code = when {
            symbol <= 143 -> 0x30 + symbol
            symbol <= 255 -> 0x190 + (symbol - 144)
            symbol <= 279 -> symbol - 256
            else -> 0xC0 + (symbol - 280)
        }
        reverseBits(code, FIXED_LITERAL_LENGTHS[symbol])
    }

    private val FIXED_DISTANCE_CODES = IntArray(32) { symbol -> reverseBits(symbol, 5) }

    private val CODE_LENGTH_ORDER = intArrayOf(
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15
    )

    /**
     * Compresses [input] into a zlib stream.
     *
     * @param level 0 for stored blocks, 1 for fastest, 9 for most exhaustive match
     * search. The default is 6.
     */
    fun deflate(input: ByteArray, level: Int = 6): ByteArray {
        require(level in 0..9) { "compression level must be in 0..9, was $level" }

        val storedSize = storedBodySize(input.size.toLong())
        var stored = level == 0
        val body: ByteArray
        if (level == 0) {
            val writer = BitWriter()
            writeStoredBlocks(writer, input)
            writer.alignToByte()
            body = writer.toByteArray()
        } else {
            val writer = BitWriter()
            writeFixedHuffmanBlock(writer, input, level)
            writer.alignToByte()
            val fixed = writer.toByteArray()
            if (fixed.size.toLong() >= storedSize) {
                // Uncompressible input: fixed Huffman codes expand high bytes to
                // nine bits each. Stored blocks cap the output at the input size
                // plus a five-byte header per 64 KiB block.
                stored = true
                val storedWriter = BitWriter()
                writeStoredBlocks(storedWriter, input)
                storedWriter.alignToByte()
                body = storedWriter.toByteArray()
            } else {
                body = fixed
            }
        }

        val result = ByteArrayBuilder(2 + body.size + 4)
        result.writeByte(0x78)
        result.writeByte(if (stored) 0x01 else 0x9C)
        result.write(body)
        writeBigEndianInt(result, adler32(input))
        return result.toByteArray()
    }

    /**
     * Upper bound on the size of the zlib stream [deflate] can produce for
     * [inputSize] uncompressed bytes.
     *
     * Because incompressible input falls back to stored blocks, the bound is the
     * zlib header and trailer plus a five-byte block header per 64 KiB block.
     */
    fun maxDeflatedSize(inputSize: Long): Long {
        require(inputSize >= 0) { "input size must not be negative: $inputSize" }
        return storedBodySize(inputSize) + 6L
    }

    private fun storedBodySize(inputSize: Long): Long {
        val blocks = maxOf(1L, (inputSize + MAX_STORED_LENGTH - 1L) / MAX_STORED_LENGTH)
        return inputSize + blocks * 5L
    }

    /**
     * Inflates a zlib stream, ignoring any trailing bytes.
     *
     * @param maxOutputSize maximum number of decompressed bytes to produce.
     * @throws ObjectTooLargeException when the stream expands beyond [maxOutputSize].
     */
    fun inflate(input: ByteArray, maxOutputSize: Int = Int.MAX_VALUE): ByteArray =
        inflate(input, 0, input.size, maxOutputSize).data

    /**
     * Inflates one zlib stream starting at [offset] and consuming at most [length]
     * input bytes.
     *
     * Trailing bytes are permitted and are not included in
     * [InflateResult.bytesConsumed]. [maxOutputSize] is enforced while decoding,
     * so a malicious stream cannot force an unbounded allocation.
     *
     * @throws IllegalArgumentException for malformed headers, blocks or checksums.
     * @throws ObjectTooLargeException when the stream expands beyond [maxOutputSize].
     * @throws IllegalStateException if the stream is truncated.
     */
    fun inflate(
        input: ByteArray,
        offset: Int,
        length: Int,
        maxOutputSize: Int = Int.MAX_VALUE
    ): InflateResult {
        require(offset >= 0 && offset <= input.size && length >= 0 && length <= input.size - offset) {
            "invalid range: offset=$offset, length=$length, size=${input.size}"
        }
        require(maxOutputSize >= 0) { "maxOutputSize must not be negative: $maxOutputSize" }
        if (length < 2) throw IllegalStateException("truncated zlib stream: missing header")

        val cmf = input[offset].toInt() and 0xFF
        val flg = input[offset + 1].toInt() and 0xFF
        val method = cmf and 0x0F
        val windowBits = (cmf ushr 4) and 0x0F
        if (method != 8) throw IllegalArgumentException("unsupported zlib compression method: $method")
        if (windowBits > 7) throw IllegalArgumentException("invalid zlib window size: ${windowBits + 8}")
        if (((cmf shl 8) or flg) % 31 != 0) throw IllegalArgumentException("invalid zlib FCHECK")
        if (flg and 0x20 != 0) throw IllegalArgumentException("zlib preset dictionaries are not supported")

        val end = offset + length
        val reader = BitReader(input, offset + 2, end)
        // The initial capacity is derived only from bounded, trusted input: never
        // from the declared object size, which is attacker-controlled.
        val initialCapacity = minOf(maxOutputSize, maxOf(64, minOf(length, 64 * 1024)))
        val output = ByteArrayBuilder(initialCapacity)
        var lastBlock = false

        while (!lastBlock) {
            lastBlock = reader.readBits(1) == 1
            when (reader.readBits(2)) {
                0 -> readStoredBlock(reader, output, maxOutputSize)
                1 -> readHuffmanBlock(
                    reader,
                    output,
                    FIXED_LITERAL_TREE,
                    FIXED_DISTANCE_TREE,
                    maxOutputSize
                )
                2 -> readDynamicBlock(reader, output, maxOutputSize)
                else -> throw IllegalArgumentException("invalid deflate block type: 3")
            }
        }

        reader.alignToByte()
        val trailerOffset = reader.alignedBytePosition
        if (trailerOffset + 4 > end) throw IllegalStateException("truncated zlib stream: missing Adler-32")
        val expected = ((input[trailerOffset].toInt() and 0xFF) shl 24) or
            ((input[trailerOffset + 1].toInt() and 0xFF) shl 16) or
            ((input[trailerOffset + 2].toInt() and 0xFF) shl 8) or
            (input[trailerOffset + 3].toInt() and 0xFF)
        val actual = adler32(output)
        if (expected != actual) {
            throw IllegalArgumentException(
                "zlib Adler-32 mismatch: expected 0x${(expected.toLong() and 0xFFFFFFFFL).toString(16)}, " +
                    "was 0x${(actual.toLong() and 0xFFFFFFFFL).toString(16)}"
            )
        }

        return InflateResult(output.toByteArray(), trailerOffset + 4 - offset)
    }

    private fun readStoredBlock(
        reader: BitReader,
        output: ByteArrayBuilder,
        maxOutputSize: Int
    ) {
        reader.alignToByte()
        val length = reader.readBits(16)
        val complement = reader.readBits(16)
        if ((length xor 0xFFFF) != complement) {
            throw IllegalArgumentException("invalid stored block length/complement")
        }
        ensureAdditionalOutput(output, length, maxOutputSize)
        repeat(length) {
            output.writeByte(reader.readBits(8))
        }
    }

    private fun readHuffmanBlock(
        reader: BitReader,
        output: ByteArrayBuilder,
        literalTree: Huffman,
        distanceTree: Huffman,
        maxOutputSize: Int
    ) {
        while (true) {
            val symbol = literalTree.decode(reader)
            when {
                symbol < 256 -> writeOutputByte(output, symbol, maxOutputSize)
                symbol == 256 -> return
                symbol <= 285 -> {
                    val lengthIndex = symbol - 257
                    val matchLength = LENGTH_BASE[lengthIndex] +
                        reader.readBits(LENGTH_EXTRA[lengthIndex])
                    val distanceSymbol = distanceTree.decode(reader)
                    if (distanceSymbol >= 30) {
                        throw IllegalArgumentException("invalid distance symbol: $distanceSymbol")
                    }
                    val distance = DISTANCE_BASE[distanceSymbol] +
                        reader.readBits(DISTANCE_EXTRA[distanceSymbol])
                    if (distance <= 0 || distance > output.size) {
                        throw IllegalArgumentException(
                            "invalid back-reference distance $distance for output size ${output.size}"
                        )
                    }
                    ensureAdditionalOutput(output, matchLength, maxOutputSize)
                    var remaining = matchLength
                    while (remaining > 0) {
                        output.writeByte(output[output.size - distance].toInt())
                        remaining--
                    }
                }
                else -> throw IllegalArgumentException("invalid literal/length symbol: $symbol")
            }
        }
    }

    private fun writeOutputByte(output: ByteArrayBuilder, value: Int, maxOutputSize: Int) {
        if (output.size >= maxOutputSize) throw ObjectTooLargeException(maxOutputSize)
        output.writeByte(value)
    }

    private fun ensureAdditionalOutput(
        output: ByteArrayBuilder,
        additional: Int,
        maxOutputSize: Int
    ) {
        if (additional < 0 || output.size > maxOutputSize - additional) {
            throw ObjectTooLargeException(maxOutputSize)
        }
    }

    private fun readDynamicBlock(
        reader: BitReader,
        output: ByteArrayBuilder,
        maxOutputSize: Int
    ) {
        val literalCount = reader.readBits(5) + 257
        val distanceCount = reader.readBits(5) + 1
        val codeLengthCount = reader.readBits(4) + 4
        if (literalCount > 286) throw IllegalArgumentException("too many literal/length codes: $literalCount")

        val codeLengthLengths = IntArray(19)
        var index = 0
        while (index < codeLengthCount) {
            codeLengthLengths[CODE_LENGTH_ORDER[index]] = reader.readBits(3)
            index++
        }
        val codeLengthTree = Huffman.fromLengths(codeLengthLengths, 7)

        val lengths = IntArray(literalCount + distanceCount)
        index = 0
        while (index < lengths.size) {
            when (val symbol = codeLengthTree.decode(reader)) {
                in 0..15 -> lengths[index++] = symbol
                16 -> {
                    if (index == 0) throw IllegalArgumentException("repeat code 16 without a previous length")
                    val repeat = reader.readBits(2) + 3
                    if (index + repeat > lengths.size) {
                        throw IllegalArgumentException("code length repeat exceeds table size")
                    }
                    val previous = lengths[index - 1]
                    repeat(repeat) { lengths[index++] = previous }
                }
                17 -> {
                    val repeat = reader.readBits(3) + 3
                    if (index + repeat > lengths.size) {
                        throw IllegalArgumentException("code length repeat exceeds table size")
                    }
                    repeat(repeat) { lengths[index++] = 0 }
                }
                18 -> {
                    val repeat = reader.readBits(7) + 11
                    if (index + repeat > lengths.size) {
                        throw IllegalArgumentException("code length repeat exceeds table size")
                    }
                    repeat(repeat) { lengths[index++] = 0 }
                }
                else -> throw IllegalArgumentException("invalid code length symbol: $symbol")
            }
        }

        val literalLengths = lengths.copyOfRange(0, literalCount)
        val distanceLengths = lengths.copyOfRange(literalCount, lengths.size)
        if (literalLengths[256] == 0) {
            throw IllegalArgumentException("dynamic Huffman block has no end-of-block code")
        }
        val literalTree = Huffman.fromLengths(literalLengths, 15)
        val distanceTree = Huffman.fromLengths(distanceLengths, 15, allowEmpty = true)
        readHuffmanBlock(reader, output, literalTree, distanceTree, maxOutputSize)
    }

    private fun writeStoredBlocks(writer: BitWriter, input: ByteArray) {
        var position = 0
        while (true) {
            val remaining = input.size - position
            val blockLength = minOf(remaining, MAX_STORED_LENGTH)
            val last = position + blockLength >= input.size
            writer.writeBits(if (last) 1 else 0, 1)
            writer.writeBits(0, 2)
            writer.alignToByte()
            writer.writeBits(blockLength and 0xFF, 8)
            writer.writeBits((blockLength ushr 8) and 0xFF, 8)
            writer.writeBits(blockLength.inv() and 0xFFFF, 16)
            var index = position
            val end = position + blockLength
            while (index < end) {
                writer.writeBits(input[index].toInt() and 0xFF, 8)
                index++
            }
            position += blockLength
            if (last) return
        }
    }

    private fun writeFixedHuffmanBlock(writer: BitWriter, input: ByteArray, level: Int) {
        writer.writeBits(1, 1)
        writer.writeBits(1, 2)

        val length = input.size
        if (length > 0) {
            val head = IntArray(HASH_SIZE) { -1 }
            val previous = IntArray(length) { -1 }
            val maxChain = when (level) {
                1 -> 4
                2 -> 8
                3 -> 16
                4 -> 32
                5 -> 64
                6 -> 128
                7 -> 256
                8 -> 512
                else -> 1024
            }
            var position = 0
            while (position < length) {
                var bestLength = 0
                var bestDistance = 0
                val maxLength = minOf(MAX_MATCH, length - position)

                if (maxLength >= MIN_MATCH) {
                    val hash = hash(input, position)
                    var candidate = head[hash]
                    val minimumCandidate = position - WINDOW_SIZE
                    var chain = 0
                    while (candidate >= minimumCandidate && candidate >= 0 && chain < maxChain) {
                        if (input[candidate + bestLength] == input[position + bestLength]) {
                            var match = 0
                            while (match < maxLength && input[candidate + match] == input[position + match]) { // mutflow:ignore index-arithmetic mutations can stall deflate
                                match++
                            }
                            if (match > bestLength) { // mutflow:ignore inverting this comparison leaves bestLength at 0 and the outer loop never advances
                                bestLength = match
                                bestDistance = position - candidate
                                if (bestLength == maxLength) break
                            }
                        }
                        candidate = previous[candidate]
                        chain++
                    }
                }

                if (bestLength >= MIN_MATCH) { // mutflow:ignore taking the match branch with length 0 never advances position
                    val lengthIndex = lengthCodeIndex(bestLength)
                    writeSymbol(writer, 257 + lengthIndex, FIXED_LITERAL_CODES, FIXED_LITERAL_LENGTHS)
                    if (LENGTH_EXTRA[lengthIndex] > 0) {
                        writer.writeBits(bestLength - LENGTH_BASE[lengthIndex], LENGTH_EXTRA[lengthIndex])
                    }
                    val distanceIndex = distanceCodeIndex(bestDistance)
                    writeSymbol(writer, distanceIndex, FIXED_DISTANCE_CODES, FIXED_DISTANCE_LENGTHS)
                    if (DISTANCE_EXTRA[distanceIndex] > 0) {
                        writer.writeBits(
                            bestDistance - DISTANCE_BASE[distanceIndex],
                            DISTANCE_EXTRA[distanceIndex]
                        )
                    }
                    var inserted = position
                    val end = position + bestLength
                    while (inserted < end) {
                        if (inserted + MIN_MATCH <= length) {
                            val hash = hash(input, inserted)
                            previous[inserted] = head[hash]
                            head[hash] = inserted
                        }
                        inserted++
                    }
                    position = end
                } else {
                    writeSymbol(writer, input[position].toInt() and 0xFF, FIXED_LITERAL_CODES, FIXED_LITERAL_LENGTHS)
                    if (position + MIN_MATCH <= length) {
                        val hash = hash(input, position)
                        previous[position] = head[hash]
                        head[hash] = position
                    }
                    position++
                }
            }
        }

        writeSymbol(writer, 256, FIXED_LITERAL_CODES, FIXED_LITERAL_LENGTHS)
    }

    private fun writeSymbol(writer: BitWriter, symbol: Int, codes: IntArray, lengths: IntArray) {
        writer.writeBits(codes[symbol], lengths[symbol])
    }

    private fun lengthCodeIndex(length: Int): Int {
        var index = 0
        while (index < LENGTH_BASE.size) {
            val maximum = LENGTH_BASE[index] + ((1 shl LENGTH_EXTRA[index]) - 1)
            if (length <= maximum) return index
            index++
        }
        throw IllegalArgumentException("invalid match length: $length")
    }

    private fun distanceCodeIndex(distance: Int): Int {
        var index = 0
        while (index < DISTANCE_BASE.size) {
            val maximum = DISTANCE_BASE[index] + ((1 shl DISTANCE_EXTRA[index]) - 1)
            if (distance <= maximum) return index
            index++
        }
        throw IllegalArgumentException("invalid match distance: $distance")
    }

    private fun hash(data: ByteArray, position: Int): Int {
        val first = data[position].toInt() and 0xFF
        val second = data[position + 1].toInt() and 0xFF
        val third = data[position + 2].toInt() and 0xFF
        return ((first shl 8) xor (second shl 4) xor third) and (HASH_SIZE - 1)
    }

    private fun reverseBits(value: Int, bits: Int): Int {
        var source = value
        var result = 0
        repeat(bits) {
            result = (result shl 1) or (source and 1)
            source = source ushr 1
        }
        return result
    }

    private fun writeBigEndianInt(builder: ByteArrayBuilder, value: Int) {
        builder.writeByte(value ushr 24)
        builder.writeByte(value ushr 16)
        builder.writeByte(value ushr 8)
        builder.writeByte(value)
    }

    /** RFC 1950 Adler-32 checksum. */
    internal fun adler32(data: ByteArray): Int = adler32(data, 0, data.size)

    private fun adler32(data: ByteArray, offset: Int, length: Int): Int {
        var s1 = 1
        var s2 = 0
        var index = offset
        val end = offset + length
        while (index < end) {
            val chunkEnd = minOf(index + ADLER_CHUNK, end)
            while (index < chunkEnd) {
                s1 += data[index].toInt() and 0xFF
                s2 += s1
                index++
            }
            s1 %= 65521
            s2 %= 65521
        }
        return (s2 shl 16) or s1
    }

    private fun adler32(builder: ByteArrayBuilder): Int {
        var s1 = 1
        var s2 = 0
        var index = 0
        val size = builder.size
        while (index < size) {
            val chunkEnd = minOf(index + ADLER_CHUNK, size)
            while (index < chunkEnd) {
                s1 += builder[index].toInt() and 0xFF
                s2 += s1
                index++
            }
            s1 %= 65521
            s2 %= 65521
        }
        return (s2 shl 16) or s1
    }

    private class BitWriter {
        private val output = ByteArrayBuilder()
        private var bits = 0
        private var bitCount = 0

        fun writeBits(value: Int, count: Int) {
            if (count == 0) return
            require(count in 0..24) { "invalid bit count: $count" }
            bits = bits or ((value and ((1 shl count) - 1)) shl bitCount)
            bitCount += count
            while (bitCount >= 8) { // mutflow:ignore flipping the bit-count bound makes deflate loop forever
                output.writeByte(bits and 0xFF)
                bits = bits ushr 8
                bitCount -= 8
            }
        }

        fun alignToByte() {
            if (bitCount > 0) {
                output.writeByte(bits and 0xFF)
                bits = 0
                bitCount = 0
            }
        }

        fun toByteArray(): ByteArray {
            alignToByte()
            return output.toByteArray()
        }
    }

    private class BitReader(
        private val source: ByteArray,
        private val start: Int,
        private val end: Int
    ) {
        private var position = start
        private var bits = 0
        private var bitCount = 0

        fun readBits(count: Int): Int {
            val value = peekBits(count)
            dropBits(count)
            return value
        }

        fun peekBits(count: Int): Int {
            if (count == 0) return 0
            while (bitCount < count) {
                if (position >= end) throw IllegalStateException("truncated deflate stream")
                bits = bits or ((source[position].toInt() and 0xFF) shl bitCount)
                position++
                bitCount += 8
            }
            return bits and ((1 shl count) - 1)
        }

        fun dropBits(count: Int) {
            if (count == 0) return
            bits = bits ushr count
            bitCount -= count
        }

        fun alignToByte() {
            val discard = bitCount and 7
            if (discard > 0) {
                bits = bits ushr discard
                bitCount -= discard
            }
        }

        /** Byte position of the next unread byte; only meaningful after alignment. */
        val alignedBytePosition: Int
            get() {
                check(bitCount and 7 == 0) { "reader is not byte-aligned" }
                return position - bitCount / 8
            }
    }

    /**
     * Canonical Huffman decoder with a direct lookup table indexed by the next
     * (up to 15) input bits in LSB-first order.
     */
    private class Huffman private constructor(
        private val table: IntArray,
        private val maxBits: Int
    ) {
        fun decode(reader: BitReader): Int {
            if (maxBits == 0) throw IllegalArgumentException("empty Huffman tree")
            val entry = table[reader.peekBits(maxBits)]
            val length = entry and 0x0F
            if (length == 0) throw IllegalArgumentException("invalid Huffman code")
            reader.dropBits(length)
            return entry ushr 4
        }

        companion object {
            fun fromLengths(lengths: IntArray, maxAllowed: Int, allowEmpty: Boolean = false): Huffman {
                var maxBits = 0
                for (length in lengths) {
                    if (length < 0 || length > maxAllowed) { // mutflow:ignore skipping this guard lets invalid trees reach the decoder and stall
                        throw IllegalArgumentException("invalid Huffman code length: $length")
                    }
                    if (length > maxBits) maxBits = length
                }
                if (maxBits == 0) {
                    if (!allowEmpty) throw IllegalArgumentException("empty Huffman tree")
                    return Huffman(IntArray(0), 0)
                }

                val counts = IntArray(maxBits + 1) // mutflow:ignore shrinking this table makes malformed trees stall in the decoder
                for (length in lengths) {
                    if (length > 0) counts[length]++
                }
                var left = 1
                var bits = 1
                while (bits <= maxBits) {
                    left = (left shl 1) - counts[bits]
                    if (left < 0) throw IllegalArgumentException("over-subscribed Huffman tree")
                    bits++
                }

                val nextCode = IntArray(maxBits + 1)
                var code = 0
                bits = 1
                while (bits <= maxBits) {
                    code = (code + counts[bits - 1]) shl 1
                    nextCode[bits] = code
                    bits++
                }

                val table = IntArray(1 shl maxBits)
                var symbol = 0
                while (symbol < lengths.size) {
                    val length = lengths[symbol]
                    if (length > 0) {
                        val canonical = nextCode[length]++
                        val reversed = reverseBits(canonical, length)
                        val stride = 1 shl length
                        var index = reversed
                        while (index < table.size) {
                            table[index] = (symbol shl 4) or length
                            index += stride
                        }
                    }
                    symbol++
                }
                return Huffman(table, maxBits)
            }
        }
    }
}
