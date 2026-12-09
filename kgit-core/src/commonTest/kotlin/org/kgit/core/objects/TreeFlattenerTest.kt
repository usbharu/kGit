package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.storage.ObjectReader
import org.kgit.core.storage.RawObject
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class TreeFlattenerTest {
    private fun id(value: Int): ObjectId = ObjectId(ByteArray(20) { value.toByte() })

    private class FakeReader(private val objects: Map<String, RawObject>) : ObjectReader {
        override fun has(id: ObjectId): Boolean = id.name() in objects
        override fun readRaw(id: ObjectId): RawObject =
            objects[id.name()] ?: throw IllegalArgumentException("missing ${id.name()}")
        override fun read(id: ObjectId): GitObject {
            val raw = readRaw(id)
            return GitObjectCodec.decode(raw.type, raw.data)
        }
        override fun resolveAbbrev(prefix: String): List<ObjectId> = emptyList()
    }

    @Test
    fun detectsSelfReferentialAndMutualTreeCycles() {
        // A tree cannot really contain its own hash, but an adversarial object
        // reader can return such a graph; the walk must stop with an error.
        val a = id(1)
        val b = id(2)
        val aTree = Tree(listOf(TreeEntry(FileMode.TREE, "b", b)))
        val bTree = Tree(listOf(TreeEntry(FileMode.TREE, "a", a)))
        val reader = FakeReader(
            mapOf(
                a.name() to RawObject(a, ObjectType.TREE, aTree.encode()),
                b.name() to RawObject(b, ObjectType.TREE, bTree.encode())
            )
        )
        val failure = assertFailsWith<CorruptObjectException> {
            runUnderTest { TreeFlattener(reader).flatten(a) }
        }
        assertEquals(true, failure.message!!.contains("cycle"))
    }

    @Test
    fun enforcesTheConfiguredDepthLimit() {
        val first = id(1)
        val second = id(2)
        val third = id(3)
        val empty = id(4)
        val reader = FakeReader(
            mapOf(
                first.name() to RawObject(
                    first,
                    ObjectType.TREE,
                    Tree(listOf(TreeEntry(FileMode.TREE, "one", second))).encode()
                ),
                second.name() to RawObject(
                    second,
                    ObjectType.TREE,
                    Tree(listOf(TreeEntry(FileMode.TREE, "two", third))).encode()
                ),
                third.name() to RawObject(
                    third,
                    ObjectType.TREE,
                    Tree(listOf(TreeEntry(FileMode.TREE, "three", empty))).encode()
                ),
                empty.name() to RawObject(empty, ObjectType.TREE, Tree(emptyList()).encode())
            )
        )
        assertFailsWith<CorruptObjectException> {
            runUnderTest { TreeFlattener(reader, maxDepth = 1).flatten(first) }
        }
    }

    @Test
    fun defaultDepthAcceptsDeepTreesThatGitCanRepresent() {
        // 150 nested directories give a 299-byte path, far beyond the old
        // policy limit of 100 but well within Git's PATH_MAX.
        val blob = id(200)
        val objects = HashMap<String, RawObject>()
        objects[blob.name()] = RawObject(blob, ObjectType.BLOB, "leaf\n".encodeToByteArray())
        var child = blob
        for (level in 149 downTo 0) {
            val treeId = id(level + 1)
            val entry = if (level == 149) {
                TreeEntry(FileMode.REGULAR_FILE, "f", blob)
            } else {
                TreeEntry(FileMode.TREE, "d", child)
            }
            objects[treeId.name()] = RawObject(
                treeId,
                ObjectType.TREE,
                Tree(listOf(entry)).encode()
            )
            child = treeId
        }

        val reader = FakeReader(objects)
        val items = runUnderTest { TreeFlattener(reader).flatten(id(1)) }

        assertEquals(1, items.size)
        assertEquals(299, items.single().pathBytes.size)
        assertEquals("d/".repeat(149) + "f", items.single().path)
    }

    @Test
    fun enforcesConfiguredPathLengthAndEntryCountLimits() {
        val root = id(1)
        val child = id(2)
        val blob = id(3)
        val reader = FakeReader(
            mapOf(
                root.name() to RawObject(
                    root,
                    ObjectType.TREE,
                    Tree(listOf(TreeEntry(FileMode.TREE, "d", child))).encode()
                ),
                child.name() to RawObject(
                    child,
                    ObjectType.TREE,
                    Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "f", blob))).encode()
                ),
                blob.name() to RawObject(blob, ObjectType.BLOB, "x".encodeToByteArray())
            )
        )

        val pathFailure = assertFailsWith<CorruptObjectException> {
            runUnderTest { TreeFlattener(reader, maxPathBytes = 2).flatten(root) }
        }
        assertTrue(pathFailure.message!!.contains("maximum length"), pathFailure.message)

        val entryFailure = assertFailsWith<CorruptObjectException> {
            runUnderTest { TreeFlattener(reader, maxEntries = 0).flatten(root) }
        }
        assertTrue(entryFailure.message!!.contains("maximum of 0 entries"), entryFailure.message)
    }

    @Test
    fun preservesRawNonUtf8PathBytesForNulTerminatedOutput() {
        val root = id(1)
        val blob = id(2)
        val rawName = byteArrayOf(
            'b'.code.toByte(), 0xFF.toByte(), 0xFE.toByte(), '.'.code.toByte(),
            't'.code.toByte(), 'x'.code.toByte(), 't'.code.toByte()
        )
        val tree = Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, rawName, blob)))
        val reader = FakeReader(
            mapOf(root.name() to RawObject(root, ObjectType.TREE, tree.encode()))
        )
        val item = runUnderTest { TreeFlattener(reader).flatten(root) }.single()
        assertTrue(item.pathBytes.contentEquals(rawName))
    }

    @Test
    fun reportsNonTreeObjectsAndMalformedTreesClearly() {
        val wrongType = id(1)
        val malformed = id(2)
        val reader = FakeReader(
            mapOf(
                wrongType.name() to RawObject(
                    wrongType,
                    ObjectType.BLOB,
                    "not a tree".encodeToByteArray()
                ),
                malformed.name() to RawObject(
                    malformed,
                    ObjectType.TREE,
                    byteArrayOf('1'.code.toByte())
                )
            )
        )
        val typeFailure = assertFailsWith<CorruptObjectException> {
            runUnderTest { TreeFlattener(reader).flatten(wrongType) }
        }
        assertEquals(true, typeFailure.message!!.contains("not a tree"))
        assertFailsWith<CorruptObjectException> {
            runUnderTest { TreeFlattener(reader).flatten(malformed) }
        }
    }
}
