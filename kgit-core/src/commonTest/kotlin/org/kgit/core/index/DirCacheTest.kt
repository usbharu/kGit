package org.kgit.core.index

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.objects.FileMode
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Sha1

@MutationTest
class DirCacheTest {
    private fun id(value: Int): ObjectId = ObjectId(ByteArray(20) { (value + it).toByte() })

    private fun entry(
        path: String,
        stage: Int = 0,
        mode: FileMode = FileMode.REGULAR_FILE,
        value: Int = 1
    ): DirCacheEntry = DirCacheEntry(
        path = path,
        objectId = id(value),
        mode = mode,
        stage = stage
    )

    @Test
    fun v2EntryLayoutAndChecksumAreCanonical() {
        val entry = DirCacheEntry(
            path = "a.txt",
            objectId = id(1),
            mode = FileMode.REGULAR_FILE,
            ctimeSeconds = 11,
            ctimeNanos = 22,
            mtimeSeconds = 33,
            mtimeNanos = 44,
            dev = 55,
            ino = 66,
            uid = 77,
            gid = 88,
            size = 99
        )
        val cache = DirCache(listOf(entry))
        val encoded = runUnderTest { cache.encode() }

        val entryLength = (62 + "a.txt".length + 8) and 0x7FFFFFF8
        assertEquals(12 + entryLength + 20, encoded.size)
        assertContentEquals("DIRC".encodeToByteArray(), encoded.copyOfRange(0, 4))
        assertEquals(2, readInt(encoded, 4))
        assertEquals(1, readInt(encoded, 8))

        val base = 12
        assertEquals(11, readInt(encoded, base))
        assertEquals(22, readInt(encoded, base + 4))
        assertEquals(33, readInt(encoded, base + 8))
        assertEquals(44, readInt(encoded, base + 12))
        assertEquals(55, readInt(encoded, base + 16))
        assertEquals(66, readInt(encoded, base + 20))
        assertEquals(FileMode.REGULAR_FILE.bits, readInt(encoded, base + 24))
        assertEquals(77, readInt(encoded, base + 28))
        assertEquals(88, readInt(encoded, base + 32))
        assertEquals(99, readInt(encoded, base + 36))
        assertContentEquals(id(1).toByteArray(), encoded.copyOfRange(base + 40, base + 60))
        assertEquals(5, readShort(encoded, base + 60) and 0x0FFF)
        assertContentEquals("a.txt".encodeToByteArray(), encoded.copyOfRange(base + 62, base + 67))
        assertEquals(0, encoded[base + 67].toInt())

        val checksumOffset = encoded.size - 20
        assertContentEquals(
            Sha1.digest(encoded, 0, checksumOffset),
            encoded.copyOfRange(checksumOffset, encoded.size)
        )

        val decoded = runUnderTest { DirCache.read(encoded) }
        assertEquals(2, decoded.version)
        assertEquals(listOf(entry), decoded.entries)
    }

    @Test
    fun assumeValidFitsInVersionTwoButExtendedFlagsRequireVersionThree() {
        val assume = entry("valid", value = 2).withAssumeValidForTest()
        val v2Cache = DirCache(listOf(assume), version = 2)
        val v2 = runUnderTest { DirCache.read(v2Cache.encode()) }
        assertTrue(v2.entries.single().assumeValid)

        val extended = DirCacheEntry(
            path = "extended",
            objectId = id(3),
            mode = FileMode.REGULAR_FILE,
            skipWorktree = true,
            intentToAdd = true
        )
        val v2Invalid = DirCache(listOf(extended), version = 2)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { v2Invalid.encode() }
        }

