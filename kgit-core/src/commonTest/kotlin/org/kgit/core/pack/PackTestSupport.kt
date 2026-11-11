package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Crc32
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib

/**
 * Test-only builders for small, fully valid pack and index files.
 *
 * They are deliberately written from the format documentation rather than
 * reusing production writers (there is no writer yet) so the reader tests fail
 * if the two sides share a mistaken assumption.
 */
internal object PackTestData {
    fun objectId(type: ObjectType, payload: ByteArray): ObjectId {
        val header = "${type.label} ${payload.size}\u0000".encodeToByteArray()
        return ObjectId(Sha1.digest(header, payload))
    }

    fun entryHeader(typeCode: Int, size: Long): ByteArray {
        val bytes = ArrayList<Byte>()
        var remaining = size
        var first = ((typeCode and 0x07) shl 4) or (remaining and 0x0F).toInt()
        remaining = remaining ushr 4
        if (remaining != 0L) first = first or 0x80
        bytes.add(first.toByte())
        while (remaining != 0L) {
            var value = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining != 0L) value = value or 0x80
            bytes.add(value.toByte())
        }
        return ByteArray(bytes.size) { bytes[it] }
    }

    fun encodeOfsDistance(distance: Long): ByteArray {
        require(distance > 0) { "distance must be positive" }
        val reversed = ArrayList<Byte>()
        var value = distance
        reversed.add((value and 0x7F).toByte())
        value = value ushr 7
        while (value != 0L) {
            value -= 1
            reversed.add((0x80 or (value and 0x7F).toInt()).toByte())
            value = value ushr 7
        }
        return ByteArray(reversed.size) { reversed[reversed.size - 1 - it] }
    }

    fun literalDelta(baseSize: Int, result: ByteArray): ByteArray {
        val output = ByteArrayBuilder()
        writeVarint(output, baseSize.toLong())
        writeVarint(output, result.size.toLong())
        var offset = 0
        while (offset < result.size) {
            val length = minOf(127, result.size - offset)
            output.writeByte(length)
            output.write(result, offset, length)
            offset += length
        }
        return output.toByteArray()
    }

    fun buildIndexV2(entries: List<BuiltEntry>, packChecksum: ByteArray): ByteArray {
        val sorted = entries.sortedBy { it.id.name() }
        val output = ByteArrayBuilder()
        output.writeInt32Be(0xFF744F63.toInt())
        output.writeInt32Be(2)
        writeFanout(output, sorted)

        for (entry in sorted) output.write(entry.id.toByteArray())
        for (entry in sorted) output.writeInt32Be(entry.crc32)
        val largeOffsets = ArrayList<Long>()
        for (entry in sorted) {
            if (entry.offset >= 0x80000000L) {
                output.writeInt32Be(0x80000000.toInt() or largeOffsets.size)
                largeOffsets.add(entry.offset)
            } else {
                output.writeInt32Be(entry.offset.toInt())
            }
        }
        for (offset in largeOffsets) {
            output.writeByte((offset ushr 56).toInt())
            output.writeByte((offset ushr 48).toInt())
            output.writeByte((offset ushr 40).toInt())
            output.writeByte((offset ushr 32).toInt())
            output.writeByte((offset ushr 24).toInt())
            output.writeByte((offset ushr 16).toInt())
            output.writeByte((offset ushr 8).toInt())
            output.writeByte(offset.toInt())
        }
        output.write(packChecksum)
        val body = output.toByteArray()
        return body + Sha1.digest(body)
    }

    fun buildIndexV1(entries: List<BuiltEntry>, packChecksum: ByteArray): ByteArray {
        val sorted = entries.sortedBy { it.id.name() }
        val output = ByteArrayBuilder()
        writeFanout(output, sorted)
        for (entry in sorted) {
            require(entry.offset in 0..0xFFFFFFFFL) { "v1 offsets are 32-bit" }
            output.writeInt32Be(entry.offset.toInt())
            output.write(entry.id.toByteArray())
        }
        output.write(packChecksum)
        val body = output.toByteArray()
        return body + Sha1.digest(body)
    }

    /** Recomputes the trailing index checksum after deliberately corrupting data. */
    fun resealIndex(data: ByteArray): ByteArray {
        require(data.size >= 20)
        val body = data.copyOfRange(0, data.size - 20)
        return body + Sha1.digest(body)
    }

    private fun writeFanout(output: ByteArrayBuilder, sorted: List<BuiltEntry>) {
        val counts = IntArray(256)
        for (entry in sorted) counts[entry.id.byteAt(0)]++
        var cumulative = 0
        for (count in counts) {
            cumulative += count
            output.writeInt32Be(cumulative)
        }
    }

    private fun writeVarint(output: ByteArrayBuilder, value: Long) {
        var remaining = value
        while (true) {
            var byte = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining != 0L) byte = byte or 0x80
            output.writeByte(byte)
            if (remaining == 0L) return
        }
    }
}

