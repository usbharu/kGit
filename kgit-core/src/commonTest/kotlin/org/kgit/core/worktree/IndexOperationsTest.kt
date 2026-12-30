package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.CommitService
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class IndexOperationsTest {
    private class Fixture(ignoreCase: Boolean = false) {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(
            gitDir,
            workTree,
            ignoreCase = if (ignoreCase) true else null
        )
        val operations = IndexOperations(repository)
        val index get() = repository.indexFile.read()

        fun commitAll(message: String = "baseline\n") {
            CommitService(repository).commit(
                author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
                committer = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540),
                messageBytes = message.encodeToByteArray()
            )
        }
    }

    @Test
    fun addStagesNewFilesAndWritesBlobs() {
        val f = Fixture()
        f.workTree.write("a.txt", "alpha\n".encodeToByteArray())
        f.workTree.write("dir/b.txt", "beta\n".encodeToByteArray())

        assertEquals(2, runUnderTest { f.operations.add(listOf(".")) })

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
        runUnderTest { f.operations.add(listOf("changed.txt")) }

        assertEquals(before, f.index.getEntry("a.txt"))
        assertEquals(3, f.index.size)
    }

    @Test
    fun addUpdatesContentAndRecordsExecutableAndSymlinkModes() {
        val f = Fixture()
        f.workTree.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        f.workTree.write("target.txt", "target\n".encodeToByteArray())
        f.workTree.writeSymbolicLink("link.txt", "target.txt")

        assertEquals(3, runUnderTest { f.operations.add(listOf(".")) })
        assertEquals(FileMode.EXECUTABLE_FILE, f.index.getEntry("run.sh")!!.mode)
        val link = f.index.getEntry("link.txt")!!
        assertEquals(FileMode.SYMLINK, link.mode)
        assertEquals("target.txt".encodeToByteArray().size.toLong(), link.size)
        assertContentEquals(
            "target.txt".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(link.objectId).data
        )

        f.workTree.write("target.txt", "changed\n".encodeToByteArray())
        assertEquals(1, runUnderTest { f.operations.add(listOf("target.txt")) })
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
        assertEquals(1, runUnderTest { f.operations.add(emptyList(), all = true) })

        assertNull(f.index.getEntry("a.txt"))
        assertTrue(f.index.getEntry("b.txt") != null)
    }

    @Test
    fun explicitPathspecAlsoStagesDeletionOfATrackedFile() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.workTree.delete("a.txt")

        assertEquals(1, runUnderTest { f.operations.add(listOf("a.txt")) })
        assertTrue(f.index.entries.isEmpty())
    }

    @Test
    fun updateOnlyUpdatesTrackedFilesButNeverAddsUntrackedOnes() {
        val f = Fixture()
        f.workTree.write("tracked.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("tracked.txt"))

        f.workTree.write("tracked.txt", "two\n".encodeToByteArray())
        f.workTree.write("untracked.txt", "new\n".encodeToByteArray())
        assertEquals(1, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })

        assertContentEquals(
            "two\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(f.index.getEntry("tracked.txt")!!.objectId).data
        )
        assertNull(f.index.getEntry("untracked.txt"))

        f.workTree.delete("tracked.txt")
        assertEquals(1, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })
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

        assertEquals(1, runUnderTest { f.operations.add(listOf("conflict.txt")) })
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

        assertEquals(2, runUnderTest { f.operations.add(listOf(".")) })
        assertNull(f.index.getEntry("debug.log"))
        assertTrue(f.index.getEntry("kept.txt") != null)

        assertEquals(
            listOf("debug.log"),
            runUnderTest { f.operations.ignoredExplicitPaths(listOf("debug.log")) }
        )
        assertEquals(0, runUnderTest { f.operations.add(listOf("debug.log")) })
        assertNull(f.index.getEntry("debug.log"))
        assertTrue(
            runUnderTest { f.operations.ignoredExplicitPaths(listOf("debug.log"), force = true) }
                .isEmpty()
        )

        assertEquals(1, runUnderTest { f.operations.add(listOf("debug.log"), force = true) })
        assertTrue(f.index.getEntry("debug.log") != null)
    }

    @Test
    fun unknownPathspecFailsWithoutWritingTheIndex() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        val before = f.index
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.operations.add(listOf("missing.txt")) }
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
        f.commitAll()

        assertEquals(1, runUnderTest { f.operations.remove(listOf("a.txt")) })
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

        assertEquals(1, runUnderTest { f.operations.remove(listOf("a.txt"), cached = true) })
        assertTrue(f.workTree.exists("a.txt"))
        assertTrue(f.index.entries.isEmpty())
    }

    @Test
    fun rmRefusesLocallyModifiedFilesUnlessForced() {
        val f = Fixture()
        f.workTree.write("a.txt", "original\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.commitAll()
        f.workTree.write("a.txt", "modified\n".encodeToByteArray())

        val failure = assertFailsWith<RemoveRefusedException> {
            runUnderTest { f.operations.remove(listOf("a.txt")) }
        }
        assertTrue(failure.message!!.contains("local modifications"))
        assertTrue(f.workTree.exists("a.txt"))
        assertTrue(f.index.getEntry("a.txt") != null)

        assertEquals(1, runUnderTest { f.operations.remove(listOf("a.txt"), force = true) })
        assertFalse(f.workTree.exists("a.txt"))
        assertTrue(f.index.entries.isEmpty())
    }

    @Test
    fun rmRefusesStagedOnlyContentUnlessCachedOrForced() {
        val f = Fixture()
        f.workTree.write("a.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.commitAll()

        f.workTree.write("a.txt", "staged\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        val before = f.index.entries.single()

        val failure = assertFailsWith<RemoveRefusedException> {
            runUnderTest { f.operations.remove(listOf("a.txt")) }
        }
        assertTrue(failure.message!!.contains("changes staged in the index"), failure.message)
        assertEquals(before, f.index.getEntry("a.txt"))
        assertContentEquals("staged\n".encodeToByteArray(), f.workTree.read("a.txt"))

        assertEquals(1, runUnderTest { f.operations.remove(listOf("a.txt"), cached = true) })
        assertTrue(f.workTree.exists("a.txt"))
        assertNull(f.index.getEntry("a.txt"))
    }

    @Test
    fun rmRefusesUnstagedOnlyContentUnlessForcedButCachedIsAllowed() {
        val f = Fixture()
        f.workTree.write("a.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.commitAll()
        f.workTree.write("a.txt", "working\n".encodeToByteArray())

        val failure = assertFailsWith<RemoveRefusedException> {
            runUnderTest { f.operations.remove(listOf("a.txt")) }
        }
        assertTrue(failure.message!!.contains("local modifications"), failure.message)
        assertTrue(f.workTree.exists("a.txt"))
        assertTrue(f.index.getEntry("a.txt") != null)

        // Verified against git 2.56: --cached ignores working-tree content when
        // the index still matches HEAD.
        assertEquals(1, runUnderTest { f.operations.remove(listOf("a.txt"), cached = true) })
        assertTrue(f.workTree.exists("a.txt"))
        assertNull(f.index.getEntry("a.txt"))

        val forced = Fixture()
        forced.workTree.write("a.txt", "one\n".encodeToByteArray())
        forced.operations.add(listOf("a.txt"))
        forced.commitAll()
        forced.workTree.write("a.txt", "working\n".encodeToByteArray())
        assertEquals(1, runUnderTest { forced.operations.remove(listOf("a.txt"), force = true) })
        assertFalse(forced.workTree.exists("a.txt"))
        assertTrue(forced.index.entries.isEmpty())
    }

    @Test
    fun rmRefusesDivergentStagedAndUnstagedContentInBothModes() {
        for (cached in listOf(false, true)) {
            val f = Fixture()
            f.workTree.write("a.txt", "one\n".encodeToByteArray())
            f.operations.add(listOf("a.txt"))
            f.commitAll()
            f.workTree.write("a.txt", "index\n".encodeToByteArray())
            f.operations.add(listOf("a.txt"))
            f.workTree.write("a.txt", "working\n".encodeToByteArray())
            val before = f.index.entries.single()

            val failure = assertFailsWith<RemoveRefusedException>("cached=$cached") {
                runUnderTest { f.operations.remove(listOf("a.txt"), cached = cached) }
            }
            assertTrue(
                failure.message!!.contains("staged content different from both"),
                failure.message
            )
            assertEquals(before, f.index.getEntry("a.txt"))
            assertContentEquals("working\n".encodeToByteArray(), f.workTree.read("a.txt"))
        }
    }

    @Test
    fun rmRemovesAStagedDeletionWhenTheWorktreeFileIsAlreadyGone() {
        val f = Fixture()
        f.workTree.write("a.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.commitAll()
        f.workTree.write("a.txt", "staged\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.workTree.delete("a.txt")

        // No working-tree content can be lost, so git records the deletion.
        assertEquals(1, runUnderTest { f.operations.remove(listOf("a.txt")) })
        assertNull(f.index.getEntry("a.txt"))
    }

    @Test
    fun rmReportsEveryOffendingPathAndChangesNothing() {
        val f = Fixture()
        for (name in listOf("staged.txt", "local.txt", "divergent.txt", "clean.txt")) {
            f.workTree.write(name, "one\n".encodeToByteArray())
        }
        f.operations.add(listOf("."))
        f.commitAll()

        f.workTree.write("staged.txt", "staged\n".encodeToByteArray())
        f.operations.add(listOf("staged.txt"))
        f.workTree.write("local.txt", "local\n".encodeToByteArray())
        f.workTree.write("divergent.txt", "index\n".encodeToByteArray())
        f.operations.add(listOf("divergent.txt"))
        f.workTree.write("divergent.txt", "working\n".encodeToByteArray())
        val indexBefore = f.index
        val localBefore = f.workTree.read("local.txt")

        val failure = assertFailsWith<RemoveRefusedException> {
            runUnderTest {
                f.operations.remove(
                    listOf("staged.txt", "local.txt", "divergent.txt", "clean.txt")
                )
            }
        }
        val message = failure.message!!
        assertTrue("staged.txt" in message, message)
        assertTrue("local.txt" in message, message)
        assertTrue("divergent.txt" in message, message)
        assertTrue("changes staged in the index" in message, message)
        assertTrue("local modifications" in message, message)
        assertTrue("staged content different from both" in message, message)

        assertEquals(indexBefore, f.index)
        assertContentEquals(localBefore, f.workTree.read("local.txt"))
        assertTrue(f.workTree.exists("clean.txt"))
    }

    @Test
    fun addAndCommitAllPreserveSkipWorktreeEntriesAbsentFromTheWorktree() {
        val f = Fixture()
        f.workTree.write("sparse.txt", "sparse\n".encodeToByteArray())
        f.workTree.write("normal.txt", "normal\n".encodeToByteArray())
        f.operations.add(listOf("."))

        val entries = f.index.entries.map { entry ->
            if (entry.path == "sparse.txt") entry.withSkipWorktree() else entry
        }
        f.repository.indexFile.update { DirCache(entries, version = 3) }
        f.workTree.delete("sparse.txt")

        assertEquals(0, runUnderTest { f.operations.add(emptyList(), all = true) })
        val preserved = f.index.getEntry("sparse.txt")
        assertTrue(preserved != null && preserved.skipWorktree)
        assertTrue(f.index.getEntry("normal.txt") != null)

        // The commit -a path uses updateOnly and must preserve it as well.
        f.workTree.write("normal.txt", "changed\n".encodeToByteArray())
        assertEquals(1, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })
        assertTrue(f.index.getEntry("sparse.txt")?.skipWorktree == true)
    }

    @Test
    fun addPreservesSkipWorktreeAndAssumeUnchangedEntriesEvenWhenContentChanges() {
        val f = Fixture()
        f.workTree.write("skip.txt", "one\n".encodeToByteArray())
        f.workTree.write("assume.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()

        f.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    when (entry.path) {
                        "skip.txt" -> entry.withFlags(skipWorktree = true)
                        "assume.txt" -> entry.withFlags(assumeValid = true)
                        else -> entry
                    }
                },
                version = 3
            )
        }
        val before = f.index.entries.associateBy { it.path }
        f.workTree.write("skip.txt", "changed\n".encodeToByteArray())
        f.workTree.write("assume.txt", "changed\n".encodeToByteArray())

        assertEquals(0, runUnderTest { f.operations.add(listOf(".")) })
        assertEquals(0, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })
        assertEquals(0, runUnderTest { f.operations.add(emptyList(), all = true) })
        assertEquals(before.getValue("skip.txt"), f.index.getEntry("skip.txt"))
        assertEquals(before.getValue("assume.txt"), f.index.getEntry("assume.txt"))
        assertTrue(f.index.getEntry("skip.txt")!!.skipWorktree)
        assertTrue(f.index.getEntry("assume.txt")!!.assumeValid)
    }

    @Test
    fun explicitPathspecSelectingSkipWorktreeReportsSparseRefusalWithoutUpdating() {
        val f = Fixture()
        f.workTree.write("skip.txt", "one\n".encodeToByteArray())
        f.workTree.write("other.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    if (entry.path == "skip.txt") entry.withSkipWorktree() else entry
                },
                version = 3
            )
        }
        val before = f.index.getEntry("skip.txt")
        f.workTree.write("skip.txt", "local\n".encodeToByteArray())
        f.workTree.write("other.txt", "changed\n".encodeToByteArray())

        val explicit = runUnderTest { f.operations.addWithResult(listOf("skip.txt")) }
        assertTrue(explicit.refused)
        assertEquals(0, explicit.changed)
        assertEquals(listOf("skip.txt"), explicit.sparseSkipped)
        val warning = explicit.warnings.single()
        assertTrue("skip.txt" in warning, warning)
        assertTrue("outside of your sparse-checkout definition" in warning, warning)
        assertEquals(before, f.index.getEntry("skip.txt"))

        val mixed = runUnderTest {
            f.operations.addWithResult(listOf("skip.txt", "other.txt"))
        }
        assertEquals(1, mixed.changed)
        assertEquals(listOf("skip.txt"), mixed.sparseSkipped)
        assertEquals(before, f.index.getEntry("skip.txt"))
        val otherBlob = f.repository.objectDatabase.readRaw(
            f.index.getEntry("other.txt")!!.objectId
        ).data
        assertContentEquals("changed\n".encodeToByteArray(), otherBlob)
    }

    @Test
    fun wholeTreeAndWildcardAddsSkipFlaggedPathsWithoutSparseWarning() {
        val f = Fixture()
        f.workTree.write("skip.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { it.withSkipWorktree() },
                version = 3
            )
        }
        f.workTree.write("skip.txt", "local\n".encodeToByteArray())

        val dot = runUnderTest { f.operations.addWithResult(listOf(".")) }
        assertFalse(dot.refused)
        assertEquals(emptyList(), dot.sparseSkipped)
        val wildcard = runUnderTest { f.operations.addWithResult(listOf("*.txt")) }
        assertFalse(wildcard.refused)
        assertEquals(emptyList(), wildcard.sparseSkipped)
        val all = runUnderTest { f.operations.addWithResult(emptyList(), all = true) }
        assertFalse(all.refused)
        assertTrue(f.index.getEntry("skip.txt")!!.skipWorktree)
    }

    @Test
    fun sparseOptionRestagesSkipWorktreeEntryWhileKeepingTheFlag() {
        val f = Fixture()
        f.workTree.write("skip.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.repository.indexFile.update { index ->
            DirCache(index.entries.map { it.withSkipWorktree() }, version = 3)
        }
        f.workTree.write("skip.txt", "local\n".encodeToByteArray())

        val result = runUnderTest {
            f.operations.addWithResult(listOf("skip.txt"), sparse = true)
        }

        assertEquals(1, result.changed)
        assertFalse(result.refused)
        val entry = f.index.getEntry("skip.txt")!!
        assertTrue(entry.skipWorktree)
        val blob = f.repository.objectDatabase.readRaw(entry.objectId).data
        assertContentEquals("local\n".encodeToByteArray(), blob)
    }

    @Test
    fun commitAllPreservesAssumeUnchangedEntriesWhoseFilesWereDeleted() {
        val f = Fixture()
        f.workTree.write("assume.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()
        f.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { it.withFlags(assumeValid = true) },
                version = 3
            )
        }
        f.workTree.delete("assume.txt")

        assertEquals(0, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })
        val entry = f.index.getEntry("assume.txt")
        assertTrue(entry != null && entry.assumeValid)
    }

    @Test
    fun rmRefusesSkipWorktreePathsEvenForcedButIgnoresAssumeUnchangedEdits() {
        val skip = Fixture()
        skip.workTree.write("skip.txt", "one\n".encodeToByteArray())
        skip.operations.add(listOf("skip.txt"))
        skip.commitAll()
        skip.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { it.withFlags(skipWorktree = true) },
                version = 3
            )
        }
        val failure = assertFailsWith<RemoveRefusedException> {
            runUnderTest { skip.operations.remove(listOf("skip.txt"), force = true) }
        }
        assertTrue(failure.message!!.contains("sparse-checkout"), failure.message)
        assertTrue(skip.workTree.exists("skip.txt"))
        assertTrue(skip.index.getEntry("skip.txt") != null)

        val assume = Fixture()
        assume.workTree.write("assume.txt", "one\n".encodeToByteArray())
        assume.operations.add(listOf("assume.txt"))
        assume.commitAll()
        assume.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { it.withFlags(assumeValid = true) },
                version = 3
            )
        }
        assume.workTree.write("assume.txt", "local change\n".encodeToByteArray())

        assertEquals(1, runUnderTest { assume.operations.remove(listOf("assume.txt")) })
        assertFalse(assume.workTree.exists("assume.txt"))
        assertNull(assume.index.getEntry("assume.txt"))
    }

    @Test
    fun rmRequiresRecursiveForDirectoriesAndThenRemovesEmptyParents() {
        val f = Fixture()
        f.workTree.write("dir/a.txt", "a\n".encodeToByteArray())
        f.workTree.write("dir/sub/b.txt", "b\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()

        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.operations.remove(listOf("dir")) }
        }
        assertEquals(2, runUnderTest { f.operations.remove(listOf("dir"), recursive = true) })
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
        f.commitAll()

        assertEquals(1, runUnderTest { f.operations.remove(listOf("link.txt")) })
        assertFalse(f.workTree.isSymbolicLink("link.txt"))
        assertTrue(f.workTree.exists("target.txt"))
    }

    @Test
    fun rmUnknownPathAndEmptyPathspecFail() {
        val f = Fixture()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.operations.remove(listOf("missing.txt")) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.operations.remove(emptyList()) }
        }
    }

    @Test
    fun addAndRmReturnZeroWhenNothingChanged() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        assertEquals(1, runUnderTest { f.operations.add(listOf("a.txt")) })
        assertEquals(0, runUnderTest { f.operations.add(listOf("a.txt")) })
        assertTrue(f.index.getEntry("a.txt") != null)
    }

    @Test
    fun addAndCommitAllPreserveGitlinkEntriesInsteadOfDeletingOrRecursing() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        f.commitAll()
        val gitlinkId = f.repository.objectDatabase.insert(
            ObjectType.BLOB,
            "submodule commit placeholder\n".encodeToByteArray()
        )
        f.repository.indexFile.update { index ->
            DirCache(
                index.entries + DirCacheEntry(
                    path = "sub",
                    objectId = gitlinkId,
                    mode = FileMode.GITLINK
                ),
                index.version
            )
        }
        f.commitAll(message = "add submodule\n")
        f.workTree.write("sub/inner.txt", "inner\n".encodeToByteArray())

        assertEquals(0, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })
        assertEquals(FileMode.GITLINK, f.index.getEntry("sub")!!.mode)
        assertEquals(gitlinkId, f.index.getEntry("sub")!!.objectId)
        assertNull(f.index.getEntry("sub/inner.txt"))

        assertEquals(0, runUnderTest { f.operations.add(listOf("."), all = true) })
        assertEquals(FileMode.GITLINK, f.index.getEntry("sub")!!.mode)
        assertEquals(gitlinkId, f.index.getEntry("sub")!!.objectId)
        assertNull(f.index.getEntry("sub/inner.txt"))

        assertEquals(0, runUnderTest { f.operations.add(listOf("sub")) })
        assertEquals(gitlinkId, f.index.getEntry("sub")!!.objectId)
    }

    @Test
    fun addStagesAnUntrackedEmbeddedRepositoryAsAGitlink() {
        val f = Fixture()
        val nestedHead = f.repository.objectDatabase.insert(
            ObjectType.BLOB,
            "nested head placeholder\n".encodeToByteArray()
        )
        f.workTree.write("embedded/.git/HEAD", "ref: refs/heads/main\n".encodeToByteArray())
        f.workTree.write(
            "embedded/.git/refs/heads/main",
            "${nestedHead.name()}\n".encodeToByteArray()
        )
        f.workTree.write("embedded/inner.txt", "inner\n".encodeToByteArray())
        f.workTree.write("top.txt", "top\n".encodeToByteArray())

        assertEquals(0, runUnderTest { f.operations.add(emptyList(), updateOnly = true) })
        assertTrue(f.index.entries.isEmpty())

        assertEquals(2, runUnderTest { f.operations.add(listOf("."), all = true) })

        val entry = f.index.getEntry("embedded")!!
        assertEquals(FileMode.GITLINK, entry.mode)
        assertEquals(nestedHead, entry.objectId)
        assertEquals("top.txt", f.index.entries.single { it.path != "embedded" }.path)
        assertNull(f.index.getEntry("embedded/inner.txt"))
        assertNull(f.index.getEntry("embedded/.git/HEAD"))
    }

    @Test
    fun addRefusesAnEmbeddedRepositoryWithoutACommitAndLeavesTheIndexAlone() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        val before = f.index
        f.workTree.write("unborn/.git/HEAD", "ref: refs/heads/main\n".encodeToByteArray())
        f.workTree.write("unborn/inner.txt", "inner\n".encodeToByteArray())

        val failure = assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.operations.add(listOf("."), all = true) }
        }
        assertTrue(failure.message!!.contains("does not have a commit checked out"), failure.message)
        assertEquals(before, f.index)
        assertFalse(f.gitDir.exists("index.lock"))
    }

    @Test
    fun rmRemovesAGitlinkDirectoryAndItsIndexEntry() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.operations.add(listOf("a.txt"))
        val gitlinkId = f.repository.objectDatabase.insert(
            ObjectType.BLOB,
            "submodule commit placeholder\n".encodeToByteArray()
        )
        f.repository.indexFile.update { index ->
            DirCache(
                index.entries + DirCacheEntry(
                    path = "sub",
                    objectId = gitlinkId,
                    mode = FileMode.GITLINK
                ),
                index.version
            )
        }
        f.commitAll(message = "add submodule\n")
        f.workTree.write("sub/inner.txt", "inner\n".encodeToByteArray())

        assertEquals(1, runUnderTest { f.operations.remove(listOf("sub")) })

        assertNull(f.index.getEntry("sub"))
        assertFalse(f.workTree.exists("sub"))
        assertTrue(f.workTree.exists("a.txt"))
    }

    @Test
    fun rmRestoresAlreadyDeletedFilesWhenALaterDeletionFails() {
        val f = Fixture()
        f.workTree.write("a.txt", "a\n".encodeToByteArray())
        f.workTree.write("b.txt", "b\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()
        val before = f.index
        var failed = false
        val faultyWorkTree = object : org.kgit.core.fs.FileStore by f.workTree {
            override fun delete(path: String) {
                if (path == "b.txt" && !failed) {
                    failed = true
                    throw IllegalStateException("injected delete failure")
                }
                f.workTree.delete(path)
            }
        }
        val repository = Repository.open(f.gitDir, faultyWorkTree)

        assertFailsWith<IllegalStateException> {
            runUnderTest { IndexOperations(repository).remove(listOf("a.txt", "b.txt")) }
        }

        assertEquals(before, f.index)
        assertContentEquals("a\n".encodeToByteArray(), f.workTree.read("a.txt"))
        assertContentEquals("b\n".encodeToByteArray(), f.workTree.read("b.txt"))
        assertFalse(f.gitDir.exists("index.lock"))
    }

    @Test
    fun rmIgnoresExecutableBitChangesWhenCoreFilemodeIsFalse() {
        val f = Fixture()
        f.workTree.write("f.txt", "f\n".encodeToByteArray())
        f.operations.add(listOf("f.txt"))
        f.commitAll()
        f.workTree.setExecutable("f.txt", true)

        assertFailsWith<RemoveRefusedException> {
            runUnderTest { IndexOperations(f.repository).remove(listOf("f.txt")) }
        }

        f.repository.config.setString("core", null, "filemode", "false")
        assertEquals(1, runUnderTest { IndexOperations(f.repository).remove(listOf("f.txt")) })
        assertFalse(f.workTree.exists("f.txt"))
        assertNull(f.index.getEntry("f.txt"))
    }

    @Test
    fun ignoreCaseAddAllKeepsTheIndexSpellingOfACaseOnlyRename() {
        val f = Fixture(ignoreCase = true)
        f.workTree.write("File.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()

        f.workTree.move("File.txt", "file.txt")
        f.workTree.write("file.txt", "two\n".encodeToByteArray())
        assertEquals(1, runUnderTest { f.operations.add(emptyList(), all = true) })

        val index = f.index
        assertEquals(listOf("File.txt"), index.entries.map { it.path })
        assertContentEquals(
            "two\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(index.getEntry("File.txt")!!.objectId).data
        )
        // The renamed worktree spelling is untouched and no untracked file is
        // left behind because the index path still covers it case-insensitively.
        assertTrue(f.workTree.exists("file.txt"))
        assertEquals(emptyList(), runUnderTest { StatusService(f.repository).compute() }.untracked)
    }

    @Test
    fun ignoreCaseExplicitIndexSpellingUpdatesTheExistingEntry() {
        val f = Fixture(ignoreCase = true)
        f.workTree.write("File.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()

        f.workTree.move("File.txt", "file.txt")
        f.workTree.write("file.txt", "two\n".encodeToByteArray())
        assertEquals(1, runUnderTest { f.operations.add(listOf("File.txt")) })

        assertEquals(listOf("File.txt"), f.index.entries.map { it.path })
        assertContentEquals(
            "two\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(f.index.getEntry("File.txt")!!.objectId).data
        )
    }

    @Test
    fun ignoreCaseWorktreeSpellingDoesNotRestageTheExistingEntry() {
        val f = Fixture(ignoreCase = true)
        f.workTree.write("File.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()
        val first = f.index.getEntry("File.txt")!!.objectId

        f.workTree.move("File.txt", "file.txt")
        f.workTree.write("file.txt", "two\n".encodeToByteArray())
        assertEquals(0, runUnderTest { f.operations.add(listOf("file.txt")) })

        assertEquals(listOf("File.txt"), f.index.entries.map { it.path })
        assertEquals(first, f.index.getEntry("File.txt")!!.objectId)
    }

    @Test
    fun ignoreCaseUpdateOnlyUsesTheIndexSpelling() {
        val f = Fixture(ignoreCase = true)
        f.workTree.write("File.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()

        f.workTree.move("File.txt", "file.txt")
        f.workTree.write("file.txt", "two\n".encodeToByteArray())
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.operations.add(listOf("file.txt"), updateOnly = true) }
        }
        assertEquals(1, runUnderTest { f.operations.add(listOf("File.txt"), updateOnly = true) })
        assertContentEquals(
            "two\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(f.index.getEntry("File.txt")!!.objectId).data
        )
    }

    @Test
    fun ignoreCaseDirectoryPathspecDoesNotRestateTheTrackedSpelling() {
        val f = Fixture(ignoreCase = true)
        f.workTree.write("Dir/old", "old\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()
        val oldBlob = f.index.getEntry("Dir/old")!!.objectId

        f.workTree.move("Dir/old", "dir/old")
        f.workTree.write("dir/old", "changed\n".encodeToByteArray())
        f.workTree.write("dir/new", "new\n".encodeToByteArray())

        assertEquals(1, runUnderTest { f.operations.add(listOf("dir/")) })
        assertEquals(listOf("Dir/new", "Dir/old"), f.index.entries.map { it.path }.sorted())
        assertEquals(oldBlob, f.index.getEntry("Dir/old")!!.objectId)

        assertEquals(1, runUnderTest { f.operations.add(listOf("Dir/")) })
        assertContentEquals(
            "changed\n".encodeToByteArray(),
            f.repository.objectDatabase.readRaw(f.index.getEntry("Dir/old")!!.objectId).data
        )
        assertEquals("new\n", f.repository.objectDatabase
            .readRaw(f.index.getEntry("Dir/new")!!.objectId).data.decodeToString())
    }

    @Test
    fun withoutIgnoreCaseACaseOnlyRenameReplacesTheIndexPath() {
        val f = Fixture()
        f.workTree.write("File.txt", "one\n".encodeToByteArray())
        f.operations.add(listOf("."))
        f.commitAll()

        f.workTree.move("File.txt", "file.txt")
        f.workTree.write("file.txt", "two\n".encodeToByteArray())
        runUnderTest { f.operations.add(emptyList(), all = true) }

        assertEquals(listOf("file.txt"), f.index.entries.map { it.path })
    }

    private fun DirCacheEntry.withSkipWorktree(): DirCacheEntry =
        withFlags(skipWorktree = true)

    private fun DirCacheEntry.withFlags(
        assumeValid: Boolean = this.assumeValid,
        skipWorktree: Boolean = this.skipWorktree
    ): DirCacheEntry = DirCacheEntry(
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
        assumeValid = assumeValid,
        skipWorktree = skipWorktree,
        intentToAdd = intentToAdd
    )
}
