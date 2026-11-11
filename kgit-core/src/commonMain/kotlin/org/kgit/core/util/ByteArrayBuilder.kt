package org.kgit.core.util

/**
 * A small growable byte buffer used to assemble Git object payloads and binary
 * structures without pulling in platform-specific I/O classes.
 *
 * The internal array is never exposed. [toByteArray] returns a copy.
 */
class ByteArrayBuilder(initialCapacity: Int = 32) {
    private var buffer: ByteArray = ByteArray(if (initialCapacity < 0) 0 else initialCapacity)
    private var count: Int = 0

    /** Number of bytes written so far. */
    val size: Int get() = count

    /** Returns the byte at [index]. */
    operator fun get(index: Int): Byte {
        require(index in 0 until count) { "index $index out of bounds for size $count" }
        return buffer[index]
    }

    /** Appends one byte. Only the low eight bits of [value] are used. */
    fun writeByte(value: Int) {
        ensureCapacity(count + 1)
        buffer[count++] = value.toByte()
    }

    /** Appends one byte. */
    fun writeByte(value: Byte) {
        ensureCapacity(count + 1)
        buffer[count++] = value
    }

    /** Appends all bytes from [bytes]. */
    fun write(bytes: ByteArray) {
        write(bytes, 0, bytes.size)
    }

    /** Appends `bytes[offset until offset + length]`. */
    fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && offset <= bytes.size && length >= 0 && length <= bytes.size - offset) {
            "invalid range: offset=$offset, length=$length, size=${bytes.size}"
        }
        if (length == 0) return
        ensureCapacity(count + length)
        bytes.copyInto(buffer, count, offset, offset + length)
        count += length
    }

    /**
     * Appends the UTF-8 bytes of [text].
     */
    fun writeUtf8(text: String) {
        write(text.encodeToByteArray())
    }

    /**
     * Appends [text] as ASCII.
     *
     * @throws IllegalArgumentException if [text] contains a non-ASCII character.
     */
    fun writeAscii(text: String) {
        for (character in text) {
            require(character.code < 0x80) { "non-ASCII character in ASCII text: '$character'" }
        }
        ensureCapacity(count + text.length)
        for (character in text) {
            buffer[count++] = character.code.toByte()
        }
    }

    /** Appends a 32-bit big-endian integer. */
    fun writeInt32Be(value: Int) {
        writeByte(value ushr 24)
        writeByte(value ushr 16)
        writeByte(value ushr 8)
        writeByte(value)
    }

    /** Returns a copy of the accumulated bytes. */
    fun toByteArray(): ByteArray = buffer.copyOf(count)

    private fun ensureCapacity(required: Int) {
        require(required >= 0) { "buffer size overflow" }
        if (required <= buffer.size) return
        var newSize = if (buffer.isEmpty()) 16 else buffer.size
        while (newSize < required) {
            val doubled = newSize shl 1
            newSize = if (doubled <= 0 || doubled < newSize) required else doubled
        }
        buffer = buffer.copyOf(newSize)
    }
}

/** Alias for [ByteArrayBuilder] for callers that prefer a writer-style name. */
typealias ByteWriter = ByteArrayBuilder
