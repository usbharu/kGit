package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.diff.ConflictStyle
import org.kgit.core.diff.ThreeWayMerge
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.index.IndexExtension
import org.kgit.core.objects.Blob
import org.kgit.core.objects.Commit
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.RemoveRefusedException
import org.kgit.core.worktree.StatusService
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.UntrackedFilesMode
import org.kgit.core.worktree.UnsupportedGitAttributeException
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class MergeServiceTest {
    private fun fixture(): WorktreeFixture = WorktreeFixture()

    private fun diverged(
        fixture: WorktreeFixture,
        baseFiles: List<TestFile>,
        ourFiles: List<TestFile>,
        theirFiles: List<TestFile>
    ): Triple<ObjectId, ObjectId, ObjectId> {
        val baseTree = fixture.tree(baseFiles)
        val baseCommit = fixture.commit(baseTree, message = "base")
        val theirTree = fixture.tree(theirFiles)
        val theirCommit = fixture.commit(theirTree, listOf(baseCommit), "theirs")
        val ourTree = fixture.tree(ourFiles)
        val ourCommit = fixture.commit(ourTree, listOf(baseCommit), "ours")
        fixture.initialise(ourCommit, ourTree)
        fixture.setBranch("side", theirCommit)
        return Triple(baseCommit, ourCommit, theirCommit)
    }

    private fun service(fixture: WorktreeFixture) = MergeService(fixture.repository)

    private fun merge(
        fixture: WorktreeFixture,
        target: ObjectId,
        message: String = "Merge branch 'side'\n",
        noFf: Boolean = false,
        ffOnly: Boolean = false,
        commit: Boolean = true,
        ff: Boolean = false,
        intoName: String? = null
    ): MergeResult = service(fixture).merge(
        target = target,
        author = fixture.ident,
        committer = fixture.ident,
        message = message,
        noFf = noFf,
        ffOnly = ffOnly,
        targetArg = "side",
        targetLabel = "side",
        commit = commit,
        ff = ff,
        intoName = intoName
    )

    private fun setFlag(
        fixture: WorktreeFixture,
        path: String,
        skipWorktree: Boolean
    ) {
        fixture.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    if (entry.path != path) {
                        entry
                    } else {
                        entry.withFlags(
                            assumeValid = !skipWorktree,
                            skipWorktree = skipWorktree
                        )
                    }
                },
                version = 3
            )
        }
    }

    private fun blobText(fixture: WorktreeFixture, id: ObjectId): String =
        fixture.objects.readRaw(id).data.decodeToString()

    private fun assertNoConflictsInIndex(fixture: WorktreeFixture) {
        assertTrue(
            fixture.repository.indexFile.read().entries.none { it.stage != 0 },
            fixture.repository.indexFile.read().entries.toString()
        )
    }

    private fun stages(fixture: WorktreeFixture, path: String): List<DirCacheEntry> =
        fixture.repository.indexFile.read().getEntries(path)

    @Test
    fun fastForwardMovesHeadAndWorktreeAndWritesTheMergeReflog() {
        val fixture = fixture()
        val baseTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(baseTree, message = "base")
        fixture.initialise(baseCommit, baseTree)
        val sideTree = fixture.tree(
            listOf(TestFile.text("a.txt", "a\n"), TestFile.text("c.txt", "c\n"))
        )
        val sideCommit = fixture.commit(sideTree, listOf(baseCommit), "side")
        fixture.setBranch("side", sideCommit)

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.FAST_FORWARD, result.status)
        assertEquals(sideCommit, fixture.headId())
        assertEquals("c\n", fixture.read("c.txt"))
        assertNoConflictsInIndex(fixture)
        assertEquals(
            baseCommit,
            ObjectId.fromString(fixture.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
        val reflog = fixture.gitStore.read("logs/refs/heads/main").decodeToString()
        assertTrue(reflog.contains("merge side: Fast-forward"), reflog)
        assertTrue(reflog.contains("${baseCommit.name()} ${sideCommit.name()} "), reflog)
    }

    @Test
    fun targetAlreadyMergedIsUpToDateAndLeavesNoMergeState() {
        val fixture = fixture()
        val baseTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(baseTree, message = "base")
        val sideTree = fixture.tree(
            listOf(TestFile.text("a.txt", "a\n"), TestFile.text("c.txt", "c\n"))
        )
        val sideCommit = fixture.commit(sideTree, listOf(baseCommit), "side")
        fixture.initialise(sideCommit, sideTree)

        val result = runUnderTest { merge(fixture, baseCommit) }

        assertEquals(MergeStatus.UP_TO_DATE, result.status)
        assertEquals(sideCommit, fixture.headId())
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertEquals(
            sideCommit,
            ObjectId.fromString(fixture.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
    }

    @Test
    fun noFfCreatesAMergeCommitEvenWhenFastForwardIsPossible() {
        val fixture = fixture()
        val baseTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(baseTree, message = "base")
        fixture.initialise(baseCommit, baseTree)
        val sideTree = fixture.tree(
            listOf(TestFile.text("a.txt", "a\n"), TestFile.text("c.txt", "c\n"))
        )
        val sideCommit = fixture.commit(sideTree, listOf(baseCommit), "side")
        fixture.setBranch("side", sideCommit)

        val result = runUnderTest { merge(fixture, sideCommit, noFf = true) }

        assertEquals(MergeStatus.MERGED, result.status)
        val mergeCommit = result.mergeCommit
        assertNotNull(mergeCommit)
        val parsed = fixture.objects.read(mergeCommit) as Commit
        assertEquals(listOf(baseCommit, sideCommit), parsed.parents)
        assertEquals(sideTree, parsed.tree)
        assertEquals("Merge branch 'side'\n", parsed.message)
        assertEquals(mergeCommit, fixture.headId())
        assertNoConflictsInIndex(fixture)
        assertTrue(
            fixture.gitStore.read("logs/refs/heads/main").decodeToString()
                .contains("merge side: Merge made by the 'ort' strategy.")
        )
    }

    @Test
    fun nonOverlappingContentChangesMergeCleanlyIntoANewTreeAndCommit() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "A\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nb\nC\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.MERGED, result.status)
        assertEquals(listOf("f.txt"), result.autoMerging)
        assertEquals("A\nb\nC\n", fixture.read("f.txt"))
        val expectedTree = fixture.tree(listOf(TestFile.text("f.txt", "A\nb\nC\n")))
        val parsed = fixture.objects.read(result.mergeCommit!!) as Commit
        assertEquals(expectedTree, parsed.tree)
        assertEquals(listOf(ourCommit, sideCommit), parsed.parents)
        assertEquals("Merge branch 'side'\n", parsed.message)
        assertEquals(result.mergeCommit, fixture.headId())
        assertNoConflictsInIndex(fixture)
        assertEquals(
            fixture.objects.insert(
                org.kgit.core.ObjectType.BLOB,
                "A\nb\nC\n".encodeToByteArray()
            ),
            fixture.indexEntry("f.txt")!!.objectId
        )
    }

    @Test
    fun treeMergeAppliesMergeFileConflictSimplification() {
        val fixture = fixture()
        val base = "c\na\nb\nf\n"
        val ours = "o1\na\nb\no2\n"
        val theirs = "t1\na\nb\nt2\n"
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", base)),
            listOf(TestFile.text("f.txt", ours)),
            listOf(TestFile.text("f.txt", theirs))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertEquals(1, result.conflicts.size)
        val expected = ThreeWayMerge.merge(
            base.encodeToByteArray(),
            ours.encodeToByteArray(),
            theirs.encodeToByteArray(),
            oursLabel = "HEAD",
            theirsLabel = "side",
            mergeFileStyle = true
        )
        assertTrue(expected.conflicts)
        assertContentEquals(expected.merged, fixture.workTree.read("f.txt"))
        assertEquals(1, expected.conflictCount)
    }

    @Test
    fun diff3ConflictStyleUsesTheMergeBaseLabelAndBaseSection() {
        val fixture = fixture()
        val base = "a\nb\nc\n"
        val ours = "a\nMAIN\nc\n"
        val theirs = "a\nSIDE\nc\n"
        val (baseCommit, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", base)),
            listOf(TestFile.text("f.txt", ours)),
            listOf(TestFile.text("f.txt", theirs))
        )
        fixture.repository.config.setString("merge", null, "conflictStyle", "diff3")

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        val expected = ThreeWayMerge.merge(
            base.encodeToByteArray(),
            ours.encodeToByteArray(),
            theirs.encodeToByteArray(),
            oursLabel = "HEAD",
            theirsLabel = "side",
            mergeFileStyle = true,
            conflictStyle = ConflictStyle.DIFF3,
            baseLabel = baseCommit.name().substring(0, 7)
        )
        assertContentEquals(expected.merged, fixture.workTree.read("f.txt"))
    }

    @Test
    fun zdiff3ConflictStyleHonorsCoreAbbrev() {
        val fixture = fixture()
        val base = "a\nb\nc\nd\n"
        val ours = "a\nPREFIX\nMAIN\nSUFFIX\nc\nd\n"
        val theirs = "a\nPREFIX\nSIDE\nSUFFIX\nc\nd\n"
        val (baseCommit, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", base)),
            listOf(TestFile.text("f.txt", ours)),
            listOf(TestFile.text("f.txt", theirs))
        )
        fixture.repository.config.setString("merge", null, "conflictStyle", "zdiff3")
        fixture.repository.config.setString("core", null, "abbrev", "12")

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        val expected = ThreeWayMerge.merge(
            base.encodeToByteArray(),
            ours.encodeToByteArray(),
            theirs.encodeToByteArray(),
            oursLabel = "HEAD",
            theirsLabel = "side",
            mergeFileStyle = true,
            conflictStyle = ConflictStyle.ZDIFF3,
            baseLabel = baseCommit.name().substring(0, 12)
        )
        assertContentEquals(expected.merged, fixture.workTree.read("f.txt"))
    }

    @Test
    fun conflictMergeWritesAutoMergeTreeAndAbortRemovesIt() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nMAIN\nc\n")),
            listOf(TestFile.text("f.txt", "a\nSIDE\nc\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        val autoMerge = fixture.repository.refDatabase.resolve("AUTO_MERGE")
        assertNotNull(autoMerge)
        val item = TreeFlattener(fixture.objects).flatten(autoMerge).single()
        assertEquals("f.txt", item.path)
        assertContentEquals(
            fixture.workTree.read("f.txt"),
            (fixture.objects.read(item.id) as Blob).data
        )

        runUnderTest { service(fixture).abort(fixture.ident) }

        assertNull(fixture.repository.refDatabase.resolve("AUTO_MERGE"))
    }

    @Test
    fun noFfNoCommitWritesTheNoFfMergeMode() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "A\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nb\nC\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit, noFf = true, commit = false) }

        assertEquals(MergeStatus.MERGED, result.status)
        assertEquals(ourCommit, fixture.headId())
        assertEquals("no-ff", fixture.gitStore.read("MERGE_MODE").decodeToString())
        assertEquals(
            "Merge branch 'side'\n",
            fixture.gitStore.read("MERGE_MSG").decodeToString()
        )
    }

    @Test
    fun conflictWithNoFfRecordsNoFfModeAndTheConflictMessageSection() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit, noFf = true) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertEquals("no-ff", fixture.gitStore.read("MERGE_MODE").decodeToString())
        assertEquals(
            "Merge branch 'side'\n\n# Conflicts:\n#\tf.txt\n",
            fixture.gitStore.read("MERGE_MSG").decodeToString()
        )
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun explicitEmptyMessageLeavesTheCleanMergeUncommittedWithState() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "A\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nb\nC\n"))
        )

        val failure = assertFailsWith<RemoveRefusedException> {
            runUnderTest { merge(fixture, sideCommit, message = "") }
        }
        assertTrue(
            failure.message!!.contains("error: Empty commit message."),
            failure.message
        )
        assertEquals(ourCommit, fixture.headId())
        assertEquals("A\nb\nC\n", fixture.read("f.txt"))
        assertEquals("\n", fixture.gitStore.read("MERGE_MSG").decodeToString())
        assertEquals(
            sideCommit.name() + "\n",
            fixture.gitStore.read("MERGE_HEAD").decodeToString()
        )
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun conflictAndAbortPreserveUnknownOptionalIndexExtensions() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )
        val extension = IndexExtension("ZZZZ", byteArrayOf(9, 10))
        fixture.repository.indexFile.update { index ->
            DirCache(index.entries, index.version, listOf(extension))
        }

        runUnderTest { merge(fixture, sideCommit) }
        assertEquals(listOf(extension), fixture.repository.indexFile.read().extensions)

        runUnderTest { service(fixture).abort(fixture.ident) }
        assertEquals(listOf(extension), fixture.repository.indexFile.read().extensions)
    }

    @Test
    fun gitattributesBinaryAndMinusMergeForceBinaryConflictKeepingOurs() {
        for (attribute in listOf("binary", "-merge")) {
            val fixture = fixture()
            val attrs = TestFile.text(".gitattributes", "f.txt $attribute\n")
            val baseFiles = listOf(attrs, TestFile.text("f.txt", "a\nb\nc\n"))
            val (_, _, sideCommit) = diverged(
                fixture,
                baseFiles,
                listOf(attrs, TestFile.text("f.txt", "a\nOURS\nc\n")),
                listOf(attrs, TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
            )

            val result = runUnderTest { merge(fixture, sideCommit) }

            assertEquals(MergeStatus.CONFLICT, result.status)
            val conflict = result.conflicts.single()
            assertEquals("f.txt", conflict.path)
            assertTrue(conflict.binary, "attribute=$attribute")
            assertEquals("a\nOURS\nc\n", fixture.read("f.txt"))
            assertEquals(listOf(1, 2, 3), stages(fixture, "f.txt").map { it.stage })
            assertTrue(result.warnings.any { "Cannot merge binary files" in it })
        }
    }

    @Test
    fun unsetMergeUsesTextMergeAndUnsupportedMergeDriversFailClosed() {
        val textFixture = fixture()
        val textAttrs = TestFile.text(".gitattributes", "f.txt !merge\n")
        val textBase = listOf(textAttrs, TestFile.text("f.txt", "a\nb\nc\n"))
        val (_, _, textSide) = diverged(
            textFixture,
            textBase,
            listOf(textAttrs, TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(textAttrs, TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )

        val textResult = runUnderTest { merge(textFixture, textSide) }

        assertEquals(MergeStatus.CONFLICT, textResult.status)
        val textConflict = textResult.conflicts.single()
        assertFalse(textConflict.binary)
        assertEquals(
            "a\n<<<<<<< HEAD\nOURS\n=======\nTHEIRS\n>>>>>>> side\nc\n",
            textFixture.read("f.txt")
        )

        for (attribute in listOf("merge=union", "merge=my-driver")) {
            val fixture = fixture()
            val attrs = TestFile.text(".gitattributes", "f.txt $attribute\n")
            val baseFiles = listOf(attrs, TestFile.text("f.txt", "a\nb\nc\n"))
            val (_, ourCommit, sideCommit) = diverged(
                fixture,
                baseFiles,
                listOf(attrs, TestFile.text("f.txt", "a\nOURS\nc\n")),
                listOf(attrs, TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
            )
            val indexBefore = fixture.repository.indexFile.read()

            val failure = assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { merge(fixture, sideCommit) }
            }

            assertEquals("f.txt", failure.path)
            assertEquals("merge", failure.attribute)
            assertEquals(attribute.substringAfter("="), failure.value)
            assertEquals(ourCommit, fixture.headId())
            assertEquals("a\nOURS\nc\n", fixture.read("f.txt"))
            assertEquals(indexBefore, fixture.repository.indexFile.read())
            assertFalse(fixture.gitStore.exists("MERGE_HEAD"))
        }
    }

    @Test
    fun contentConflictWritesMarkersStagesAndMergeStateAndAbortRestoresEverything() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertTrue(result.hasConflicts)
        assertEquals(1, result.conflicts.size)
        assertEquals(MergeConflictType.CONTENT, result.conflicts.single().type)
        assertEquals("a\n<<<<<<< HEAD\nOURS\n=======\nTHEIRS\n>>>>>>> side\nc\n", fixture.read("f.txt"))
        assertEquals(ourCommit, fixture.headId())
        val entries = stages(fixture, "f.txt")
        assertEquals(listOf(1, 2, 3), entries.map { it.stage })
        assertTrue(entries.all { it.path == "f.txt" })
        assertNull(fixture.indexEntry("f.txt"))
        assertEquals(
            sideCommit.name() + "\n",
            fixture.gitStore.read("MERGE_HEAD").decodeToString()
        )
        assertEquals(
            "Merge branch 'side'\n\n# Conflicts:\n#\tf.txt\n",
            fixture.gitStore.read("MERGE_MSG").decodeToString()
        )
        assertEquals(
            ourCommit.name() + "\n",
            fixture.gitStore.read("ORIG_HEAD").decodeToString()
        )

        val abort = runUnderTest { service(fixture).abort(fixture.ident) }

        assertEquals(ourCommit, abort.restoredHead)
        assertEquals(ourCommit, fixture.headId())
        assertEquals("a\nOURS\nc\n", fixture.read("f.txt"))
        assertNoConflictsInIndex(fixture)
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertFalse(fixture.repository.gitDir.isFile("MERGE_MSG"))
        assertTrue(
            fixture.gitStore.read("logs/HEAD").decodeToString()
                .contains("reset: moving to HEAD")
        )
    }

    @Test
    fun modifyDeleteConflictsWriteTheCorrectStagesAndKeepTheExistingVersion() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            listOf(TestFile.text("f.txt", "ours\n")),
            emptyList()
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertEquals(MergeConflictType.MODIFY_DELETE, result.conflicts.single().type)
        assertEquals("ours\n", fixture.read("f.txt"))
        val entries = stages(fixture, "f.txt")
        assertEquals(listOf(1, 2), entries.map { it.stage })
        assertEquals(ourCommit, fixture.headId())
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun deleteModifyConflictChecksOutTheModifiedVersionWithStageThree() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            emptyList(),
            listOf(TestFile.text("f.txt", "theirs\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertEquals(MergeConflictType.DELETE_MODIFY, result.conflicts.single().type)
        assertEquals("theirs\n", fixture.read("f.txt"))
        val entries = stages(fixture, "f.txt")
        assertEquals(listOf(1, 3), entries.map { it.stage })
        val status = StatusService(fixture.repository).compute(UntrackedFilesMode.NO)
        assertEquals("DU", status.unmerged.single().code)
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun addAddConflictHasOnlyStagesTwoAndThreeAndMarkerContent() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("other.txt", "other\n")),
            listOf(TestFile.text("new.txt", "ours\n")),
            listOf(TestFile.text("new.txt", "theirs\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertEquals(MergeConflictType.ADD_ADD, result.conflicts.single().type)
        assertEquals("<<<<<<< HEAD\nours\n=======\ntheirs\n>>>>>>> side\n", fixture.read("new.txt"))
        assertEquals(listOf(2, 3), stages(fixture, "new.txt").map { it.stage })
        val status = StatusService(fixture.repository).compute(UntrackedFilesMode.NO)
        assertEquals("AA", status.unmerged.single().code)
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun binaryBothChangedConflictsWithoutMarkersAndKeepsOurs() {
        val fixture = fixture()
        val base = byteArrayOf('b'.code.toByte(), 0, '0'.code.toByte())
        val ours = byteArrayOf('b'.code.toByte(), 0, '1'.code.toByte())
        val theirs = byteArrayOf('b'.code.toByte(), 0, '2'.code.toByte())
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile("b.bin", base, org.kgit.core.objects.FileMode.REGULAR_FILE)),
            listOf(TestFile("b.bin", ours, org.kgit.core.objects.FileMode.REGULAR_FILE)),
            listOf(TestFile("b.bin", theirs, org.kgit.core.objects.FileMode.REGULAR_FILE))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        val conflict = result.conflicts.single()
        assertEquals(MergeConflictType.BINARY, conflict.type)
        assertTrue(conflict.binary)
        assertTrue(
            result.warnings.any { it.contains("Cannot merge binary files: b.bin") },
            result.warnings.toString()
        )
        assertContentEquals(ours, fixture.workTree.read("b.bin"))
        assertEquals(listOf(1, 2, 3), stages(fixture, "b.bin").map { it.stage })
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun cleanFileToDirectoryTransitionReplacesTheTrackedFile() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("a", "base\n")),
            listOf(TestFile.text("a", "base\n")),
            listOf(TestFile.text("a/b", "side\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.MERGED, result.status)
        assertTrue(fixture.workTree.isDirectory("a"))
        assertFalse(fixture.workTree.isFile("a"))
        assertEquals("side\n", fixture.read("a/b"))
        assertNoConflictsInIndex(fixture)
        assertEquals(listOf("a/b"), fixture.repository.indexFile.read().entries.map { it.path })
    }

    @Test
    fun conflictMergeCanStillReplaceADirectoryWhoseTrackedFilesAreDeleted() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(
                TestFile.text("dir/file.txt", "tracked\n"),
                TestFile.text("conf.txt", "a\nb\nc\n")
            ),
            listOf(
                TestFile.text("dir/file.txt", "tracked\n"),
                TestFile.text("conf.txt", "a\nOURS\nc\n")
            ),
            listOf(
                TestFile.text("dir", "now a file\n"),
                TestFile.text("conf.txt", "a\nTHEIRS\nc\n")
            )
        )

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.CONFLICT, result.status)
        assertTrue(fixture.workTree.isFile("dir"))
        assertEquals("now a file\n", fixture.read("dir"))
        assertEquals(
            "a\n<<<<<<< HEAD\nOURS\n=======\nTHEIRS\n>>>>>>> side\nc\n",
            fixture.read("conf.txt")
        )
        assertEquals(listOf(1, 2, 3), stages(fixture, "conf.txt").map { it.stage })
        assertNotNull(fixture.indexEntry("dir"))
        assertNull(fixture.indexEntry("dir/file.txt"))
        runUnderTest { service(fixture).abort(fixture.ident) }
    }

    @Test
    fun dirtyWorktreeAndIndexAreRefusedBeforeAnyChange() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            listOf(TestFile.text("f.txt", "ours\n")),
            listOf(TestFile.text("f.txt", "theirs\n"))
        )
        fixture.workTree.write("f.txt", "dirty\n".encodeToByteArray())

        val failure = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(fixture, sideCommit) }
        }
        assertTrue(failure.message!!.contains("local changes"), failure.message)
        assertEquals(ourCommit, fixture.headId())
        assertEquals("dirty\n", fixture.read("f.txt"))
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))

        fixture.workTree.write("f.txt", "staged\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("f.txt"))
        val staged = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(fixture, sideCommit) }
        }
        assertTrue(staged.message!!.contains("local changes"), staged.message)
        assertEquals(ourCommit, fixture.headId())
    }

    @Test
    fun skipWorktreeAndAssumeUnchangedEditsOnTouchedPathsRefuseTheMerge() {
        for (skipWorktree in listOf(true, false)) {
            val fixture = fixture()
            val (_, ourCommit, sideCommit) = diverged(
                fixture,
                listOf(TestFile.text("f.txt", "base\n")),
                listOf(TestFile.text("f.txt", "ours\n")),
                listOf(TestFile.text("f.txt", "theirs\n"))
            )
            setFlag(fixture, "f.txt", skipWorktree)
            fixture.workTree.write("f.txt", "local\n".encodeToByteArray())

            val failure = assertFailsWith<MergeLocalChangesException> {
                runUnderTest { merge(fixture, sideCommit) }
            }

            assertEquals(2, failure.exitCode)
            assertTrue(failure.message!!.contains("would be overwritten by merge"), failure.message)
            assertTrue(failure.message!!.contains("f.txt"), failure.message)
            assertEquals(ourCommit, fixture.headId())
            assertEquals("local\n", fixture.read("f.txt"))
            assertEquals("ours\n", blobText(fixture, fixture.indexEntry("f.txt")!!.objectId))
            assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
            assertEquals(
                ourCommit,
                ObjectId.fromString(
                    fixture.gitStore.read("ORIG_HEAD").decodeToString().trim()
                )
            )
            assertEquals(skipWorktree, fixture.indexEntry("f.txt")!!.skipWorktree)
            assertEquals(!skipWorktree, fixture.indexEntry("f.txt")!!.assumeValid)
        }
    }

    @Test
    fun unrelatedFlaggedEditSurvivesAMergeThatDoesNotTouchItsPath() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("u.txt", "u\n")),
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("u.txt", "u\n")),
            listOf(
                TestFile.text("f.txt", "theirs\n"),
                TestFile.text("u.txt", "u\n")
            )
        )
        setFlag(fixture, "u.txt", skipWorktree = true)
        fixture.workTree.write("u.txt", "local\n".encodeToByteArray())

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.MERGED, result.status)
        assertEquals("theirs\n", fixture.read("f.txt"))
        assertEquals("local\n", fixture.read("u.txt"))
        assertTrue(fixture.indexEntry("u.txt")!!.skipWorktree)
    }

    @Test
    fun mergeFfOnlyConfigRefusesADivergedTargetBeforeChangingState() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            listOf(TestFile.text("f.txt", "ours\n")),
            listOf(TestFile.text("f.txt", "theirs\n"))
        )
        fixture.repository.config.setString("merge", null, "ff", "only")

        assertFailsWith<MergeNotFastForwardException> {
            runUnderTest { merge(fixture, sideCommit) }
        }

        assertEquals(ourCommit, fixture.headId())
        assertEquals("ours\n", fixture.read("f.txt"))
        assertEquals(
            ourCommit,
            ObjectId.fromString(fixture.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
    }

    @Test
    fun mergeFfFalseConfigCreatesAMergeCommitForAFastForwardableTarget() {
        val fixture = fixture()
        val baseTree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val baseCommit = fixture.commit(baseTree, message = "base")
        fixture.initialise(baseCommit, baseTree)
        val sideTree = fixture.tree(
            listOf(TestFile.text("a.txt", "a\n"), TestFile.text("s.txt", "s\n"))
        )
        val sideCommit = fixture.commit(sideTree, listOf(baseCommit), "side")
        fixture.setBranch("side", sideCommit)
        fixture.repository.config.setString("merge", null, "ff", "false")

        val result = runUnderTest { merge(fixture, sideCommit) }

        assertEquals(MergeStatus.MERGED, result.status)
        assertNotNull(result.mergeCommit)
        assertEquals(listOf(baseCommit, sideCommit), result.parents)
        assertEquals(result.mergeCommit, fixture.headId())
        assertEquals("s\n", fixture.read("s.txt"))
    }

    @Test
    fun explicitFfFlagsOverrideMergeFfConfig() {
        val fastForward = fixture()
        val ffBaseTree = fastForward.tree(listOf(TestFile.text("a.txt", "a\n")))
        val ffBase = fastForward.commit(ffBaseTree, message = "base")
        fastForward.initialise(ffBase, ffBaseTree)
        val ffSideTree = fastForward.tree(
            listOf(TestFile.text("a.txt", "a\n"), TestFile.text("s.txt", "s\n"))
        )
        val ffSide = fastForward.commit(ffSideTree, listOf(ffBase), "side")
        fastForward.setBranch("side", ffSide)
        fastForward.repository.config.setString("merge", null, "ff", "false")

        val forced = runUnderTest { merge(fastForward, ffSide, ff = true) }
        assertEquals(MergeStatus.FAST_FORWARD, forced.status)
        assertEquals(ffSide, fastForward.headId())

        val mergeCommit = fixture()
        val mcBaseTree = mergeCommit.tree(listOf(TestFile.text("a.txt", "a\n")))
        val mcBase = mergeCommit.commit(mcBaseTree, message = "base")
        mergeCommit.initialise(mcBase, mcBaseTree)
        val mcSideTree = mergeCommit.tree(
            listOf(TestFile.text("a.txt", "a\n"), TestFile.text("s.txt", "s\n"))
        )
        val mcSide = mergeCommit.commit(mcSideTree, listOf(mcBase), "side")
        mergeCommit.setBranch("side", mcSide)

        val noFf = runUnderTest { merge(mergeCommit, mcSide, noFf = true) }
        assertEquals(MergeStatus.MERGED, noFf.status)
        assertEquals(listOf(mcBase, mcSide), noFf.parents)
    }

    @Test
    fun defaultMergeMessageNamesTheDestinationBranchUnlessSuppressed() {
        fun messageOnTopic(
            configure: (WorktreeFixture) -> Unit = {},
            intoName: String? = null
        ): String {
            val fixture = fixture()
            val (_, ourCommit, sideCommit) = diverged(
                fixture,
                listOf(TestFile.text("f.txt", "base\n"), TestFile.text("g.txt", "g\n")),
                listOf(TestFile.text("f.txt", "ours\n"), TestFile.text("g.txt", "g\n")),
                listOf(TestFile.text("f.txt", "base\n"), TestFile.text("g.txt", "side\n"))
            )
            fixture.setBranch("topic", ourCommit)
            fixture.repository.refDatabase.setHeadSymbolic("refs/heads/topic")
            configure(fixture)
            val result = runUnderTest {
                merge(
                    fixture,
                    sideCommit,
                    message = "Merge branch 'side'\n",
                    intoName = intoName
                )
            }
            return Commit.parse(
                fixture.objects.readRaw(result.mergeCommit!!).data
            ).message
        }

        assertEquals("Merge branch 'side' into topic\n", messageOnTopic())
        assertEquals(
            "Merge branch 'side'\n",
            messageOnTopic({ it.repository.config.setString("merge", null, "suppressDest", "to*") })
        )
        assertEquals(
            "Merge branch 'side' into custom\n",
            messageOnTopic(intoName = "custom")
        )
    }

    @Test
    fun unrelatedUnstagedChangesSurviveFastForwardAndThreeWayMerges() {
        val fastForward = fixture()
        val ffBase = fastForward.tree(
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("u.txt", "u\n"))
        )
        val ffBaseCommit = fastForward.commit(ffBase, message = "base")
        fastForward.initialise(ffBaseCommit, ffBase)
        val ffSideTree = fastForward.tree(
            listOf(
                TestFile.text("f.txt", "base\n"),
                TestFile.text("u.txt", "u\n"),
                TestFile.text("side.txt", "side\n")
            )
        )
        val ffSide = fastForward.commit(ffSideTree, listOf(ffBaseCommit), "side")
        fastForward.setBranch("side", ffSide)
        fastForward.workTree.write("u.txt", "dirty\n".encodeToByteArray())

        val ff = runUnderTest { merge(fastForward, ffSide) }
        assertEquals(MergeStatus.FAST_FORWARD, ff.status)
        assertEquals("dirty\n", fastForward.read("u.txt"))
        assertEquals("side\n", fastForward.read("side.txt"))

        val threeWay = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            threeWay,
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("u.txt", "u\n")),
            listOf(TestFile.text("f.txt", "ours\n"), TestFile.text("u.txt", "u\n")),
            listOf(
                TestFile.text("f.txt", "base\n"),
                TestFile.text("u.txt", "u\n"),
                TestFile.text("g.txt", "side\n")
            )
        )
        threeWay.workTree.write("u.txt", "dirty\n".encodeToByteArray())

        val merged = runUnderTest { merge(threeWay, sideCommit) }
        assertEquals(MergeStatus.MERGED, merged.status)
        assertEquals(ourCommit, merged.previousHead)
        assertEquals("ours\n", threeWay.read("f.txt"))
        assertEquals("dirty\n", threeWay.read("u.txt"))
        assertEquals("side\n", threeWay.read("g.txt"))
        val status = StatusService(threeWay.repository).compute(UntrackedFilesMode.NO)
        assertEquals(
            listOf("u.txt"),
            status.changed.map { it.path }
        )
    }

    @Test
    fun stagedChangesAndUnstagedChangesToTouchedPathsStillRefuseTheMerge() {
        val stagedFixture = fixture()
        val (_, stagedHead, stagedSide) = diverged(
            stagedFixture,
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("u.txt", "u\n")),
            listOf(TestFile.text("f.txt", "ours\n"), TestFile.text("u.txt", "u\n")),
            listOf(TestFile.text("f.txt", "theirs\n"), TestFile.text("u.txt", "u\n"))
        )
        stagedFixture.workTree.write("u.txt", "staged\n".encodeToByteArray())
        IndexOperations(stagedFixture.repository).add(listOf("u.txt"))
        val staged = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(stagedFixture, stagedSide) }
        }
        assertTrue(staged.message!!.contains("u.txt"), staged.message)
        assertEquals(stagedHead, stagedFixture.headId())

        val dirtyFixture = fixture()
        val (_, dirtyHead, dirtySide) = diverged(
            dirtyFixture,
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("u.txt", "u\n")),
            listOf(TestFile.text("f.txt", "ours\n"), TestFile.text("u.txt", "u\n")),
            listOf(TestFile.text("f.txt", "theirs\n"), TestFile.text("u.txt", "u\n"))
        )
        dirtyFixture.workTree.write("f.txt", "dirty\n".encodeToByteArray())
        val dirtyTouched = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(dirtyFixture, dirtySide) }
        }
        assertTrue(dirtyTouched.message!!.contains("f.txt"), dirtyTouched.message)
        assertEquals("dirty\n", dirtyFixture.read("f.txt"))
        assertEquals(dirtyHead, dirtyFixture.headId())
    }

    @Test
    fun unrelatedUnstagedChangesStillRefuseWhenTheMergeDeletesTheirPath() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("gone.txt", "gone\n")),
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("gone.txt", "gone\n")),
            listOf(TestFile.text("f.txt", "theirs\n"))
        )
        fixture.workTree.write("gone.txt", "dirty\n".encodeToByteArray())

        val failure = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(fixture, sideCommit) }
        }
        assertTrue(failure.message!!.contains("gone.txt"), failure.message)
        assertEquals("dirty\n", fixture.read("gone.txt"))
        assertEquals(ourCommit, fixture.headId())
    }

    @Test
    fun untrackedFilesArePreservedButNeverOverwritten() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            listOf(TestFile.text("f.txt", "base\n"), TestFile.text("ours.txt", "ours\n")),
            listOf(TestFile.text("f.txt", "theirs\n"), TestFile.text("new.txt", "new\n"))
        )
        fixture.workTree.write("keep.txt", "keep\n".encodeToByteArray())

        fixture.workTree.write("new.txt", "untracked\n".encodeToByteArray())
        val failure = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(fixture, sideCommit) }
        }
        assertTrue(failure.message!!.contains("untracked"), failure.message)
        assertEquals("untracked\n", fixture.read("new.txt"))

        fixture.workTree.delete("new.txt")
        val result = runUnderTest { merge(fixture, sideCommit) }
        assertEquals(MergeStatus.MERGED, result.status)
        assertEquals("keep\n", fixture.read("keep.txt"))
        assertEquals("theirs\n", fixture.read("f.txt"))
    }

    @Test
    fun ffOnlyRefusesADivergedTargetAndUnrelatedHistoriesAreRejected() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            listOf(TestFile.text("f.txt", "ours\n")),
            listOf(TestFile.text("f.txt", "theirs\n"))
        )

        val failure = assertFailsWith<MergeNotFastForwardException> {
            runUnderTest { merge(fixture, sideCommit, ffOnly = true) }
        }
        assertTrue(failure.message!!.contains("fast-forward"))
        assertEquals(ourCommit, fixture.headId())

        val otherTree = fixture.tree(listOf(TestFile.text("x.txt", "x\n")))
        val unrelated = fixture.commit(otherTree, message = "unrelated root")
        assertFailsWith<UnrelatedHistoriesException> {
            runUnderTest { merge(fixture, unrelated) }
        }
    }

    @Test
    fun resolvedConflictCanBeCommittedAsATwoParentMergeAndClearsMergeState() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )
        runUnderTest { merge(fixture, sideCommit) }

        fixture.workTree.write("f.txt", "a\nRESOLVED\nc\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("f.txt"))
        val commit = runUnderTest {
            CommitService(fixture.repository).commit(
                author = fixture.ident,
                committer = fixture.ident,
                messageBytes = "Merge branch 'side'\n".encodeToByteArray(),
                reflogMessage = "commit (merge): Merge branch 'side'"
            )
        }

        val parsed = fixture.objects.read(commit.id) as Commit
        assertEquals(listOf(ourCommit, sideCommit), parsed.parents)
        assertEquals(commit.id, fixture.headId())
        assertNoConflictsInIndex(fixture)
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertFalse(fixture.repository.gitDir.isFile("MERGE_MSG"))
        assertTrue(
            fixture.gitStore.read("logs/HEAD").decodeToString()
                .contains("commit (merge): Merge branch 'side'")
        )
    }

    @Test
    fun unmergedIndexBlocksEvenAnAlreadyUpToDateMerge() {
        val fixture = fixture()
        val tree = fixture.tree(listOf(TestFile.text("f.txt", "a\n")))
        val commit = fixture.commit(tree, message = "base")
        fixture.initialise(commit, tree)
        val blob = fixture.objects.insert(org.kgit.core.ObjectType.BLOB, "a\n".encodeToByteArray())
        fixture.repository.indexFile.update {
            org.kgit.core.index.DirCache(
                listOf(
                    DirCacheEntry("f.txt", blob, org.kgit.core.objects.FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("f.txt", blob, org.kgit.core.objects.FileMode.REGULAR_FILE, stage = 2),
                    DirCacheEntry("f.txt", blob, org.kgit.core.objects.FileMode.REGULAR_FILE, stage = 3)
                )
            )
        }

        val failure = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(fixture, commit) }
        }
        assertTrue(failure.message!!.contains("unmerged files"), failure.message)
        assertEquals(commit, fixture.headId())
    }

    @Test
    fun abortWithoutMergeHeadFails() {
        val fixture = fixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree, message = "base")
        fixture.initialise(commit, tree)

        val failure = assertFailsWith<IllegalStateException> {
            runUnderTest { service(fixture).abort(fixture.ident) }
        }
        assertTrue(failure.message!!.contains("MERGE_HEAD"))
    }

    @Test
    fun noCommitLeavesMergeStateAndCommitConcludesIt() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "A\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nb\nC\n"))
        )

        val result = runUnderTest { merge(fixture, sideCommit, commit = false) }

        assertEquals(MergeStatus.MERGED, result.status)
        assertFalse(result.committed)
        assertEquals(ourCommit, fixture.headId())
        assertTrue(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertTrue(fixture.repository.gitDir.isFile("MERGE_MODE"))
        assertEquals(0, fixture.gitStore.read("MERGE_MODE").size)
        assertEquals("A\nb\nC\n", fixture.read("f.txt"))

        val commit = runUnderTest {
            CommitService(fixture.repository).commit(
                author = fixture.ident,
                committer = fixture.ident,
                messageBytes = fixture.repository.gitDir.read("MERGE_MSG")
            )
        }
        assertEquals(listOf(ourCommit, sideCommit), commit.parents)
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
    }

    @Test
    fun abortPreservesUnrelatedPostMergeEditsAndStillDiscardsInvolvedEdits() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n"), TestFile.text("keep.txt", "keep\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n"), TestFile.text("keep.txt", "keep\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"), TestFile.text("keep.txt", "keep\n"))
        )
        runUnderTest { merge(fixture, sideCommit) }
        fixture.workTree.write("keep.txt", "edited after merge\n".encodeToByteArray())
        fixture.workTree.write("f.txt", "edited conflict\n".encodeToByteArray())

        runUnderTest { service(fixture).abort(fixture.ident) }

        // Git's merge --abort keeps unstaged edits on unrelated paths and
        // discards edits to paths involved in the merge.
        assertEquals("edited after merge\n", fixture.read("keep.txt"))
        assertEquals("a\nOURS\nc\n", fixture.read("f.txt"))
        assertEquals(ourCommit, fixture.headId())
        assertEquals(
            listOf(
                org.kgit.core.worktree.StatusEntry("keep.txt", ' ', 'M')
            ),
            StatusService(fixture.repository).compute(UntrackedFilesMode.NO).changed
        )
        assertTrue(fixture.repository.indexFile.read().entries.none { it.stage != 0 })
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
    }

    @Test
    fun abortDiscardsStagedUnrelatedChangesLikeGitResetMerge() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n"), TestFile.text("keep.txt", "keep\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n"), TestFile.text("keep.txt", "keep\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"), TestFile.text("keep.txt", "keep\n"))
        )
        runUnderTest { merge(fixture, sideCommit) }
        fixture.workTree.write("keep.txt", "staged edit\n".encodeToByteArray())
        IndexOperations(fixture.repository).add(listOf("keep.txt"))

        runUnderTest { service(fixture).abort(fixture.ident) }

        // reset --merge compares the target with the index, so a staged change
        // is restored rather than preserved.
        assertEquals("keep\n", fixture.read("keep.txt"))
        assertEquals(
            fixture.objects.insert(
                org.kgit.core.ObjectType.BLOB,
                "keep\n".encodeToByteArray()
            ),
            fixture.indexEntry("keep.txt")!!.objectId
        )
        assertTrue(
            StatusService(fixture.repository).compute(UntrackedFilesMode.NO).changed.isEmpty()
        )
    }

    @Test
    fun abortRefusesToDiscardUntrackedFilesInAnInvolvedDirectory() {
        val fixture = fixture()
        val (_, _, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )
        runUnderTest { merge(fixture, sideCommit) }
        fixture.workTree.delete("f.txt")
        fixture.workTree.mkdirs("f.txt")
        fixture.workTree.write("f.txt/untracked.txt", "keep\n".encodeToByteArray())

        val failure = assertFailsWith<IllegalStateException> {
            runUnderTest { service(fixture).abort(fixture.ident) }
        }
        assertTrue(failure.message!!.contains("untracked files"), failure.message)
        assertEquals("keep\n", fixture.read("f.txt/untracked.txt"))
        assertTrue(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertTrue(fixture.repository.indexFile.read().entries.any { it.stage != 0 })
    }

    @Test
    fun multipleMergeBasesAreRejectedBeforeAnyStateChanges() {
        val fixture = fixture()
        val rootTree = fixture.tree(listOf(TestFile.text("base.txt", "base\n")))
        val root = fixture.commit(rootTree, message = "root")
        val leftTree = fixture.tree(
            listOf(TestFile.text("base.txt", "base\n"), TestFile.text("left.txt", "left\n"))
        )
        val left = fixture.commit(leftTree, listOf(root), "left")
        val rightTree = fixture.tree(
            listOf(TestFile.text("base.txt", "base\n"), TestFile.text("right.txt", "right\n"))
        )
        val right = fixture.commit(rightTree, listOf(root), "right")
        val firstMergeTree = fixture.tree(
            listOf(
                TestFile.text("base.txt", "base\n"),
                TestFile.text("left.txt", "left\n"),
                TestFile.text("right.txt", "right\n")
            )
        )
        val firstMerge = fixture.commit(firstMergeTree, listOf(left, right), "first merge")
        val secondMerge = fixture.commit(firstMergeTree, listOf(right, left), "second merge")
        fixture.initialise(secondMerge, firstMergeTree)
        fixture.setBranch("side", firstMerge)
        assertEquals(
            2,
            MergeBase.findBest(fixture.repository, secondMerge, firstMerge).size
        )

        val failure = assertFailsWith<MergeRefusedException> {
            runUnderTest { merge(fixture, firstMerge) }
        }

        assertTrue(
            failure.message!!.contains("recursive merge bases are not supported"),
            failure.message
        )
        assertEquals(secondMerge, fixture.headId())
        assertEquals("base\n", fixture.read("base.txt"))
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertEquals(
            secondMerge,
            ObjectId.fromString(fixture.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
        assertTrue(fixture.repository.indexFile.read().entries.none { it.stage != 0 })
    }

    @Test
    fun anExistingIndexLockMakesAConflictedMergeFailWithoutWritingMergeState() {
        val fixture = fixture()
        val (_, ourCommit, sideCommit) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "a\nb\nc\n")),
            listOf(TestFile.text("f.txt", "a\nOURS\nc\n")),
            listOf(TestFile.text("f.txt", "a\nTHEIRS\nc\n"))
        )
        val indexBefore = fixture.repository.indexFile.read()
        assertTrue(fixture.gitStore.createNew("index.lock", ByteArray(0)))

        try {
            assertFailsWith<org.kgit.core.index.IndexLockException> {
                runUnderTest { merge(fixture, sideCommit) }
            }
            assertEquals("a\nOURS\nc\n", fixture.read("f.txt"))
            assertEquals(ourCommit, fixture.headId())
            assertEquals(indexBefore, fixture.repository.indexFile.read())
            assertFalse(fixture.gitStore.isFile("MERGE_HEAD"))
            assertFalse(fixture.gitStore.isFile("MERGE_MSG"))
            assertEquals(
                ourCommit,
                ObjectId.fromString(
                    fixture.gitStore.read("ORIG_HEAD").decodeToString().trim()
                )
            )
        } finally {
            fixture.gitStore.delete("index.lock")
        }
    }

    @Test
    fun collidingRawTargetPathsAbortTheMergeBeforeAnyStateChanges() {
        val fixture = fixture()
        val (baseCommit, ourCommit, _) = diverged(
            fixture,
            listOf(TestFile.text("f.txt", "base\n")),
            listOf(TestFile.text("f.txt", "ours\n")),
            listOf(TestFile.text("f.txt", "theirs\n"))
        )
        val first = byteArrayOf('f'.code.toByte(), 0x80.toByte())
        val second = byteArrayOf('f'.code.toByte(), 0x81.toByte())
        val theirTree = org.kgit.core.objects.Tree(
            listOf(
                org.kgit.core.objects.TreeEntry(
                    org.kgit.core.objects.FileMode.REGULAR_FILE,
                    first,
                    fixture.objects.insert(
                        org.kgit.core.ObjectType.BLOB,
                        "one\n".encodeToByteArray()
                    )
                ),
                org.kgit.core.objects.TreeEntry(
                    org.kgit.core.objects.FileMode.REGULAR_FILE,
                    second,
                    fixture.objects.insert(
                        org.kgit.core.ObjectType.BLOB,
                        "two\n".encodeToByteArray()
                    )
                )
            )
        )
        val theirCommit = fixture.commit(
            fixture.objects.insert(theirTree),
            listOf(baseCommit),
            "colliding names"
        )
        fixture.setBranch("side", theirCommit)

        assertFailsWith<org.kgit.core.worktree.UnrepresentablePathException> {
            runUnderTest { merge(fixture, theirCommit) }
        }
        assertEquals(ourCommit, fixture.headId())
        assertEquals("ours\n", fixture.read("f.txt"))
        assertFalse(fixture.repository.gitDir.isFile("MERGE_HEAD"))
        assertEquals(
            ourCommit,
            ObjectId.fromString(fixture.gitStore.read("ORIG_HEAD").decodeToString().trim())
        )
    }
}
