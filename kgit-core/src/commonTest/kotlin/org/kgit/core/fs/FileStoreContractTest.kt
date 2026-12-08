package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.testing.runUnderTest

/**
 * Behavioral contract shared by every [FileStore] implementation. Subclasses
 * supply a fresh store for each test.
 */
abstract class FileStoreContractTest {
    abstract fun newStore(): FileStore

    /** Platforms that cannot create symbolic links skip the link-specific tests. */
    open fun supportsSymbolicLinks(): Boolean = true

    /** Platforms without a POSIX executable bit skip executable-flag assertions. */
    open fun supportsExecutableBit(): Boolean = true

    @Test
    fun rootExistsAndIsADirectory() {
        val store = newStore()
        assertTrue(runUnderTest { store.exists("") })
        assertTrue(runUnderTest { store.exists(".") })
        assertTrue(runUnderTest { store.isDirectory("") })
        assertFalse(runUnderTest { store.isFile("") })
    }

    @Test
    fun writesReadsAndListsFiles() {
        val store = newStore()
        runUnderTest { store.write("dir/file.txt", "hello\n".encodeToByteArray()) }
        runUnderTest { store.write("other.bin", byteArrayOf(0, 1, 2, -1)) }

        assertTrue(runUnderTest { store.exists("dir") })
        assertTrue(runUnderTest { store.isDirectory("dir") })
        assertTrue(runUnderTest { store.isFile("dir/file.txt") })
        assertFalse(runUnderTest { store.isDirectory("dir/file.txt") })
        assertContentEquals("hello\n".encodeToByteArray(), runUnderTest { store.read("dir/file.txt") })
        assertEquals(6L, runUnderTest { store.size("dir/file.txt") })
        assertEquals(4L, runUnderTest { store.size("other.bin") })

        val rootEntries = runUnderTest { store.list("") }
        assertEquals(listOf("dir", "other.bin"), rootEntries.map { it.name })
        assertTrue(rootEntries.first { it.name == "dir" }.isDirectory)
        assertFalse(rootEntries.first { it.name == "other.bin" }.isDirectory)
        assertEquals(4L, rootEntries.first { it.name == "other.bin" }.size)

        val nested = runUnderTest { store.list("dir") }
        assertEquals(listOf("file.txt"), nested.map { it.name })
        assertFalse(nested.single().isDirectory)
    }

    @Test
    fun isRegularFileDistinguishesFilesDirectoriesAndLinks() {
        val store = newStore()
        store.write("file", byteArrayOf(1))
        store.mkdirs("dir")
        assertTrue(runUnderTest { store.isRegularFile("file") })
        assertFalse(runUnderTest { store.isRegularFile("dir") })
        assertFalse(runUnderTest { store.isRegularFile("missing") })

        val entries = runUnderTest { store.list("") }.associateBy { it.name }
        assertTrue(entries.getValue("file").isRegularFile)
        assertFalse(entries.getValue("dir").isRegularFile)

        if (supportsSymbolicLinks()) {
            store.writeSymbolicLink("link", "file")
            assertFalse(runUnderTest { store.isRegularFile("link") })
            val link = runUnderTest { store.list("") }.first { it.name == "link" }
            assertTrue(link.isSymbolicLink)
            assertFalse(link.isRegularFile)
        }
    }

    @Test
    fun supportsUtf8Paths() {
        val store = newStore()
        store.write("日本語/ファイル.txt", "こんにちは\n".encodeToByteArray())
        assertTrue(runUnderTest { store.exists("日本語/ファイル.txt") })
        assertContentEquals("こんにちは\n".encodeToByteArray(), runUnderTest { store.read("日本語/ファイル.txt") })
        assertEquals(listOf("日本語"), runUnderTest { store.list("") }.map { it.name })
        assertEquals(listOf("ファイル.txt"), runUnderTest { store.list("日本語") }.map { it.name })
    }

    @Test
    fun listIsSortedAndHasNoDotEntries() {
        val store = newStore()
        store.write("b", byteArrayOf(1))
        store.write("a", byteArrayOf(2))
        store.write("c/d", byteArrayOf(3))
        assertEquals(listOf("a", "b", "c"), runUnderTest { store.list("") }.map { it.name })
        assertTrue(runUnderTest { store.list("") }.none { it.name == "." || it.name == ".." })
    }