internal data class BuiltEntry(
    val id: ObjectId,
    val type: ObjectType,
    val payload: ByteArray,
    val offset: Long,
    val crc32: Int
)

internal data class PackFixture(
    val pack: ByteArray,
    val index: ByteArray,
    val entries: List<BuiltEntry>,
    val packChecksum: ByteArray
) {
    fun entry(id: ObjectId): BuiltEntry = entries.first { it.id == id }

    fun writeTo(store: org.kgit.core.fs.FileStore, name: String = "pack-test") {
        store.write("objects/pack/$name.pack", pack)
        store.write("objects/pack/$name.idx", index)
    }
}

internal class PackBuilder(private val packVersion: Int = 2) {
    private data class Pending(
        val id: ObjectId,
        val type: ObjectType,
        val payload: ByteArray,
        val bytes: ByteArray,
        val offset: Long
    )

    private val pending = ArrayList<Pending>()
    private val offsets = HashMap<Long, Pair<ObjectType, Int>>()
    private val ids = HashMap<ObjectId, Pair<ObjectType, Int>>()
    private var nextOffset = 12L

    fun addBase(type: ObjectType, payload: ByteArray): Long {
        val offset = nextOffset
        val body = Zlib.deflate(payload)
        val entry = PackTestData.entryHeader(type.code, payload.size.toLong()) + body
        record(Pending(PackTestData.objectId(type, payload), type, payload, entry, offset))
        offsets[offset] = type to payload.size
        ids[PackTestData.objectId(type, payload)] = type to payload.size
        return offset
    }

    fun addOfsDelta(baseOffset: Long, resultPayload: ByteArray): Long {
        val (baseType, baseSize) = offsets[baseOffset]
            ?: error("no base entry at offset $baseOffset")
        val offset = nextOffset
        val delta = PackTestData.literalDelta(baseSize, resultPayload)
        val bytes = PackTestData.entryHeader(6, delta.size.toLong()) +
            PackTestData.encodeOfsDistance(offset - baseOffset) +
            Zlib.deflate(delta)
        record(
            Pending(
                PackTestData.objectId(baseType, resultPayload),
                baseType,
                resultPayload,
                bytes,
                offset
            )
        )
        offsets[offset] = baseType to resultPayload.size
        return offset
    }

    fun addRefDelta(baseId: ObjectId, resultPayload: ByteArray): Long {
        val (baseType, baseSize) = ids[baseId]
            ?: error("no base object $baseId")
        return addRefDeltaById(baseId, baseType, baseSize, resultPayload)
    }

    fun addRefDeltaById(
        baseId: ObjectId,
        baseType: ObjectType,
        baseSize: Int,
        resultPayload: ByteArray
    ): Long {
        val offset = nextOffset
        val delta = PackTestData.literalDelta(baseSize, resultPayload)
        val bytes = PackTestData.entryHeader(7, delta.size.toLong()) +
            baseId.toByteArray() +
            Zlib.deflate(delta)
        record(
            Pending(
                PackTestData.objectId(baseType, resultPayload),
                baseType,
                resultPayload,
                bytes,
                offset
            )
        )
        offsets[offset] = baseType to resultPayload.size
        return offset
    }

    fun build(name: String = "pack-test"): PackFixture {
        val header = ByteArrayBuilder()
        header.writeAscii("PACK")
        header.writeInt32Be(packVersion)
        header.writeInt32Be(pending.size)
        for (entry in pending) header.write(entry.bytes)
        val body = header.toByteArray()
        val checksum = Sha1.digest(body)
        val pack = body + checksum
        val built = pending.map {
            BuiltEntry(it.id, it.type, it.payload, it.offset, Crc32.crc32(it.bytes))
        }
        val index = PackTestData.buildIndexV2(built, checksum)
        return PackFixture(pack, index, built, checksum)
    }

    private fun record(entry: Pending) {
        pending.add(entry)
        nextOffset += entry.bytes.size.toLong()
        ids[entry.id] = entry.type to entry.payload.size
    }
}
