package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class WorkingTreeTest {
    private class Fixture {
        val workTree = MemoryFileStore()
        val ignore = IgnoreRules(MemoryFileStore(), workTree)
        val tree = WorkingTree(workTree, ignore)

        init {
            workTree.write(".gitignore", "*.log\nignored-dir/\n".encodeToByteArray())
            workTree.write("src/main.kt", "fun main() {}\n".encodeToByteArray())
            workTree.write("bin/run", "#!/bin/sh\n".encodeToByteArray(), executable = true)
            workTree.write("ignored.log", "ignored\n".encodeToByteArray())
            workTree.write("ignored-dir/file.txt", "ignored\n".encodeToByteArray())
            workTree.write("nested/.gitignore", "*.tmp\n".encodeToByteArray())
            workTree.write("nested/keep.txt", "keep\n".encodeToByteArray())
            workTree.write("nested/drop.tmp", "drop\n".encodeToByteArray())
            workTree.write(".git/HEAD", "ref: refs/heads/main\n".encodeToByteArray())
            workTree.write(".git/hooks/pre-commit", "hook\n".encodeToByteArray())
            workTree.writeSymbolicLink("link.txt", "src/main.kt")
            workTree.mkdirs("empty")
        }
    }

    @Test
    fun walkSkipsGitIgnoredAndEmptyDirectoriesAndReportsModes() {
        val f = Fixture()
        val files = runUnderTest { f.tree.walk() }.associateBy { it.path }

        assertEquals(
            listOf(".gitignore", "bin/run", "link.txt", "nested/.gitignore", "nested/keep.txt", "src/main.kt"),
            files.keys.sorted()
        )
        assertEquals(FileMode.EXECUTABLE_FILE, files.getValue("bin/run").mode)
        assertEquals(FileMode.REGULAR_FILE, files.getValue("src/main.kt").mode)
        assertEquals(FileMode.SYMLINK, files.getValue("link.txt").mode)
        assertEquals("src/main.kt".encodeToByteArray().size.toLong(), files.getValue("link.txt").size)
        assertTrue(files.keys.none { it.startsWith(".git/") })
        assertFalse(".git" in files)
        assertFalse("empty" in files)
        assertFalse("ignored.log" in files)
        assertFalse("ignored-dir/file.txt" in files)
        assertFalse("nested/drop.tmp" in files)
    }

    @Test
    fun walkIgnoresFifosSocketsAndDeviceNodes() {
        val f = Fixture()
        f.workTree.writeSpecialFile("pipe", MemoryFileStore.SpecialFileType.FIFO)
        f.workTree.writeSpecialFile("nested/socket", MemoryFileStore.SpecialFileType.SOCKET)
        f.workTree.writeSpecialFile("device", MemoryFileStore.SpecialFileType.DEVICE)

        val paths = runUnderTest { f.tree.walk() }.map { it.path }
        assertFalse("pipe" in paths)
        assertFalse("nested/socket" in paths)
        assertFalse("device" in paths)
        assertEquals(emptyList(), runUnderTest { f.tree.walk(listOf("pipe")) })
        assertEquals(emptyList(), runUnderTest { f.tree.walk(listOf("nested/socket")) })
    }

    @Test
    fun rawSymbolicLinkTargetsSurviveReadContentAndUpToDateChecks() {
        val f = Fixture()
        val target = byteArrayOf(0xFF.toByte())
        f.workTree.writeSymbolicLinkBytes("raw-link", target)

        val file = runUnderTest { f.tree.walk(listOf("raw-link")) }.single()
        assertEquals(FileMode.SYMLINK, file.mode)
        assertEquals(1L, file.size)
        assertContentEquals(target, runUnderTest { f.tree.readContent(file) })

        val entry = DirCacheEntry(
            path = "raw-link",
            objectId = GitObjectCodec.hashObject(ObjectType.BLOB, target),
            mode = FileMode.SYMLINK
        ).withStat(file.lastModifiedMillis, file.size)
        assertTrue(runUnderTest { f.tree.isUpToDate(entry) })
        f.workTree.writeSymbolicLinkBytes("raw-link", byteArrayOf(0xFE.toByte()))
        assertFalse(runUnderTest { f.tree.isUpToDate(entry) })
    }

    @Test
    fun isUpToDateAndContentEqualsApplyGitAttributesCleanConversion() {
        val f = Fixture()
        f.workTree.write(".gitattributes", "*.txt text eol=crlf\n".encodeToByteArray())
        f.workTree.write("crlf.txt", "line1\r\nline2\r\n".encodeToByteArray())
        val lfId = GitObjectCodec.hashObject(
            ObjectType.BLOB,
            "line1\nline2\n".encodeToByteArray()
        )
        val entry = DirCacheEntry(
            path = "crlf.txt",
            objectId = lfId,
            mode = FileMode.REGULAR_FILE
        ).withStat(f.workTree.lastModified("crlf.txt"), 12)

        assertTrue(runUnderTest { f.tree.isUpToDate(entry) })
        assertEquals(true, runUnderTest { f.tree.contentEquals(entry) })

        f.workTree.write("crlf.txt", "line1\r\nchanged\r\n".encodeToByteArray())
        assertFalse(runUnderTest { f.tree.isUpToDate(entry) })
        assertFalse(runUnderTest { f.tree.contentEquals(entry) })
    }

    @Test
    fun isUpToDateHonorsCoreFilemodeFromRepositoryConfig() {
        val f = Fixture()
        f.workTree.write(
            ".git/config",
            "[core]\n\tfilemode = false\n".encodeToByteArray()
        )
        val entry = DirCacheEntry(
            path = "src/main.kt",
            objectId = GitObjectCodec.hashObject(
                ObjectType.BLOB,
                "fun main() {}\n".encodeToByteArray()
            ),
            mode = FileMode.EXECUTABLE_FILE
        )

        assertTrue(runUnderTest { f.tree.isUpToDate(entry) })
    }

    @Test
    fun pathspecsSelectFilesAndDirectoryPrefixes() {
        val f = Fixture()
        assertEquals(listOf("src/main.kt"), runUnderTest { f.tree.walk(listOf("src")) }.map { it.path })
        assertEquals(listOf("bin/run"), runUnderTest { f.tree.walk(listOf("bin/run")) }.map { it.path })
        assertEquals(emptyList(), runUnderTest { f.tree.walk(listOf("missing")) })
        assertEquals(
            listOf("nested/.gitignore", "nested/keep.txt"),
            runUnderTest { f.tree.walk(listOf("nested")) }.map { it.path }
        )
        assertEquals(runUnderTest { f.tree.walk() }, runUnderTest { f.tree.walk(listOf(".")) })
        assertEquals(emptyList(), runUnderTest { f.tree.walk(listOf("empty")) })
    }

    @Test
    fun invalidPathspecsAreRejected() {
        val f = Fixture()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.tree.walk(listOf("../outside")) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { f.tree.walk(listOf("/absolute")) }
        }
    }

    @Test
    fun includeIgnoredIsUsedByForce() {
        val f = Fixture()
        val files = runUnderTest { f.tree.walk(includeIgnored = true) }.map { it.path }
        assertTrue("ignored.log" in files)
        assertTrue("ignored-dir/file.txt" in files)
        assertTrue("nested/drop.tmp" in files)
        assertTrue(files.none { it.startsWith(".git/") })
    }

    @Test
    fun readContentReturnsBlobBytesOrLinkTarget() {
        val f = Fixture()
        val files = runUnderTest { f.tree.walk() }.associateBy { it.path }
        assertContentEquals(
            "fun main() {}\n".encodeToByteArray(),
            runUnderTest { f.tree.readContent(files.getValue("src/main.kt")) }
        )
        assertContentEquals(
            "src/main.kt".encodeToByteArray(),
            runUnderTest { f.tree.readContent(files.getValue("link.txt")) }
        )
        assertTrue(runUnderTest { f.tree.exists(files.getValue("link.txt")) })
    }

    @Test
    fun isUpToDateHashesContentRatherThanTrustingMtime() {
        val f = Fixture()
        val file = runUnderTest { f.tree.walk(listOf("src/main.kt")) }.single()
        val content = runUnderTest { f.tree.readContent(file) }
        val objectId = GitObjectCodec.hashObject(ObjectType.BLOB, content)
        val entry = DirCacheEntry(
            path = "src/main.kt",
            objectId = objectId,
            mode = FileMode.REGULAR_FILE
        ).withStat(file.lastModifiedMillis, file.size)
        assertTrue(runUnderTest { f.tree.isUpToDate(entry) })

        // Same length, same in-memory mtime; only a content hash can notice.
        val changed = "fun nope() {}\n".encodeToByteArray()
        assertEquals(content.size, changed.size)
        f.workTree.write("src/main.kt", changed)
        f.workTree.setLastModified("src/main.kt", file.lastModifiedMillis)
        assertFalse(runUnderTest { f.tree.isUpToDate(entry) })
        assertFalse(runUnderTest { f.tree.contentEquals(entry) })

        f.workTree.write("src/main.kt", content)
        assertTrue(runUnderTest { f.tree.isUpToDate(entry) })
        assertTrue(runUnderTest { f.tree.contentEquals(entry) })
    }

    @Test
    fun isUpToDateDetectsModeTypeAndTargetChanges() {
        val f = Fixture()
        val run = runUnderTest { f.tree.walk(listOf("bin/run")) }.single()
        val runId = GitObjectCodec.hashObject(ObjectType.BLOB, runUnderTest { f.tree.readContent(run) })
        val executable = DirCacheEntry("bin/run", runId, FileMode.EXECUTABLE_FILE)
            .withStat(run.lastModifiedMillis, run.size)
        assertTrue(runUnderTest { f.tree.isUpToDate(executable) })
        assertFalse(
            runUnderTest { f.tree.isUpToDate(executable.withMode(FileMode.REGULAR_FILE)) }
        )

        val link = runUnderTest { f.tree.walk(listOf("link.txt")) }.single()
        val linkId = GitObjectCodec.hashObject(
            ObjectType.BLOB,
            runUnderTest { f.tree.readContent(link) }
        )
        val linkEntry = DirCacheEntry("link.txt", linkId, FileMode.SYMLINK)
            .withStat(link.lastModifiedMillis, link.size)
        assertTrue(runUnderTest { f.tree.isUpToDate(linkEntry) })
        f.workTree.writeSymbolicLink("link.txt", "bin/run")
        assertFalse(runUnderTest { f.tree.isUpToDate(linkEntry) })

        f.workTree.delete("bin/run")
        assertFalse(runUnderTest { f.tree.isUpToDate(executable) })
    }
}
