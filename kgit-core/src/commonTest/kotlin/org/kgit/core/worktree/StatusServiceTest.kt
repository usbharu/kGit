package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.fs.MemoryFileStore.SpecialFileType
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.repo.CommitService
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class StatusServiceTest {
    private class Fixture(ignoreCase: Boolean = false) {
        val gitStore = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(
            gitStore,
            workTree,
            ignoreCase = if (ignoreCase) true else null
        )
        val author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 0)
        val committer = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 0)

        fun stage(pathspecs: List<String> = listOf(".")) {
            IndexOperations(repository).add(pathspecs)
        }

        fun commit(message: String = "baseline"): org.kgit.core.repo.CommitResult {
            stage()
            return CommitService(repository).commit(
                author,
                committer,
                "$message\n".encodeToByteArray(),
                allowEmpty = false,
                reflogMessage = "commit: $message"
            )
        }

        fun status(
            mode: UntrackedFilesMode = UntrackedFilesMode.NORMAL,
            pathspecs: List<Pathspec> = emptyList()
        ): Status = runUnderTest { StatusService(repository).compute(mode, pathspecs) }
    }

    @Test
    fun stagedAddModifyDeleteModeAndTypeChanges() {
        val fixture = Fixture()
        fixture.workTree.write("modified.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("deleted.txt", "gone\n".encodeToByteArray())
        fixture.workTree.write("mode.sh", "#!/bin/sh\n".encodeToByteArray())
        fixture.workTree.writeSymbolicLink("link.txt", "modified.txt")
        fixture.commit()

        fixture.workTree.write("added.txt", "added\n".encodeToByteArray())
        fixture.workTree.write("modified.txt", "two\n".encodeToByteArray())
        fixture.workTree.delete("deleted.txt")
        fixture.workTree.setExecutable("mode.sh", true)
        fixture.workTree.delete("link.txt")
        fixture.workTree.write("link.txt", "now a regular file\n".encodeToByteArray())
        fixture.stage()

        val status = fixture.status(UntrackedFilesMode.NO)
        val codes = status.changed.associate { it.path to "${it.indexStatus}${it.workTreeStatus}" }
        assertEquals("A ", codes["added.txt"])
        assertEquals("M ", codes["modified.txt"])
        assertEquals("D ", codes["deleted.txt"])
        assertEquals("M ", codes["mode.sh"])
        assertEquals("T ", codes["link.txt"])
    }

    @Test
    fun unstagedChangesHashContentAndDetectModeAndTypeChanges() {
        val fixture = Fixture()
        fixture.workTree.write("modified.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("deleted.txt", "gone\n".encodeToByteArray())
        fixture.workTree.write("mode.sh", "#!/bin/sh\n".encodeToByteArray())
        fixture.workTree.writeSymbolicLink("link.txt", "modified.txt")
        fixture.workTree.write("same-size.txt", "abcd\n".encodeToByteArray())
        fixture.commit()
        val originalTime = fixture.workTree.lastModified("same-size.txt")

        fixture.workTree.write("modified.txt", "two\n".encodeToByteArray())
        fixture.workTree.delete("deleted.txt")
        fixture.workTree.setExecutable("mode.sh", true)
        fixture.workTree.delete("link.txt")
        fixture.workTree.write("link.txt", "regular\n".encodeToByteArray())
        fixture.workTree.write("same-size.txt", "wxyz\n".encodeToByteArray())
        fixture.workTree.setLastModified("same-size.txt", originalTime)

        val status = fixture.status(UntrackedFilesMode.NO)
        val codes = status.changed.associate { it.path to "${it.indexStatus}${it.workTreeStatus}" }
        assertEquals(" M", codes["modified.txt"])
        assertEquals(" D", codes["deleted.txt"])
        assertEquals(" M", codes["mode.sh"])
        assertEquals(" T", codes["link.txt"])
        assertEquals(" M", codes["same-size.txt"])
    }

    @Test
    fun untrackedDirectoriesCollapseUnlessATrackedPathLivesBelow() {
        val fixture = Fixture()
        fixture.workTree.write(".gitignore", "*.log\n".encodeToByteArray())
        fixture.workTree.write("mixed/tracked2", "tracked\n".encodeToByteArray())
        fixture.commit()

        fixture.workTree.write("mixed/u", "u\n".encodeToByteArray())
        fixture.workTree.write("mixed/sub/z", "z\n".encodeToByteArray())
        fixture.workTree.write("untracked/a", "a\n".encodeToByteArray())
        fixture.workTree.write("untracked/sub/b", "b\n".encodeToByteArray())
        fixture.workTree.write("mixed/i.log", "ignored\n".encodeToByteArray())
        fixture.workTree.write("untracked/i.log", "ignored\n".encodeToByteArray())

        val normal = fixture.status(UntrackedFilesMode.NORMAL)
        assertEquals(
            listOf("mixed/sub/", "mixed/u", "untracked/"),
            normal.untracked.map { it.path }
        )
        assertEquals(emptyList(), normal.changed)

        val all = fixture.status(UntrackedFilesMode.ALL)
        assertEquals(
            listOf("mixed/sub/z", "mixed/u", "untracked/a", "untracked/sub/b"),
            all.untracked.map { it.path }
        )

        assertEquals(emptyList(), fixture.status(UntrackedFilesMode.NO).untracked)
    }

    @Test
    fun unbornHeadStillReportsStagedAdds() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.stage()
        val status = fixture.status()
        assertTrue(!status.branch.hasCommits)
        assertEquals("main", status.branch.name)
        assertEquals(listOf("A "), status.changed.map { "${it.indexStatus}${it.workTreeStatus}" })
        assertEquals("a.txt", status.changed.single().path)
    }

    @Test
    fun skipWorktreeAndAssumeUnchangedPathsAreNotReportedAsUnstaged() {
        val fixture = Fixture()
        fixture.workTree.write("skip.txt", "one\n".encodeToByteArray())
        fixture.workTree.write("assume.txt", "one\n".encodeToByteArray())
        fixture.commit()

        fixture.workTree.write("skip.txt", "changed\n".encodeToByteArray())
        fixture.workTree.write("assume.txt", "changed\n".encodeToByteArray())
        fixture.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    when (entry.path) {
                        "skip.txt" -> copyEntry(entry, skipWorktree = true)
                        "assume.txt" -> copyEntry(entry, assumeValid = true)
                        else -> entry
                    }
                },
                version = 3
            )
        }

        assertEquals(emptyList(), fixture.status(UntrackedFilesMode.NO).changed)
    }

    @Test
    fun skipWorktreeHidesUnstagedEditsButNotStagedChangesOrTrackedState() {
        val fixture = Fixture()
        fixture.workTree.write("skip.txt", "one\n".encodeToByteArray())
        fixture.commit()

        fixture.workTree.write("skip.txt", "staged\n".encodeToByteArray())
        fixture.stage()
        fixture.workTree.write("skip.txt", "unstaged\n".encodeToByteArray())
        fixture.repository.indexFile.update { index ->
            DirCache(
                index.entries.map { entry ->
                    if (entry.path == "skip.txt") {
                        copyEntry(entry, skipWorktree = true)
                    } else {
                        entry
                    }
                },
                version = 3
            )
        }

        val status = fixture.status(UntrackedFilesMode.NORMAL)

        assertEquals(
            "M ",
            status.changed.single().let { "${it.indexStatus}${it.workTreeStatus}" }
        )
        assertEquals("skip.txt", status.changed.single().path)
        assertEquals(emptyList(), status.unstaged)
        assertEquals(emptyList(), status.untracked)
    }

    @Test
    fun nonRegularEntriesAreInvisibleWhenUntrackedAndModifiedWhenTracked() {
        val fixture = Fixture()
        fixture.workTree.write("f", "one\n".encodeToByteArray())
        fixture.commit()

        fixture.workTree.writeSpecialFile("pipe", SpecialFileType.FIFO)
        val untracked = fixture.status()
        assertEquals(emptyList(), untracked.changed)
        assertEquals(emptyList(), untracked.untracked)

        fixture.workTree.writeSpecialFile("f", SpecialFileType.FIFO)
        val tracked = fixture.status(UntrackedFilesMode.NO)
        assertEquals(
            " M f",
            tracked.changed.single().let { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )
    }

    @Test
    fun rawSymbolicLinkTargetsAreStagedAndComparedByTheirExactBytes() {
        val fixture = Fixture()
        val raw = byteArrayOf(0xFF.toByte())
        fixture.workTree.writeSymbolicLinkBytes("link", raw)
        fixture.commit()

        val entry = fixture.repository.indexFile.read().getEntry("link")!!
        assertEquals(FileMode.SYMLINK, entry.mode)
        assertEquals(GitObjectCodec.hashObject(ObjectType.BLOB, raw), entry.objectId)
        assertEquals(emptyList(), fixture.status(UntrackedFilesMode.NO).changed)

        fixture.workTree.writeSymbolicLinkBytes("link", byteArrayOf(0xFE.toByte()))
        val status = fixture.status(UntrackedFilesMode.NO)
        assertEquals(
            " M link",
            status.changed.single().let { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )
    }

    private fun copyEntry(
        entry: DirCacheEntry,
        assumeValid: Boolean = entry.assumeValid,
        skipWorktree: Boolean = entry.skipWorktree
    ): DirCacheEntry = DirCacheEntry(
        pathBytes = entry.pathBytes,
        objectId = entry.objectId,
        mode = entry.mode,
        stage = entry.stage,
        ctimeSeconds = entry.ctimeSeconds,
        ctimeNanos = entry.ctimeNanos,
        mtimeSeconds = entry.mtimeSeconds,
        mtimeNanos = entry.mtimeNanos,
        dev = entry.dev,
        ino = entry.ino,
        uid = entry.uid,
        gid = entry.gid,
        size = entry.size,
        assumeValid = assumeValid,
        skipWorktree = skipWorktree,
        intentToAdd = entry.intentToAdd
    )

    @Test
    fun trackedFileReplacedByDirectoryIsDeletedAndItsContentsAreHiddenInNormalMode() {
        val fixture = Fixture()
        fixture.workTree.write("f", "file\n".encodeToByteArray())
        fixture.commit()

        fixture.workTree.delete("f")
        fixture.workTree.write("f/inner", "x\n".encodeToByteArray())

        val normal = fixture.status(UntrackedFilesMode.NORMAL)
        assertEquals(" D", normal.changed.single().let { "${it.indexStatus}${it.workTreeStatus}" })
        assertEquals("f", normal.changed.single().path)
        assertEquals(emptyList(), normal.untracked.map { it.path })

        val all = fixture.status(UntrackedFilesMode.ALL)
        assertEquals(listOf("f/inner"), all.untracked.map { it.path })
    }

    @Test
    fun unmergedPathsAreReportedOnceAndNeverAsUntracked() {
        val fixture = Fixture()
        fixture.workTree.write("conflict.txt", "worktree\n".encodeToByteArray())
        val blob = fixture.repository.objectDatabase.insert(
            ObjectType.BLOB,
            "base\n".encodeToByteArray()
        )
        fixture.repository.indexFile.update {
            DirCache(
                listOf(
                    DirCacheEntry("conflict.txt", blob, FileMode.REGULAR_FILE, stage = 1),
                    DirCacheEntry("conflict.txt", blob, FileMode.REGULAR_FILE, stage = 2),
                    DirCacheEntry("conflict.txt", blob, FileMode.REGULAR_FILE, stage = 3)
                )
            )
        }
        val status = fixture.status()
        assertEquals(
            listOf("UU conflict.txt"),
            status.changed.map { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )
        assertEquals(emptyList(), status.untracked)
    }

    @Test
    fun intentToAddIsUnstagedButCountsAsTrackedForUntrackedDetection() {
        val fixture = Fixture()
        fixture.workTree.write("intent.txt", "intent\n".encodeToByteArray())
        val blob = fixture.repository.objectDatabase.insert(
            ObjectType.BLOB,
            "intent\n".encodeToByteArray()
        )
        fixture.repository.indexFile.update {
            DirCache(
                entries = listOf(
                    DirCacheEntry(
                        "intent.txt", blob, FileMode.REGULAR_FILE,
                        intentToAdd = true
                    )
                ),
                version = 3
            )
        }
        val status = fixture.status()
        assertEquals(
            listOf(" A intent.txt"),
            status.changed.map { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )
        assertEquals(emptyList(), status.untracked)
    }

    @Test
    fun ignoredDirectoriesWithNoUntrackedFilesDoNotAppear() {
        val fixture = Fixture()
        fixture.workTree.write(".gitignore", "build/\n".encodeToByteArray())
        fixture.commit()
        fixture.workTree.write("build/out.bin", "x\n".encodeToByteArray())
        val status = fixture.status()
        assertEquals(emptyList(), status.changed)
        assertEquals(emptyList(), status.untracked)
    }

    @Test
    fun ignoreCaseTreatsCaseOnlyRenameAsCleanAndReportsTheIndexSpelling() {
        val fixture = Fixture(ignoreCase = true)
        fixture.workTree.write("File.txt", "one\n".encodeToByteArray())
        fixture.commit()
        fixture.workTree.move("File.txt", "file.txt")

        // Git compares the worktree spelling with the index spelling and sees
        // the same content, so a case-only rename produces no status at all.
        val clean = fixture.status()
        assertEquals(emptyList(), clean.changed)
        assertEquals(emptyList(), clean.untracked)

        fixture.workTree.write("file.txt", "two\n".encodeToByteArray())
        val modified = fixture.status()
        assertEquals(
            listOf(" M File.txt"),
            modified.changed.map { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )
        assertEquals(emptyList(), modified.untracked)
    }

    @Test
    fun stagedCaseOnlyRenameReportsTheOriginalPath() {
        val fixture = Fixture(ignoreCase = true)
        fixture.workTree.write("File.txt", "one\n".encodeToByteArray())
        fixture.commit()
        // Simulate `git mv File.txt file.txt`: only the index spelling changes.
        fixture.repository.indexFile.update { index ->
            val entry = index.getEntry("File.txt")!!
            DirCache(
                listOf(
                    DirCacheEntry(
                        path = "file.txt",
                        objectId = entry.objectId,
                        mode = entry.mode
                    )
                )
            )
        }

        val status = fixture.status(UntrackedFilesMode.NO)
        val entry = status.changed.single()
        assertEquals("R ", entry.code)
        assertEquals("file.txt", entry.path)
        assertEquals("File.txt", entry.oldPath)
        assertEquals(entry.headId, entry.indexId)
        assertEquals(emptyList(), status.untracked)
    }

    @Test
    fun pathspecSelectsOnlyItsOwnSideOfAStagedCaseRename() {
        val fixture = Fixture(ignoreCase = true)
        fixture.workTree.write("File.txt", "one\n".encodeToByteArray())
        fixture.commit()
        fixture.repository.indexFile.update { index ->
            val entry = index.getEntry("File.txt")!!
            DirCache(
                listOf(
                    DirCacheEntry(
                        path = "file.txt",
                        objectId = entry.objectId,
                        mode = entry.mode
                    )
                )
            )
        }

        val oldOnly = fixture.status(
            UntrackedFilesMode.NO,
            listOf(Pathspec.compile("File.txt"))
        )
        assertEquals(
            listOf("D  File.txt"),
            oldOnly.changed.map { "${it.code} ${it.path}" }
        )
        assertEquals(null, oldOnly.changed.single().oldPath)

        val newOnly = fixture.status(
            UntrackedFilesMode.NO,
            listOf(Pathspec.compile("file.txt"))
        )
        assertEquals(
            listOf("A  file.txt"),
            newOnly.changed.map { "${it.code} ${it.path}" }
        )
        assertEquals(null, newOnly.changed.single().oldPath)
    }

    @Test
    fun untrackedPathspecDescendsOnlyWhenItNamesAPathBelowTheDirectory() {
        val fixture = Fixture()
        fixture.workTree.write("u/a", "a\n".encodeToByteArray())
        fixture.workTree.write("u/sub/b", "b\n".encodeToByteArray())
        fixture.workTree.write("top", "t\n".encodeToByteArray())

        assertEquals(
            listOf("u/"),
            fixture.status(
                UntrackedFilesMode.NORMAL,
                listOf(Pathspec.compile("u"))
            ).untracked.map { it.path }
        )
        assertEquals(
            listOf("u/a"),
            fixture.status(
                UntrackedFilesMode.NORMAL,
                listOf(Pathspec.compile("u/a"))
            ).untracked.map { it.path }
        )
        assertEquals(
            emptyList(),
            fixture.status(
                UntrackedFilesMode.NORMAL,
                listOf(Pathspec.compile("nope"))
            ).untracked
        )
    }

    @Test
    fun embeddedRepositoriesAreReportedAsOneUntrackedDirectory() {
        val fixture = Fixture()
        fixture.workTree.write("sub/.git/config", "[core]\n".encodeToByteArray())
        fixture.workTree.write("sub/new", "new\n".encodeToByteArray())
        fixture.workTree.write("top", "top\n".encodeToByteArray())

        for (mode in listOf(UntrackedFilesMode.NORMAL, UntrackedFilesMode.ALL)) {
            assertEquals(
                listOf("sub/", "top"),
                fixture.status(mode).untracked.map { it.path },
                "mode $mode"
            )
        }
    }

    @Test
    fun withoutIgnoreCaseCaseOnlyRenameIsADeletionAndAnUntrackedFile() {
        val fixture = Fixture()
        fixture.workTree.write("File.txt", "one\n".encodeToByteArray())
        fixture.commit()
        fixture.workTree.move("File.txt", "file.txt")

        val status = fixture.status()
        assertEquals(
            listOf(" D File.txt"),
            status.changed.map { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )
        assertEquals(listOf("file.txt"), status.untracked.map { it.path })
    }

    @Test
    fun untrackedAllDoesNotDescendIntoGitlinkDirectories() {
        val fixture = Fixture()
        val gitlink = DirCacheEntry(
            path = "sub",
            objectId = ObjectId(ByteArray(20) { 7 }),
            mode = FileMode.GITLINK
        )
        fixture.repository.indexFile.update { DirCache(listOf(gitlink)) }
        fixture.workTree.mkdirs("sub")
        fixture.workTree.write("sub/s", "submodule file\n".encodeToByteArray())
        fixture.workTree.write("dir/tracked-parent", "tracked\n".encodeToByteArray())
        fixture.workTree.write("top.txt", "top\n".encodeToByteArray())
        fixture.repository.indexFile.update {
            DirCache(
                listOf(
                    gitlink,
                    DirCacheEntry(
                        path = "dir/tracked-parent",
                        objectId = fixture.repository.objectDatabase.insert(
                            ObjectType.BLOB,
                            "tracked\n".encodeToByteArray()
                        ),
                        mode = FileMode.REGULAR_FILE
                    )
                )
            )
        }

        // The submodule's contents belong to another repository and are never
        // untracked files of the superproject, even with -uall.
        val all = fixture.status(UntrackedFilesMode.ALL)
        assertEquals(listOf("top.txt"), all.untracked.map { it.path })
        assertEquals(
            listOf("A  dir/tracked-parent", "A  sub"),
            all.changed.map { "${it.indexStatus}${it.workTreeStatus} ${it.path}" }
        )

        val normal = fixture.status(UntrackedFilesMode.NORMAL)
        assertEquals(listOf("top.txt"), normal.untracked.map { it.path })
    }
}
