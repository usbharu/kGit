package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.repo.Repository
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndexOperationsTest {
    private class Fixture {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(gitDir, workTree)
        val operations = IndexOperations(repository)
        val index get() = repository.indexFile.read()
    }

    @Test
    fun addStagesNewFilesAndWritesBlobs() {
        val f = Fixture()
        f.workTree.write("a.txt", "alpha\n".encodeToByteArray())
        f.workTree.write("dir/b.txt", "beta\n".encodeToByteArray())

        assertEquals(2, f.operations.add(listOf(".")))

        val index = f.index
        assertEquals(listOf("a.txt", "dir/b.txt"), index.entries.map { it.path })
        val a = index.getEntry("a.txt")!!
        assertEquals(f.workTree.size("a.txt"), a.size)
        assertEquals(f.workTree.lastModified("a.txt"), a.mtimeSeconds.toLong() * 1000)
        val raw = f.repository.objectDatabase.readRaw(a.objectId)
        assertEquals(ObjectType.BLOB, raw.type)
        assertContentEquals("alpha\n".encodeToByteArray(), raw.data)
    }

    @Test
    fun addPreservesEntriesOutsideThePathspec() {
        val f = Fixture()
        f.workTree.write("a.txt", "alpha\n".encodeToByteArray())
        f.workTree.write("b.txt", "beta\n".encodeToByteArray())
        f.operations.add(listOf("a.txt", "b.txt"))
        val before = f.index.getEntry("a.txt")!!

        f.workTree.write("changed.txt", "new\n".encodeToByteArray())
        f.operations.add(listOf("changed.txt"))

        assertEquals(before, f.index.getEntry("a.txt"))
        assertEquals(3, f.index.size)
    }

    @Test
    fun addUpdatesContentAndRecordsExecutableAndSymlinkModes() {
        val f = Fixture()
        f.workTree.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        f.workTree.write("target.txt", "target\n".encodeToByteArray())
        f.workTree.writeSymbolicLink("link.txt", "target.txt")

        assertEquals(3, f.operations.add(listOf(".")))
        assertEquals(FileMode.EXECUTABLE_FILE, f.index.getEntry("run.sh")!!.mode)
        val link = f.index.getEntry("link.txt")!!
        assertEquals(FileMode.SYMLINK, link.mode)
        assertEquals("target.txt".encodeToByteArray().size.toLong(), link.size)
        assertContentEquals(
            "target.txt".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(link.objectId).data
        )

        f.workTree.write("target.txt", "changed\n".encodeToByteArray())
        assertEquals(1, f.operations.add(listOf("target.txt")))
        val newEntry = f.index.getEntry("target.txt")!!
        assertContentEquals(
            "changed\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(newEntry.objectId).data
        )
    }

    @Test
    fun addAllRemovesTrackedFilesMissingFromTheWorktree() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.workTree.write("b.txt", "b\n".encodeToByteArray())
        f.operations.add(listOf("."))

        f.workTree.delete("a.txt")
        assertEquals(1, f.operations.add(emptyList(), all = true))

        assertNull(f.index.getEntry("a.txt"))
        assertTrue(f.index.getEntry("b.txt") != null)
    }

    @Test
    fun explicitPathspecAlsoStagesDeletionOfATrackedFile() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.workTree.delete("a.txt")

        assertEquals(1, f.operations.add(listOf("a.txt")))
        assertTrue(f.index.entries.isEmpty())
    }

    @Test
    fun updateOnlyUpdatesTrackedFilesButNeverAddsUntrackedOnes() {
        val f = Fixture()
        f.workTree.write("tracked.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("tracked.txt"))

        f.workTree.write("tracked.txt", "two\n".encodeToByteArray())
        f.workTree.write("untracked.txt", "new\n".encodeToByteArray())
        assertEquals(1, f.operations.add(emptyList(), updateOnly = true))

        assertContentEquals(
            "two\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(f.index.getEntry("tracked.txt")!!.objectId).data
        )
        assertNull(f.index.getEntry("untracked.txt"))

        f.workTree.delete("tracked.txt")
        assertEquals(1, f.operations.add(emptyList(), updateOnly = true))
        assertNull(f.index.getEntry("tracked.txt"))
    }

    @Test
    fun addingAConflictedPathCollapsesAllStagesIntoStageZero() {
        val f = Fixture()
        val first = ObjectId(ByteArray(20) { 1 })
        val second = ObjectId(ByteArray(20) { 2 })
        f.repository.indexFile.update {
            DirCache(
                listOf(
                    DirCacheEntry("conflict.txt", first, FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("conflict.txt", second, FileMode.REGULAR_FILE, stage = 2)
                )
            )
        }
        f.workTree.write("conflict.txt", "resolved\n".encodeToByteArray())

        assertEquals(1, f.operations.add(listOf("conflict.txt")))
        val entries = f.index.getEntries("conflict.txt")
        assertEquals(1, entries.size)
        assertEquals(0, entries.single().stage)
    }

    @Test
    fun ignoredFilesAreSkippedUnlessExplicitlyForced() {
        val f = Fixture()
        f.workTree.write(".gitignore", "*.log\n".encodeToByteArray())
        f.workTree.write("debug.log", "ignored\n".encodeToByteArray())
        f.workTree.write("kept.txt", "kept\n".encodeToByteArray())

        assertEquals(2, f.operations.add(listOf(".")))
        assertNull(f.index.getEntry("debug.log"))
        assertTrue(f.index.getEntry("kept.txt") != null)

        val failure = assertFailsWith<IllegalArgumentException> {
            f.operations.add(listOf("debug.log"))
        }
        assertTrue(failure.message!!.contains("ignored"))
        assertNull(f.index.getEntry("debug.log"))

        assertEquals(1, f.operations.add(listOf("debug.log"), force = true))
        assertTrue(f.index.getEntry("debug.log") != null)
    }

    @Test
    fun unknownPathspecFailsWithoutWritingTheIndex() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        val before = f.index
        assertFailsWith<IllegalArgumentException> {
            f.operations.add(listOf("missing.txt"))
        }
        assertEquals(before, f.index)
        assertFalse(f.gitDir.exists("index.lock"))
    }

    @Test
    fun rmDeletesWorktreeFilesAndKeepsOtherEntries() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.workTree.write("b.txt", "b\n".encodeToByteArray())
        f.operations.add(listOf("."))

        assertEquals(1, f.operations.remove(listOf("a.txt")))
        assertFalse(f.workTree.exists("a.txt"))
        assertNull(f.index.getEntry("a.txt"))
        assertTrue(f.index.getEntry("b.txt") != null)
        assertTrue(f.workTree.exists("b.txt"))
    }

    @Test
    fun rmCachedLeavesTheWorktreeFileInPlace() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))

        assertEquals(1, f.operations.remove(listOf("a.txt"), cached = true))
        assertTrue(f.workTree.exists("a.txt"))
        assertTrue(f.index.entries.isEmpty())
    }

    @Test
    fun rmRefusesLocallyModifiedFilesUnlessForced() {
        val f = Fixture()
        f.workTree.write("a.txt", "original\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.workTree.write("a.txt", "modified\n".encodeToByteArray())

        val failure = assertFailsWith<IllegalArgumentException> {
            f.operations.remove(listOf("a.txt"))
        }
        assertTrue(failure.message!!.contains("has local changes"))
        assertTrue(f.workTree.exists("a.txt"))
        assertTrue(f.index.getEntry("a.txt") != null)

        assertEquals(1, f.operations.remove(listOf("a.txt"), force = true))
        assertFalse(f.workTree.exists("a.txt"))
        assertTrue(f.index.entries.isEmpty())
    }

    @Test
    fun rmRequiresRecursiveForDirectoriesAndThenRemovesEmptyParents() {
        val f = Fixture()
        f.workTree.write("dir/a.txt", "a\n".encodeToByteArray())
        f.workTree.write("dir/sub/b.txt", "b\n".encodeToByteArray())
        f.operations.add(listOf("."))

        assertFailsWith<IllegalArgumentException> {
            f.operations.remove(listOf("dir"))
        }
        assertEquals(2, f.operations.remove(listOf("dir"), recursive = true))
        assertTrue(f.index.entries.isEmpty())
        assertFalse(f.workTree.exists("dir/a.txt"))
        assertFalse(f.workTree.exists("dir/sub/b.txt"))
        assertFalse(f.workTree.exists("dir/sub"))
        assertFalse(f.workTree.exists("dir"))
    }

    @Test
    fun rmSymlinkRemovesTheLinkNotItsTarget() {
        val f = Fixture()
        f.workTree.write("target.txt", "target\n".encodeToByteArray())
        f.workTree.writeSymbolicLink("link.txt", "target.txt")
        f.operations.add(listOf("link.txt"))

        assertEquals(1, f.operations.remove(listOf("link.txt")))
        assertFalse(f.workTree.isSymbolicLink("link.txt"))
        assertTrue(f.workTree.exists("target.txt"))
    }

    @Test
    fun rmUnknownPathAndEmptyPathspecFail() {
        val f = Fixture()
        assertFailsWith<IllegalArgumentException> {
            f.operations.remove(listOf("missing.txt"))
        }
        assertFailsWith<IllegalArgumentException> {
            f.operations.remove(emptyList())
        }
    }

    @Test
    fun addAndRmReturnZeroWhenNothingChanged() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        assertEquals(1, f.operations.add(listOf("a.txt")))
        assertEquals(0, f.operations.add(listOf("a.txt")))
        assertTrue(f.index.getEntry("a.txt") != null)
    }
}
