package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class TreeBuilderTest {
    private fun repository(): Repository =
        Repository.init(MemoryFileStore(), MemoryFileStore())

    @Test
    fun nestedPathsProduceOneTreePerDirectoryAndTheExpectedFlattening() {
        val repository = repository()
        val objects = repository.objectDatabase
        val a = objects.insert(ObjectType.BLOB, "a\n".encodeToByteArray())
        val b = objects.insert(ObjectType.BLOB, "b\n".encodeToByteArray())
        val c = objects.insert(ObjectType.BLOB, "c\n".encodeToByteArray())
        val index = DirCache(
            listOf(
                DirCacheEntry("a.txt", a, FileMode.REGULAR_FILE),
                DirCacheEntry("dir/b.txt", b, FileMode.EXECUTABLE_FILE),
                DirCacheEntry("dir/sub/c.txt", c, FileMode.REGULAR_FILE),
                DirCacheEntry("日本語.txt", c, FileMode.REGULAR_FILE)
            )
        )

        val root = runUnderTest { TreeBuilder(objects).writeTree(index) }
        val rootTree = objects.read(root) as Tree
        val dir = rootTree.entries.single { it.name == "dir" }
        val dirTree = objects.read(dir.id) as Tree
        val sub = dirTree.entries.single { it.name == "sub" }
        assertTrue(dir.mode.isTree)
        assertTrue(sub.mode.isTree)

        val flattened = runUnderTest { TreeFlattener(objects).flatten(root) }
        assertEquals(
            listOf("a.txt", "dir/b.txt", "dir/sub/c.txt", "日本語.txt"),
            flattened.map { it.path }
        )
        assertEquals(FileMode.EXECUTABLE_FILE, flattened.first { it.path == "dir/b.txt" }.mode)
        assertEquals(b, flattened.first { it.path == "dir/b.txt" }.id)
    }

    @Test
    fun emptyIndexUsesGitCanonicalEmptyTreeId() {
        val repository = repository()
        val id = runUnderTest {
            TreeBuilder(repository.objectDatabase).writeTree(DirCache(emptyList()))
        }
        assertEquals(
            ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904"),
            id
        )
        assertTrue(repository.objectDatabase.has(id))
        assertTrue(runUnderTest { TreeFlattener(repository.objectDatabase).flatten(id) }.isEmpty())
    }

    @Test
    fun unmergedEntriesAreRejectedWithTheirPaths() {
        val repository = repository()
        val blob = repository.objectDatabase.insert(ObjectType.BLOB, "x".encodeToByteArray())
        val index = DirCache(
            listOf(
                DirCacheEntry("conflict.txt", blob, FileMode.REGULAR_FILE, stage = 1),
                DirCacheEntry("conflict.txt", blob, FileMode.REGULAR_FILE, stage = 2),
                DirCacheEntry("other.txt", blob, FileMode.REGULAR_FILE, stage = 3)
            )
        )

        val failure = assertFailsWith<UnmergedIndexException> {
            runUnderTest { TreeBuilder(repository.objectDatabase).writeTree(index) }
        }
        assertEquals(listOf("conflict.txt", "other.txt"), failure.paths)
        assertTrue(failure.message!!.contains("conflict.txt"))
        assertTrue(failure.message!!.contains("other.txt"))
    }

    @Test
    fun rawNonUtf8EntryNamesSurviveInTheTreeObject() {
        val repository = repository()
        val blob = repository.objectDatabase.insert(ObjectType.BLOB, "raw\n".encodeToByteArray())
        val name = byteArrayOf('b'.code.toByte(), 0xFF.toByte(), '.'.code.toByte(), 't'.code.toByte())
        val index = DirCache(
            listOf(DirCacheEntry(pathBytes = name, objectId = blob, mode = FileMode.REGULAR_FILE))
        )

        val root = runUnderTest { TreeBuilder(repository.objectDatabase).writeTree(index) }
        val tree = repository.objectDatabase.read(root) as Tree
        assertTrue(tree.entries.single().nameBytes.contentEquals(name))
    }

    @Test
    fun missingBlobObjectsAreRejectedLikeGitWriteTree() {
        val repository = repository()
        val missing = ObjectId(ByteArray(20) { 9 })
        val index = DirCache(
            listOf(DirCacheEntry("missing.txt", missing, FileMode.REGULAR_FILE))
        )
        assertFailsWith<org.kgit.core.errors.NoSuchObjectException> {
            runUnderTest { TreeBuilder(repository.objectDatabase).writeTree(index) }
        }
    }

    @Test
    fun intentToAddEntriesAreExcludedFromTheTree() {
        val repository = repository()
        val blob = repository.objectDatabase.insert(ObjectType.BLOB, "a\n".encodeToByteArray())
        val index = DirCache(
            listOf(
                DirCacheEntry("real.txt", blob, FileMode.REGULAR_FILE),
                DirCacheEntry(
                    "intent.txt", blob, FileMode.REGULAR_FILE,
                    intentToAdd = true
                )
            )
        )
        val root = runUnderTest { TreeBuilder(repository.objectDatabase).writeTree(index) }
        assertEquals(
            listOf("real.txt"),
            runUnderTest { TreeFlattener(repository.objectDatabase).flatten(root) }.map { it.path }
        )
    }

    @Test
    fun gitlinkModesArePreservedAndTreeModesAreRejectedByTheIndexModel() {
        val repository = repository()
        val commitId = ObjectId(ByteArray(20) { 7 })
        val index = DirCache(
            listOf(DirCacheEntry("submodule", commitId, FileMode.GITLINK))
        )
        val root = runUnderTest { TreeBuilder(repository.objectDatabase).writeTree(index) }
        val entry = (repository.objectDatabase.read(root) as Tree).entries.single()
        assertEquals(FileMode.GITLINK, entry.mode)
        assertEquals(commitId, entry.id)

        assertFailsWith<IllegalArgumentException> {
            runUnderTest { DirCacheEntry("bad", commitId, FileMode.TREE) }
        }
    }
}
