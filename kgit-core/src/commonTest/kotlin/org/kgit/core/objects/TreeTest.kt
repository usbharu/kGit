package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Hex
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TreeTest {
    private val blob = ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a")
    private val emptyTree = ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904")
    private val emptyBlob = ObjectId.fromString("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391")

    @Test
    fun serializationMatchesKnownGitBytesAndHash() {
        // Generated with: git hash-object -t tree --stdin
        val expected = Hex.decode(
            "31303036343420612e74787400ce013625030ba8dba906f756967f9e9ca394464a" +
                "343030303020646972004b825dc642cb6eb9a060e54bf8d69288fbee4904"
        )
        val tree = Tree(
            listOf(
                TreeEntry(FileMode.TREE, "dir", emptyTree),
                TreeEntry(FileMode.REGULAR_FILE, "a.txt", blob)
            )
        )
        assertContentEquals(expected, tree.encode())
        assertEquals("2ae804d931a3b3d9b8c5425e601264cc9c0d23af", GitObjectCodec.hashObject(tree).name())

        val parsed = Tree.parse(expected)
        assertEquals(listOf("a.txt", "dir"), parsed.entries.map { it.name })
        assertContentEquals(expected, parsed.encode())
    }

    @Test
    fun fileAndDirectoryWithPrefixNamesFollowGitOrdering() {
        // Git compares UTF-8 bytes, with a trailing slash for directories. 'foo.txt'
        // starts with 'foo.' (0x2E) and therefore sorts before 'foo/' (0x2F).
        // Verified against `git hash-object -t tree --stdin`.
        val tree = Tree(
            listOf(
                TreeEntry(FileMode.TREE, "foo", emptyTree),
                TreeEntry(FileMode.REGULAR_FILE, "foo.txt", blob)
            )
        )
        assertEquals(listOf("foo.txt", "foo"), tree.entries.map { it.name })
        assertEquals("b4e0bb83c18339e21aca81462b53a3eea00e3c09", GitObjectCodec.hashObject(tree).name())
    }

    @Test
    fun directorySlashAffectsSortingAgainstPunctuation() {
        // A directory named "foo" is compared as "foo/" (0x2F), so the file
        // "foo-" (0x2D) sorts before it. Without the synthetic slash, "foo" would
        // be a prefix of "foo-" and would sort first. Verified with
        // `git hash-object -t tree --stdin`.
        val tree = Tree(
            listOf(
                TreeEntry(FileMode.TREE, "foo", emptyTree),
                TreeEntry(FileMode.REGULAR_FILE, "foo-", emptyBlob)
            )
        )
        assertEquals(listOf("foo-", "foo"), tree.entries.map { it.name })
        assertEquals("f6fd215c56995279f3c3cf3979b3b91db07ee574", GitObjectCodec.hashObject(tree).name())
        assertEquals(tree.entries, Tree.parse(tree.encode()).entries)
    }

    @Test
    fun nonAsciiNamesUseUtf8ByteOrderingAndRoundTrip() {
        val expected = Hex.decode(
            "31303036343420c3a92e74787400ce013625030ba8dba906f756967f9e9ca394464a" +
                "343030303020e38182004b825dc642cb6eb9a060e54bf8d69288fbee4904"
        )
        val tree = Tree(
            listOf(
                TreeEntry(FileMode.TREE, "あ", emptyTree),
                TreeEntry(FileMode.REGULAR_FILE, "é.txt", blob)
            )
        )
        assertContentEquals(expected, tree.encode())
        assertEquals("f7442c2224c50038e2aa9058e433310004bde6a1", GitObjectCodec.hashObject(tree).name())

        val parsed = Tree.parse(tree.encode())
        assertEquals(tree.entries, parsed.entries)
    }

    @Test
    fun utf8ByteOrderingDiffersFromUtf16Ordering() {
        // U+E000 is EE 80 80 in UTF-8; U+10000 is F0 90 80 80. The UTF-16 surrogate
        // for U+10000 sorts before U+E000, so a naive String comparison gives the
        // wrong order.
        val privateUse = "\uE000"
        val supplementary = "\uD800\uDC00"
        assertTrue(supplementary < privateUse, "precondition: UTF-16 ordering differs")

        val tree = Tree(
            listOf(
                TreeEntry(FileMode.REGULAR_FILE, supplementary, emptyBlob),
                TreeEntry(FileMode.REGULAR_FILE, privateUse, emptyBlob)
            )
        )
        assertEquals(listOf(privateUse, supplementary), tree.entries.map { it.name })
        assertEquals(tree.entries, Tree.parse(tree.encode()).entries)
    }

    @Test
    fun nonUtf8EntryNamesAreReadableAndRoundTripExactly() {
        val rawName = byteArrayOf(
            'b'.code.toByte(),
            'a'.code.toByte(),
            'd'.code.toByte(),
            0xFF.toByte(),
            '.'.code.toByte(),
            't'.code.toByte(),
            'x'.code.toByte(),
            't'.code.toByte()
        )
        val payload = ByteArrayBuilder().apply {
            writeAscii("100644 ")
            write(rawName)
            writeByte(0)
            write(blob.toByteArray())
        }.toByteArray()

        val tree = Tree.parse(payload)
        val entry = tree.entries.single()
        assertContentEquals(rawName, entry.nameBytes)
        assertTrue('\uFFFD' in entry.name, "display name should use replacement characters")
        assertContentEquals(payload, tree.encode())
        assertEquals(
            GitObjectCodec.hashObject(ObjectType.TREE, payload),
            GitObjectCodec.hashObject(tree)
        )
    }

    @Test
    fun stringConstructedEntriesUseUtf8Bytes() {
        val entry = TreeEntry(FileMode.REGULAR_FILE, "é.txt", blob)
        assertContentEquals("é.txt".encodeToByteArray(), entry.nameBytes)
        assertEquals("é.txt", entry.name)
    }

    @Test
    fun entriesWithTheSameRawBytesAreDuplicatesEvenIfDisplayStringsDiffer() {
        val first = TreeEntry(FileMode.REGULAR_FILE, byteArrayOf(0xFF.toByte()), emptyBlob)
        val second = TreeEntry(FileMode.REGULAR_FILE, byteArrayOf(0xFE.toByte()), emptyBlob)
        assertEquals(first.name, second.name)
        assertFailsWith<IllegalArgumentException> {
            Tree(
                listOf(
                    TreeEntry(FileMode.REGULAR_FILE, byteArrayOf(0xFF.toByte()), emptyBlob),
                    TreeEntry(FileMode.REGULAR_FILE, byteArrayOf(0xFF.toByte()), emptyBlob)
                )
            )
        }
    }

    @Test
    fun constructorSortsAndRejectsDuplicateNames() {
        val tree = Tree(
            listOf(
                TreeEntry(FileMode.REGULAR_FILE, "z", emptyBlob),
                TreeEntry(FileMode.REGULAR_FILE, "a", emptyBlob),
                TreeEntry(FileMode.TREE, "m", emptyTree)
            )
        )
        assertEquals(listOf("a", "m", "z"), tree.entries.map { it.name })

        assertFailsWith<IllegalArgumentException> {
            Tree(
                listOf(
                    TreeEntry(FileMode.REGULAR_FILE, "same", emptyBlob),
                    TreeEntry(FileMode.REGULAR_FILE, "same", emptyBlob)
                )
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Tree(
                listOf(
                    TreeEntry(FileMode.REGULAR_FILE, "same", emptyBlob),
                    TreeEntry(FileMode.TREE, "same", emptyTree)
                )
            )
        }
    }

    @Test
    fun treeEntryValidatesNames() {
        assertFailsWith<IllegalArgumentException> { TreeEntry(FileMode.REGULAR_FILE, "", emptyBlob) }
        assertFailsWith<IllegalArgumentException> { TreeEntry(FileMode.REGULAR_FILE, "a/b", emptyBlob) }
        assertFailsWith<IllegalArgumentException> { TreeEntry(FileMode.REGULAR_FILE, "a\u0000b", emptyBlob) }

        // Git's raw tree format can represent these names; rejecting them belongs to
        // a work-tree/path layer, not the object codec.
        TreeEntry(FileMode.REGULAR_FILE, ".", emptyBlob)
        TreeEntry(FileMode.REGULAR_FILE, "..", emptyBlob)
        TreeEntry(FileMode.REGULAR_FILE, ".git", emptyBlob)
    }

    @Test
    fun emptyTreeSerializesToNothingAndHasTheKnownId() {
        val tree = Tree(emptyList())
        assertEquals(0, tree.encode().size)
        assertEquals("4b825dc642cb6eb9a060e54bf8d69288fbee4904", GitObjectCodec.hashObject(tree).name())
        assertEquals(0, Tree.parse(ByteArray(0)).entries.size)
    }

    @Test
    fun parseRejectsNonCanonicalOrder() {
        val unsorted = ByteArrayBuilder().apply {
            writeAscii("40000 dir")
            writeByte(0)
            write(emptyTree.toByteArray())
            writeAscii("100644 a.txt")
            writeByte(0)
            write(blob.toByteArray())
        }.toByteArray()
        assertFailsWith<IllegalArgumentException> { Tree.parse(unsorted) }
    }

    @Test
    fun parseRejectsDuplicateNamesThatAreNotAdjacent() {
        // A file and a tree may share a name. Their sort keys differ ("foo"
        // versus "foo/"), so "foo.bar" can sit between two "foo" entries while
        // the byte order still looks canonical.
        val duplicate = ByteArrayBuilder().apply {
            writeAscii("100644 foo")
            writeByte(0)
            write(blob.toByteArray())
            writeAscii("100644 foo.bar")
            writeByte(0)
            write(blob.toByteArray())
            writeAscii("40000 foo")
            writeByte(0)
            write(emptyTree.toByteArray())
        }.toByteArray()
        assertFailsWith<IllegalArgumentException> { Tree.parse(duplicate) }
    }

    @Test
    fun parseRejectsDuplicateNamesAndMalformedEntries() {
        val duplicate = ByteArrayBuilder().apply {
            repeat(2) {
                writeAscii("100644 same")
                writeByte(0)
                write(emptyBlob.toByteArray())
            }
        }.toByteArray()
        assertFailsWith<IllegalArgumentException> { Tree.parse(duplicate) }

        val unknownMode = ByteArrayBuilder().apply {
            writeAscii("100664 bad")
            writeByte(0)
            write(emptyBlob.toByteArray())
        }.toByteArray()
        assertFailsWith<IllegalArgumentException> { Tree.parse(unknownMode) }

        assertFailsWith<IllegalArgumentException> { Tree.parse("100644 bad".encodeToByteArray()) }
        assertFailsWith<IllegalArgumentException> { Tree.parse("100644 bad\u0000".encodeToByteArray()) }
        assertFailsWith<IllegalArgumentException> {
            Tree.parse("100644 \u0000".encodeToByteArray() + ByteArray(20))
        }
        assertFailsWith<IllegalArgumentException> {
            Tree.parse("100644 bad\u0000".encodeToByteArray() + ByteArray(19))
        }
        assertFailsWith<IllegalArgumentException> {
            Tree.parse("100644 bad\u0000".encodeToByteArray() + ByteArray(21))
        }
    }

    @Test
    fun mutatingReturnedNameBytesCannotChangeTheEntryOrTree() {
        val input = "a".encodeToByteArray()
        val entry = TreeEntry(FileMode.REGULAR_FILE, input, emptyBlob)
        val other = TreeEntry(FileMode.REGULAR_FILE, "a", emptyBlob)
        input[0] = 'z'.code.toByte()

        assertEquals("a", entry.name)
        assertEquals(other, entry)
        assertEquals(other.hashCode(), entry.hashCode())

        val tree = Tree(
            listOf(
                TreeEntry(FileMode.REGULAR_FILE, "b", emptyBlob),
                entry
            )
        )
        val encodedBefore = tree.encode()
        val orderBefore = tree.entries.map { it.name }

        entry.nameBytes[0] = 'z'.code.toByte()

        assertContentEquals(encodedBefore, tree.encode())
        assertEquals(orderBefore, tree.entries.map { it.name })
        assertEquals(listOf("a", "b"), orderBefore)
        assertEquals(other, entry)
        assertEquals(other.hashCode(), entry.hashCode())
    }

    @Test
    fun typeIsTree() {
        assertEquals(ObjectType.TREE, Tree(emptyList()).type)
    }
}