        val v3Cache = DirCache(listOf(extended), version = 3)
        val encoded = runUnderTest { v3Cache.encode() }
        val flags = readShort(encoded, 12 + 60)
        assertTrue(flags and 0x4000 != 0, "extended flag must be set")
        val decoded = runUnderTest { DirCache.read(encoded) }
        assertEquals(3, decoded.version)
        assertEquals(extended, decoded.entries.single())
        assertTrue(decoded.entries.single().skipWorktree)
        assertTrue(decoded.entries.single().intentToAdd)
    }

    @Test
    fun constructorSortsEntriesAndValidatesConflicts() {
        val entries = listOf(
            entry("b.txt"),
            entry("a.txt", stage = 2),
            entry("a.txt", stage = 1)
        )
        val cache = runUnderTest { DirCache(entries) }
        assertEquals(
            listOf("a.txt", "a.txt", "b.txt"),
            cache.entries.map { it.path }
        )
        assertEquals(listOf(1, 2), runUnderTest { cache.getEntries("a.txt") }.map { it.stage })
        assertNull(runUnderTest { cache.getEntry("a.txt", 0) })
        assertNull(runUnderTest { cache.getEntry("a.txt", 3) })
        assertEquals(3, runUnderTest { cache.size })
        assertEquals(2, runUnderTest { cache.entries("a.txt") }.size)
        assertEquals(3, runUnderTest { cache.entries(pathspec = "") }.size)

        val duplicate = listOf(entry("a"), entry("a"))
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCache(duplicate) }
        }
        val fileDirectoryConflict = listOf(entry("a"), entry("a/b"))
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCache(fileDirectoryConflict) }
        }
        // Stage 0 and conflict stages for the same path are mutually exclusive.
        val stageZeroAndConflict = listOf(entry("a"), entry("a", stage = 1))
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCache(stageZeroAndConflict) }
        }
        // Conflict stages are allowed to share paths, and only stage 0 takes
        // part in file/directory conflict validation.
        val conflictAndFile = listOf(entry("a", stage = 1), entry("a/b", stage = 0))
        runUnderTest { DirCache(conflictAndFile) }
    }

    @Test
    fun pathspecMatchingUsesDirectoryPrefixes() {
        val cache = DirCache(
            listOf(entry("a"), entry("dir/a.txt"), entry("dir/sub/b.txt"), entry("other/c.txt"))
        )
        assertEquals(
            listOf("dir/a.txt", "dir/sub/b.txt"),
            runUnderTest { cache.entries("dir") }.map { it.path }
        )
        assertEquals(
            listOf("dir/a.txt"),
            runUnderTest { cache.entries("dir/a.txt") }.map { it.path }
        )
        assertEquals(
            listOf("dir/a.txt", "dir/sub/b.txt"),
            runUnderTest { cache.entries("dir/") }.map { it.path }
        )
        assertEquals(cache.entries, runUnderTest { cache.entries(".") })
        assertTrue(runUnderTest { cache.entries("missing") }.isEmpty())
    }

    @Test
    fun extensionsAreReadPreservedAndVolatileOnesDroppedOnWrite() {
        val payload = DirCache(emptyList()).encode().let {
            it.copyOfRange(0, it.size - 20)
        }
        val tree = extensionBytes("TREE", byteArrayOf(1, 2))
        val reuc = extensionBytes("REUC", byteArrayOf(3))
        val unknownUpper = extensionBytes("ZZZZ", byteArrayOf(4))
        val rawPayload = payload + tree + reuc + unknownUpper
        val raw = rawPayload + Sha1.digest(rawPayload)

        val cache = runUnderTest { DirCache.read(raw) }
        assertEquals(listOf("TREE", "REUC", "ZZZZ"), cache.extensions.map { it.signature })

        val reencoded = runUnderTest { cache.encode() }
        assertFalse(containsBytes(reencoded, "TREE".encodeToByteArray()))
        assertTrue(containsBytes(reencoded, "REUC".encodeToByteArray()))
        assertTrue(containsBytes(reencoded, "ZZZZ".encodeToByteArray()))
        assertEquals(
            listOf("REUC", "ZZZZ"),
            runUnderTest { DirCache.read(reencoded) }.extensions.map { it.signature }
        )
    }

    @Test
    fun optionalUppercaseExtensionsArePreservedButMandatoryLowercaseAreRejected() {
        // Upper-case signatures are optional: Git permits a reader to ignore
        // them, so an unknown one must round-trip unchanged.
        val optional = runUnderTest { DirCache.read(indexWithExtension("QOPT", byteArrayOf(9, 8, 7))) }
        assertEquals(listOf("QOPT"), optional.extensions.map { it.signature })
        assertContentEquals(byteArrayOf(9, 8, 7), optional.extensions.single().data)
        val optionalEncoded = runUnderTest { optional.encode() }
        assertEquals(
            "QOPT",
            runUnderTest { DirCache.read(optionalEncoded) }.extensions.single().signature
        )

        // Lower-case signatures are mandatory. Ignoring one would rewrite an
        // index whose semantics kGit does not understand.
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(indexWithExtension("abcd", byteArrayOf(1))) }
        }.also { assertTrue(it.message!!.contains("unknown mandatory")) }

        // `link` is the known mandatory split-index extension and is not
        // supported, so it gets a specific diagnostic.
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(indexWithExtension("link", byteArrayOf(1))) }
        }.also { assertTrue(it.message!!.contains("split index")) }

        // TREE is a known optional extension and is accepted (then dropped on
        // rewrite because Git regenerates it).
        val withTree = runUnderTest { DirCache.read(indexWithExtension("TREE", byteArrayOf(1, 2))) }
        assertEquals(listOf("TREE"), withTree.extensions.map { it.signature })
        assertFalse(containsBytes(runUnderTest { withTree.encode() }, "TREE".encodeToByteArray()))
    }

    @Test
    fun checksumCorruptionTruncationAndTrailingBytesAreRejected() {
        val encoded = DirCache(listOf(entry("file"))).encode()

        val corrupted = encoded.copyOf()
        corrupted[20] = (corrupted[20].toInt() xor 0x01).toByte()
        assertFailsWith<CorruptIndexException> { runUnderTest { DirCache.read(corrupted) } }

        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(encoded.copyOfRange(0, encoded.size - 1)) }
        }
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(encoded + byteArrayOf(0)) }
        }
        assertFailsWith<CorruptIndexException> { runUnderTest { DirCache.read(ByteArray(0)) } }
    }

    @Test
    fun versionFourRoundTripsPrefixCompressedPaths() {
        val longPrefix = "a".repeat(100)
        val entries = listOf(
            entry("dir/one.txt", value = 1),
            entry("dir/sub/three.txt", value = 2),
            entry("dir/two.txt", value = 3),
            entry("$longPrefix/one.txt", value = 4),
            entry("$longPrefix/two.txt", value = 5)
        ).sortedBy { it.path }
        val cache = DirCache(entries, version = 4)
        val encoded = runUnderTest { cache.encode() }
        assertEquals(4, encoded[7].toInt() and 0xFF)
        val decoded = runUnderTest { DirCache.read(encoded) }
        assertEquals(4, decoded.version)
        assertEquals(cache, decoded)
    }

    @Test
    fun versionFourPrefixStripUsesGitVarintEncoding() {
        val vectors = listOf(
            0 to byteArrayOf(0x00),
            1 to byteArrayOf(0x01),
            127 to byteArrayOf(0x7F),
            128 to byteArrayOf(0x80.toByte(), 0x00),
            200 to byteArrayOf(0x80.toByte(), 0x48),
            16383 to byteArrayOf(0xFE.toByte(), 0x7F),
            16384 to byteArrayOf(0xFF.toByte(), 0x00)
        )
        for ((strip, expectedVarint) in vectors) {
            val firstPath = if (strip == 0) "a" else "a".repeat(strip)
            val secondPath = if (strip == 0) "a0" else "b"
            val cache = DirCache(
                listOf(entry(firstPath, value = 1), entry(secondPath, value = 2)),
                version = 4
            )
            val encoded = runUnderTest { cache.encode() }
            val firstLength = firstPath.encodeToByteArray().size
            val firstVarintOffset = 12 + 62
            assertContentEquals(
                byteArrayOf(0x00),
                encoded.copyOfRange(firstVarintOffset, firstVarintOffset + 1),
                "first version-4 entry must start with strip 0"
            )
            val secondVarintOffset = 12 + (62 + 1 + firstLength + 1) + 62
            assertContentEquals(
                expectedVarint,
                encoded.copyOfRange(secondVarintOffset, secondVarintOffset + expectedVarint.size),
                "Git varint for strip $strip"
            )
            assertEquals(cache, runUnderTest { DirCache.read(encoded) })
        }
    }

    @Test
    fun versionFourDecodesGitVarintPrefixStrips() {
        val vectors = listOf(
            0 to byteArrayOf(0x00),
            1 to byteArrayOf(0x01),
            127 to byteArrayOf(0x7F),
            128 to byteArrayOf(0x80.toByte(), 0x00),
            200 to byteArrayOf(0x80.toByte(), 0x48),
            16383 to byteArrayOf(0xFE.toByte(), 0x7F),
            16384 to byteArrayOf(0xFF.toByte(), 0x00)
        )
        for ((strip, encodedVarint) in vectors) {
            val firstPath = if (strip == 0) "a" else "a".repeat(strip)
            val suffix = if (strip == 0) "0" else "b"
            val expectedSecondPath = if (strip == 0) "a0" else "b"
            val raw = rawVersion4Index(
                listOf(
                    byteArrayOf(0x00) to firstPath.encodeToByteArray(),
                    encodedVarint to suffix.encodeToByteArray()
                )
            )
            val decoded = runUnderTest { DirCache.read(raw) }
            assertEquals(
                listOf(firstPath, expectedSecondPath),
                decoded.entries.map { it.path },
                "Git varint for strip $strip"
            )
        }
    }

    @Test
    fun versionFourRejectsTruncatedAndOverflowingPrefixVarints() {
        val truncated = rawVersion4Index(
            listOf(
                byteArrayOf(0x00) to "a".encodeToByteArray(),
                byteArrayOf(0x80.toByte()) to ByteArray(0)
            ),
            terminateLastEntry = false
        )
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(truncated) }
        }.also { assertTrue(it.message!!.contains("truncated version-4 index path")) }

        val overflowing = rawVersion4Index(
            listOf(
                byteArrayOf(0x00) to "a".encodeToByteArray(),
                ByteArray(16) { 0xFF.toByte() } to "b".encodeToByteArray()
            )
        )
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(overflowing) }
        }.also { assertTrue(it.message!!.contains("too large")) }

        val removesTooMuch = rawVersion4Index(
            listOf(
                byteArrayOf(0x00) to "a".encodeToByteArray(),
                byteArrayOf(0x80.toByte(), 0x48) to "b".encodeToByteArray()
            )
        )
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(removesTooMuch) }
        }.also { assertTrue(it.message!!.contains("removes 200 bytes")) }
    }

    @Test
    fun serializedEntriesMustAlreadyBeInCanonicalOrder() {
        val a = entry("a.txt")
        val b = entry("b.txt")

        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(rawIndex(listOf(b, a))) }
        }.also { assertTrue(it.message!!.contains("canonical order")) }

        val stageOne = entry("a.txt", stage = 1)
        val stageTwo = entry("a.txt", stage = 2)
        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(rawIndex(listOf(stageTwo, stageOne))) }
        }

        assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(rawIndex(listOf(a, a))) }
        }

        // The same conflict stages in canonical order are accepted; stage 0
        // and conflict stages may not coexist for one path, so `a` is omitted.
        val valid = runUnderTest { DirCache.read(rawIndex(listOf(stageOne, stageTwo, b))) }
        assertEquals(listOf("a.txt", "a.txt", "b.txt"), valid.entries.map { it.path })
    }

    @Test
    fun stageZeroAndConflictStagesCannotCoexistOnDisk() {
        val failure = assertFailsWith<CorruptIndexException> {
            runUnderTest { DirCache.read(rawIndex(listOf(entry("a.txt"), entry("a.txt", stage = 1)))) }
        }
        assertTrue(failure.message!!.contains("both stage 0 and conflict stages"))
    }

    @Test
    fun nameLengthFlagsMustAgreeWithTheStoredPath() {
        val encoded = DirCache(listOf(entry("abcdef"))).encode()
        val flagsOffset = 12 + 60

        val tooShort = encoded.copyOf()
        writeUInt16(tooShort, flagsOffset, 3)
        rechecksum(tooShort)
        assertFailsWith<CorruptIndexException> { runUnderTest { DirCache.read(tooShort) } }

        val longMarker = encoded.copyOf()
        writeUInt16(longMarker, flagsOffset, 0x0FFF)
        rechecksum(longMarker)
        assertFailsWith<CorruptIndexException> { runUnderTest { DirCache.read(longMarker) } }
    }

    @Test
    fun longPathsUseTheLengthMarkerAndRoundTrip() {
        val path = "a".repeat(5000)
        val cache = DirCache(listOf(DirCacheEntry(path, id(5), FileMode.REGULAR_FILE)))
        val encoded = runUnderTest { cache.encode() }
        val decoded = runUnderTest { DirCache.read(encoded) }
        assertEquals(path, decoded.entries.single().path)
        assertEquals(5000, decoded.entries.single().pathBytes.size)
    }

    @Test
    fun pathStageModeAndSizeValidationRejectsInvalidEntries() {
        for (path in listOf("", "/absolute", "a//b", "a/", ".", "a/./b", "a/../b")) {
            assertFailsWith<IllegalArgumentException>("path '$path'") {
                runUnderTest { DirCacheEntry(path, id(1), FileMode.REGULAR_FILE) }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCacheEntry("a\u0000b", id(1), FileMode.REGULAR_FILE) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCacheEntry("a", id(1), FileMode.REGULAR_FILE, stage = 4) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCacheEntry("a", id(1), FileMode.TREE) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCacheEntry("a", id(1), FileMode.REGULAR_FILE, size = -1) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                DirCacheEntry("a", id(1), FileMode.REGULAR_FILE, size = DirCacheEntry.MAX_SIZE + 1)
            }
        }
    }

    @Test
    fun withStatWithModeAndWithObjectIdPreserveOtherFields() {
        val original = DirCacheEntry(
            path = "file",
            objectId = id(1),
            mode = FileMode.REGULAR_FILE,
            assumeValid = true,
            ctimeSeconds = 7,
            ctimeNanos = 8
        )
        val stat = runUnderTest { original.withStat(1_234_567, 42) }
        assertEquals(1_234, stat.mtimeSeconds)
        assertEquals(567_000_000, stat.mtimeNanos)
        assertEquals(42, stat.size)
        assertEquals(7, stat.ctimeSeconds)
        assertEquals(8, stat.ctimeNanos)
        assertTrue(stat.assumeValid)

        val mode = runUnderTest { stat.withMode(FileMode.EXECUTABLE_FILE) }
        assertEquals(FileMode.EXECUTABLE_FILE, mode.mode)
        assertEquals(stat.size, mode.size)

        val objectId = runUnderTest { mode.withObjectId(id(2)) }
        assertEquals(id(2), objectId.objectId)
        assertEquals(FileMode.EXECUTABLE_FILE, objectId.mode)
        assertEquals(42, objectId.size)
        assertTrue(objectId.assumeValid)
    }

    @Test
    fun equalityUsesAllSerializedFieldsAndRawPathBytes() {
        val left = DirCacheEntry("file", id(1), FileMode.REGULAR_FILE, size = 3)
        val right = DirCacheEntry("file", id(1), FileMode.REGULAR_FILE, size = 3)
        assertEquals(left, right)
        assertEquals(left.hashCode(), right.hashCode())
        assertNotEquals(left, runUnderTest { left.withStat(1000, 3) })
        assertNotEquals(left, DirCacheEntry("file", id(1), FileMode.EXECUTABLE_FILE, size = 3))

        val bytes = runUnderTest { left.pathBytes }
        bytes[0] = 'X'.code.toByte()
        assertEquals("file", left.path, "pathBytes must return a defensive copy")
    }

    @Test
    fun extensionDataIsDefensivelyCopied() {
        val data = byteArrayOf(1, 2, 3)
        val extension = runUnderTest { IndexExtension("ABCD", data) }
        data[0] = 9
        assertContentEquals(byteArrayOf(1, 2, 3), runUnderTest { extension.data })
        val copy = runUnderTest { extension.data }
        copy[0] = 8
        assertContentEquals(byteArrayOf(1, 2, 3), runUnderTest { extension.data })
    }

    private fun DirCacheEntry.withAssumeValidForTest(): DirCacheEntry = DirCacheEntry(
        pathBytes = pathBytes,
        objectId = objectId,
        mode = mode,
        stage = stage,
        ctimeSeconds = ctimeSeconds,
        ctimeNanos = ctimeNanos,
        mtimeSeconds = mtimeSeconds,
        mtimeNanos = mtimeNanos,
        dev = dev,
        ino = ino,
        uid = uid,
        gid = gid,
        size = size,
        assumeValid = true
    )

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readShort(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun extensionBytes(signature: String, data: ByteArray): ByteArray {
        val result = ByteArray(8 + data.size)
        signature.encodeToByteArray().copyInto(result, 0)
        val length = data.size
        result[4] = (length ushr 24).toByte()
        result[5] = (length ushr 16).toByte()
        result[6] = (length ushr 8).toByte()
        result[7] = length.toByte()
        data.copyInto(result, 8)
        return result
    }

    private fun indexWithExtension(signature: String, data: ByteArray): ByteArray {
        val payload = DirCache(emptyList()).encode().let { it.copyOfRange(0, it.size - 20) }
        val body = payload + extensionBytes(signature, data)
        return body + Sha1.digest(body)
    }

    /**
     * Serializes [entries] exactly as given, without the canonical sorting the
     * public [DirCache] constructor applies, so malformed order can be tested.
     */
    private fun rawIndex(entries: List<DirCacheEntry>, version: Int = 2): ByteArray {
        val writer = ByteArrayBuilder()
        writer.writeAscii("DIRC")
        writer.writeInt32Be(version)
        writer.writeInt32Be(entries.size)
        for (entry in entries) writeEntry(writer, entry)
        val payload = writer.toByteArray()
        return payload + Sha1.digest(payload)
    }

    /**
     * Serializes version-4 entries from raw varint/suffix pairs so tests can
     * verify decoding against externally known Git encodings.
     */
    private fun rawVersion4Index(
        entries: List<Pair<ByteArray, ByteArray>>,
        terminateLastEntry: Boolean = true
    ): ByteArray {
        val writer = ByteArrayBuilder()
        writer.writeAscii("DIRC")
        writer.writeInt32Be(4)
        writer.writeInt32Be(entries.size)
        for ((index, item) in entries.withIndex()) {
            repeat(6) { writer.writeInt32Be(0) }
            writer.writeInt32Be(FileMode.REGULAR_FILE.bits)
            repeat(3) { writer.writeInt32Be(0) }
            writer.write(ByteArray(20))
            writer.writeByte(0)
            writer.writeByte(0)
            writer.write(item.first)
            writer.write(item.second)
            if (terminateLastEntry || index != entries.lastIndex) writer.writeByte(0)
        }
        val payload = writer.toByteArray()
        return payload + Sha1.digest(payload)
    }

    private fun writeEntry(writer: ByteArrayBuilder, entry: DirCacheEntry) {
        writer.writeInt32Be(entry.ctimeSeconds)
        writer.writeInt32Be(entry.ctimeNanos)
        writer.writeInt32Be(entry.mtimeSeconds)
        writer.writeInt32Be(entry.mtimeNanos)
        writer.writeInt32Be(entry.dev)
        writer.writeInt32Be(entry.ino)
        writer.writeInt32Be(entry.mode.bits)
        writer.writeInt32Be(entry.uid)
        writer.writeInt32Be(entry.gid)
        writer.writeInt32Be(entry.size.toInt())
        writer.write(entry.objectId.toByteArray())
        val pathBytes = entry.pathBytes
        val extended = entry.skipWorktree || entry.intentToAdd
        require(!extended)
        val flags = (entry.stage shl 12) or minOf(pathBytes.size, 0x0FFF)
        writer.writeByte((flags ushr 8) and 0xFF)
        writer.writeByte(flags and 0xFF)
        writer.write(pathBytes)
        val total = (62 + pathBytes.size + 8) and 0x7FFFFFF8
        repeat(total - 62 - pathBytes.size) { writer.writeByte(0) }
    }

    private fun writeUInt16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 1] = (value and 0xFF).toByte()
    }

    private fun rechecksum(bytes: ByteArray) {
        val checksumOffset = bytes.size - 20
        val digest = Sha1.digest(bytes, 0, checksumOffset)
        digest.copyInto(bytes, checksumOffset)
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        var start = 0
        while (start <= haystack.size - needle.size) {
            var matches = true
            for (index in needle.indices) {
                if (haystack[start + index] != needle[index]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
            start++
        }
        return false
    }
}