    @Test
    fun createNewSucceedsOnlyWhenTheFileDoesNotExist() {
        val store = newStore()
        assertTrue(runUnderTest { store.createNew("locks/ref.lock", "owner-a".encodeToByteArray()) })
        assertContentEquals("owner-a".encodeToByteArray(), runUnderTest { store.read("locks/ref.lock") })

        assertFalse(runUnderTest { store.createNew("locks/ref.lock", "owner-b".encodeToByteArray()) })
        assertContentEquals("owner-a".encodeToByteArray(), runUnderTest { store.read("locks/ref.lock") })

        store.delete("locks/ref.lock")
        assertTrue(runUnderTest { store.createNew("locks/ref.lock", "owner-b".encodeToByteArray()) })
        assertContentEquals("owner-b".encodeToByteArray(), runUnderTest { store.read("locks/ref.lock") })
    }

    @Test
    fun createNewDoesNotReplaceDirectoriesOrTheRoot() {
        val store = newStore()
        store.mkdirs("a-directory")
        assertFalse(runUnderTest { store.createNew("a-directory", byteArrayOf(1)) })
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { store.createNew("", byteArrayOf(1)) }
        }
    }

    @Test
    fun writeReplacesExistingFileAndCreatesParents() {
        val store = newStore()
        runUnderTest { store.write("a/b/c", "one".encodeToByteArray()) }
        assertContentEquals("one".encodeToByteArray(), runUnderTest { store.read("a/b/c") })
        runUnderTest { store.write("a/b/c", "two!".encodeToByteArray()) }
        assertContentEquals("two!".encodeToByteArray(), runUnderTest { store.read("a/b/c") })
        assertEquals(4L, runUnderTest { store.size("a/b/c") })
    }

    @Test
    fun pathsAreNormalizedAndCannotEscapeTheRoot() {
        val store = newStore()
        runUnderTest { store.write("./a//b/./c", "x".encodeToByteArray()) }
        assertTrue(runUnderTest { store.exists("a/b/c") })
        assertContentEquals("x".encodeToByteArray(), runUnderTest { store.read("a/b/c") })

        // A backslash is a legal file-name character on POSIX and is never
        // rewritten to a separator by the common path layer.
        runUnderTest { store.write("dir\\file", "y".encodeToByteArray()) }
        assertTrue(runUnderTest { store.exists("dir\\file") })

        for (bad in listOf("../escape", "a/../../escape", "/absolute", "a/..")) {
            assertFailsWith<IllegalArgumentException>("expected rejection of $bad") {
                runUnderTest { store.write(bad, "bad".encodeToByteArray()) }
            }
        }
        assertFailsWith<IllegalArgumentException> { runUnderTest { store.exists("../escape") } }
    }

    @Test
    fun readRangeReadsExactRangesWithoutChangingTheFile() {
        val store = newStore()
        val contents = ByteArray(10) { it.toByte() }
        store.write("data.bin", contents)

        assertContentEquals(contents, runUnderTest { store.readRange("data.bin", 0, contents.size) })
        assertContentEquals(contents.copyOfRange(2, 6), runUnderTest { store.readRange("data.bin", 2, 4) })
        assertContentEquals(
            byteArrayOf(contents.last()),
            runUnderTest { store.readRange("data.bin", contents.size - 1L, 1) }
        )
        // An empty read exactly at EOF is valid.
        assertContentEquals(ByteArray(0), runUnderTest { store.readRange("data.bin", contents.size.toLong(), 0) })
        assertContentEquals(contents, runUnderTest { store.read("data.bin") })
    }

    @Test
    fun readRangeRejectsRangesOutsideTheFileAndInvalidArguments() {
        val store = newStore()
        store.write("data.bin", ByteArray(10) { it.toByte() })

        assertFailsWith<IllegalArgumentException> { runUnderTest { store.readRange("data.bin", -1, 1) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { store.readRange("data.bin", 0, -1) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { store.readRange("data.bin", 10, 1) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { store.readRange("data.bin", 11, 0) } }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { store.readRange("data.bin", Long.MAX_VALUE, 0) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { store.readRange("data.bin", Long.MAX_VALUE - 3, 8) }
        }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.readRange("missing", 0, 0) } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.readRange("missing", 0, 1) } }
        store.mkdirs("directory")
        assertFailsWith<IllegalArgumentException> { runUnderTest { store.readRange("directory", 0, 0) } }
    }

    @Test
    fun readLimitedAcceptsFilesUpToTheLimitAndRejectsLargerOnes() {
        val store = newStore()
        store.write("file", "hello\n".encodeToByteArray())

        assertContentEquals("hello\n".encodeToByteArray(), runUnderTest { store.readLimited("file", 100) })
        assertContentEquals("hello\n".encodeToByteArray(), runUnderTest { store.readLimited("file", 6) })
        assertFailsWith<FileTooLargeException> { runUnderTest { store.readLimited("file", 5) } }
        assertFailsWith<FileTooLargeException> { runUnderTest { store.readLimited("file", 0) } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.readLimited("missing", 100) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { store.readLimited("file", -1) } }
    }

    @Test
    fun missingPathsThrowNoSuchFileException() {
        val store = newStore()
        assertFalse(runUnderTest { store.exists("missing") })
        assertFalse(runUnderTest { store.isFile("missing") })
        assertFalse(runUnderTest { store.isDirectory("missing") })
        assertFailsWith<NoSuchFileException> { runUnderTest { store.read("missing") } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.list("missing") } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.size("missing") } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.lastModified("missing") } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.delete("missing") } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.setExecutable("missing", true) } }
        assertFailsWith<NoSuchFileException> { runUnderTest { store.move("missing", "elsewhere") } }
        // Recursive deletion of a missing path is deliberately a no-op.
        runUnderTest { store.deleteRecursively("missing") }
    }

    @Test
    fun mkdirsIsIdempotentAndRejectsFileAncestors() {
        val store = newStore()
        runUnderTest { store.mkdirs("a/b/c") }
        runUnderTest { store.mkdirs("a/b/c") }
        assertTrue(runUnderTest { store.isDirectory("a/b/c") })
        store.write("a/file", byteArrayOf(1))
        assertFails { runUnderTest { store.mkdirs("a/file/sub") } }
    }

    @Test
    fun deleteRemovesFilesAndEmptyDirectories() {
        val store = newStore()
        store.write("dir/file", byteArrayOf(1))
        assertFails { runUnderTest { store.delete("dir") } }
        runUnderTest { store.delete("dir/file") }
        assertFalse(runUnderTest { store.exists("dir/file") })
        runUnderTest { store.delete("dir") }
        assertFalse(runUnderTest { store.exists("dir") })

        store.mkdirs("empty")
        runUnderTest { store.delete("empty") }
        assertFalse(runUnderTest { store.exists("empty") })
    }

    @Test
    fun deleteRecursivelyRemovesNestedTrees() {
        val store = newStore()
        store.write("tree/a/b/file", "x".encodeToByteArray())
        store.write("tree/a/other", "y".encodeToByteArray())
        store.write("keep", "z".encodeToByteArray())
        runUnderTest { store.deleteRecursively("tree") }
        assertFalse(runUnderTest { store.exists("tree") })
        assertTrue(runUnderTest { store.exists("keep") })
    }

    @Test
    fun deleteRecursivelyLeavesAnEmptyRootWhenGivenTheRoot() {
        val store = newStore()
        store.write("a/b", byteArrayOf(1))
        runUnderTest { store.deleteRecursively("") }
        assertTrue(runUnderTest { store.exists("") })
        assertTrue(runUnderTest { store.list("") }.isEmpty())
    }

    @Test
    fun moveHandlesFilesAndDirectories() {
        val store = newStore()
        store.write("from.txt", "content".encodeToByteArray())
        runUnderTest { store.move("from.txt", "nested/to.txt") }
        assertFalse(runUnderTest { store.exists("from.txt") })
        assertContentEquals("content".encodeToByteArray(), runUnderTest { store.read("nested/to.txt") })

        store.write("tree/a/one", "1".encodeToByteArray())
        store.write("tree/b/two", "2".encodeToByteArray())
        runUnderTest { store.move("tree", "moved") }
        assertFalse(runUnderTest { store.exists("tree") })
        assertContentEquals("1".encodeToByteArray(), runUnderTest { store.read("moved/a/one") })
        assertContentEquals("2".encodeToByteArray(), runUnderTest { store.read("moved/b/two") })

        store.write("replace", "old".encodeToByteArray())
        store.write("new", "new".encodeToByteArray())
        runUnderTest { store.move("new", "replace") }
        assertContentEquals("new".encodeToByteArray(), runUnderTest { store.read("replace") })
    }

    @Test
    fun executableFlagCanBeSetAndCleared() {
        if (!supportsExecutableBit()) return
        val store = newStore()
        runUnderTest { store.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true) }
        assertTrue(runUnderTest { store.exists("run.sh") })
        assertTrue(runUnderTest { store.isExecutable("run.sh") })
        runUnderTest { store.setExecutable("run.sh", false) }
        assertFalse(runUnderTest { store.isExecutable("run.sh") })
        runUnderTest { store.setExecutable("run.sh", true) }
        assertTrue(runUnderTest { store.isExecutable("run.sh") })
        store.write("plain.txt", byteArrayOf(1))
        assertFalse(runUnderTest { store.isExecutable("plain.txt") })
        assertContentEquals("#!/bin/sh\n".encodeToByteArray(), runUnderTest { store.read("run.sh") })
    }

    @Test
    fun symbolicLinksAreListedAsNonDirectories() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("target.txt", "target\n".encodeToByteArray())
        store.mkdirs("directory")
        store.writeSymbolicLink("file-link", "target.txt")
        store.writeSymbolicLink("dir-link", "directory")

        assertTrue(runUnderTest { store.exists("file-link") })
        assertTrue(runUnderTest { store.isSymbolicLink("file-link") })
        assertFalse(runUnderTest { store.isFile("file-link") })
        assertFalse(runUnderTest { store.isDirectory("file-link") })
        assertEquals("target.txt", runUnderTest { store.readSymbolicLink("file-link") })

        assertTrue(runUnderTest { store.isSymbolicLink("dir-link") })
        assertFalse(runUnderTest { store.isDirectory("dir-link") }, "a link to a directory must not be a directory")
        assertFalse(runUnderTest { store.isFile("dir-link") })

        val entries = runUnderTest { store.list("") }.associateBy { it.name }
        val fileLink = entries.getValue("file-link")
        assertTrue(fileLink.isSymbolicLink)
        assertFalse(fileLink.isDirectory)
        assertEquals("target.txt".encodeToByteArray().size.toLong(), fileLink.size)
        assertFalse(entries.getValue("directory").isSymbolicLink)
    }

    @Test
    fun symbolicLinksCanBeMovedAndDeletedWithoutTouchingTheirTargets() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("target.txt", "target\n".encodeToByteArray())
        store.writeSymbolicLink("link", "target.txt")

        runUnderTest { store.move("link", "nested/moved-link") }
        assertFalse(runUnderTest { store.exists("link") })
        assertEquals("target.txt", runUnderTest { store.readSymbolicLink("nested/moved-link") })

        runUnderTest { store.delete("nested/moved-link") }
        assertFalse(runUnderTest { store.exists("nested/moved-link") })
        assertTrue(runUnderTest { store.exists("target.txt") })
        assertContentEquals("target\n".encodeToByteArray(), runUnderTest { store.read("target.txt") })
    }

    @Test
    fun linkToMissingTargetExists() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.writeSymbolicLink("dangling", "missing-target")

        assertTrue(runUnderTest { store.exists("dangling") })
        assertTrue(runUnderTest { store.isSymbolicLink("dangling") })
        assertFalse(runUnderTest { store.isFile("dangling") })
        assertFalse(runUnderTest { store.isDirectory("dangling") })
        assertEquals("missing-target", runUnderTest { store.readSymbolicLink("dangling") })
        assertEquals("missing-target".encodeToByteArray().size.toLong(), runUnderTest { store.size("dangling") })

        runUnderTest { store.delete("dangling") }
        assertFalse(runUnderTest { store.exists("dangling") })
    }

    @Test
    fun writingThroughASymbolicLinkIsRefused() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("target.txt", "original".encodeToByteArray())
        store.writeSymbolicLink("link", "target.txt")

        assertFails { runUnderTest { store.write("link", "replacement".encodeToByteArray()) } }
        assertEquals("target.txt", runUnderTest { store.readSymbolicLink("link") })
        assertContentEquals("original".encodeToByteArray(), runUnderTest { store.read("target.txt") })
    }

    @Test
    fun writeSymbolicLinkReplacesRegularFiles() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("path", "old".encodeToByteArray())
        runUnderTest { store.writeSymbolicLink("path", "../elsewhere") }
        assertTrue(runUnderTest { store.isSymbolicLink("path") })
        assertEquals("../elsewhere", runUnderTest { store.readSymbolicLink("path") })
    }

    @Test
    fun lastModifiedIsReportedForFilesAndDirectories() {
        val store = newStore()
        store.write("file", byteArrayOf(1))
        assertTrue(runUnderTest { store.lastModified("file") } >= 0L)
        assertTrue(runUnderTest { store.lastModified("") } >= 0L)
        val before = runUnderTest { store.lastModified("file") }
        store.write("file", byteArrayOf(1, 2))
        assertTrue(runUnderTest { store.lastModified("file") } >= before)
    }

    @Test
    fun listRejectsRegularFiles() {
        val store = newStore()
        store.write("file", byteArrayOf(1))
        assertFails { runUnderTest { store.list("file") } }
    }
}
