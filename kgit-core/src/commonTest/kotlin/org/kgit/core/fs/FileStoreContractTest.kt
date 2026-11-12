package org.kgit.core.fs

import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
        assertTrue(store.exists(""))
        assertTrue(store.exists("."))
        assertTrue(store.isDirectory(""))
        assertFalse(store.isFile(""))
    }

    @Test
    fun writesReadsAndListsFiles() {
        val store = newStore()
        store.write("dir/file.txt", "hello\n".encodeToByteArray())
        store.write("other.bin", byteArrayOf(0, 1, 2, -1))

        assertTrue(store.exists("dir"))
        assertTrue(store.isDirectory("dir"))
        assertTrue(store.isFile("dir/file.txt"))
        assertFalse(store.isDirectory("dir/file.txt"))
        assertContentEquals("hello\n".encodeToByteArray(), store.read("dir/file.txt"))
        assertEquals(6L, store.size("dir/file.txt"))
        assertEquals(4L, store.size("other.bin"))

        val rootEntries = store.list("")
        assertEquals(listOf("dir", "other.bin"), rootEntries.map { it.name })
        assertTrue(rootEntries.first { it.name == "dir" }.isDirectory)
        assertFalse(rootEntries.first { it.name == "other.bin" }.isDirectory)
        assertEquals(4L, rootEntries.first { it.name == "other.bin" }.size)

        val nested = store.list("dir")
        assertEquals(listOf("file.txt"), nested.map { it.name })
        assertFalse(nested.single().isDirectory)
    }

    @Test
    fun isRegularFileDistinguishesFilesDirectoriesAndLinks() {
        val store = newStore()
        store.write("file", byteArrayOf(1))
        store.mkdirs("dir")
        assertTrue(store.isRegularFile("file"))
        assertFalse(store.isRegularFile("dir"))
        assertFalse(store.isRegularFile("missing"))

        val entries = store.list("").associateBy { it.name }
        assertTrue(entries.getValue("file").isRegularFile)
        assertFalse(entries.getValue("dir").isRegularFile)

        if (supportsSymbolicLinks()) {
            store.writeSymbolicLink("link", "file")
            assertFalse(store.isRegularFile("link"))
            val link = store.list("").first { it.name == "link" }
            assertTrue(link.isSymbolicLink)
            assertFalse(link.isRegularFile)
        }
    }

    @Test
    fun supportsUtf8Paths() {
        val store = newStore()
        store.write("日本語/ファイル.txt", "こんにちは\n".encodeToByteArray())
        assertTrue(store.exists("日本語/ファイル.txt"))
        assertContentEquals("こんにちは\n".encodeToByteArray(), store.read("日本語/ファイル.txt"))
        assertEquals(listOf("日本語"), store.list("").map { it.name })
        assertEquals(listOf("ファイル.txt"), store.list("日本語").map { it.name })
    }

    @Test
    fun listIsSortedAndHasNoDotEntries() {
        val store = newStore()
        store.write("b", byteArrayOf(1))
        store.write("a", byteArrayOf(2))
        store.write("c/d", byteArrayOf(3))
        assertEquals(listOf("a", "b", "c"), store.list("").map { it.name })
        assertTrue(store.list("").none { it.name == "." || it.name == ".." })
    }

    @Test
    fun createNewSucceedsOnlyWhenTheFileDoesNotExist() {
        val store = newStore()
        assertTrue(store.createNew("locks/ref.lock", "owner-a".encodeToByteArray()))
        assertContentEquals("owner-a".encodeToByteArray(), store.read("locks/ref.lock"))

        assertFalse(store.createNew("locks/ref.lock", "owner-b".encodeToByteArray()))
        assertContentEquals("owner-a".encodeToByteArray(), store.read("locks/ref.lock"))

        store.delete("locks/ref.lock")
        assertTrue(store.createNew("locks/ref.lock", "owner-b".encodeToByteArray()))
        assertContentEquals("owner-b".encodeToByteArray(), store.read("locks/ref.lock"))
    }

    @Test
    fun createNewDoesNotReplaceDirectoriesOrTheRoot() {
        val store = newStore()
        store.mkdirs("a-directory")
        assertFalse(store.createNew("a-directory", byteArrayOf(1)))
        assertFailsWith<IllegalArgumentException> {
            store.createNew("", byteArrayOf(1))
        }
    }

    @Test
    fun writeReplacesExistingFileAndCreatesParents() {
        val store = newStore()
        store.write("a/b/c", "one".encodeToByteArray())
        assertContentEquals("one".encodeToByteArray(), store.read("a/b/c"))
        store.write("a/b/c", "two!".encodeToByteArray())
        assertContentEquals("two!".encodeToByteArray(), store.read("a/b/c"))
        assertEquals(4L, store.size("a/b/c"))
    }

    @Test
    fun pathsAreNormalizedAndCannotEscapeTheRoot() {
        val store = newStore()
        store.write("./a//b/./c", "x".encodeToByteArray())
        assertTrue(store.exists("a/b/c"))
        assertContentEquals("x".encodeToByteArray(), store.read("a/b/c"))

        // A backslash is a legal file-name character on POSIX and is never
        // rewritten to a separator by the common path layer.
        store.write("dir\\file", "y".encodeToByteArray())
        assertTrue(store.exists("dir\\file"))

        for (bad in listOf("../escape", "a/../../escape", "/absolute", "a/..")) {
            assertFailsWith<IllegalArgumentException>("expected rejection of $bad") {
                store.write(bad, "bad".encodeToByteArray())
            }
        }
        assertFailsWith<IllegalArgumentException> { store.exists("../escape") }
    }

    @Test
    fun readRangeReadsExactRangesWithoutChangingTheFile() {
        val store = newStore()
        val contents = ByteArray(10) { it.toByte() }
        store.write("data.bin", contents)

        assertContentEquals(contents, store.readRange("data.bin", 0, contents.size))
        assertContentEquals(contents.copyOfRange(2, 6), store.readRange("data.bin", 2, 4))
        assertContentEquals(
            byteArrayOf(contents.last()),
            store.readRange("data.bin", contents.size - 1L, 1)
        )
        // An empty read exactly at EOF is valid.
        assertContentEquals(ByteArray(0), store.readRange("data.bin", contents.size.toLong(), 0))
        assertContentEquals(contents, store.read("data.bin"))
    }

    @Test
    fun readRangeRejectsRangesOutsideTheFileAndInvalidArguments() {
        val store = newStore()
        store.write("data.bin", ByteArray(10) { it.toByte() })

        assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", -1, 1) }
        assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", 0, -1) }
        assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", 10, 1) }
        assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", 11, 0) }
        assertFailsWith<IllegalArgumentException> {
            store.readRange("data.bin", Long.MAX_VALUE, 0)
        }
        assertFailsWith<IllegalArgumentException> {
            store.readRange("data.bin", Long.MAX_VALUE - 3, 8)
        }
        assertFailsWith<NoSuchFileException> { store.readRange("missing", 0, 0) }
        assertFailsWith<NoSuchFileException> { store.readRange("missing", 0, 1) }
        store.mkdirs("directory")
        assertFailsWith<IllegalArgumentException> { store.readRange("directory", 0, 0) }
    }

    @Test
    fun readLimitedAcceptsFilesUpToTheLimitAndRejectsLargerOnes() {
        val store = newStore()
        store.write("file", "hello\n".encodeToByteArray())

        assertContentEquals("hello\n".encodeToByteArray(), store.readLimited("file", 100))
        assertContentEquals("hello\n".encodeToByteArray(), store.readLimited("file", 6))
        assertFailsWith<FileTooLargeException> { store.readLimited("file", 5) }
        assertFailsWith<FileTooLargeException> { store.readLimited("file", 0) }
        assertFailsWith<NoSuchFileException> { store.readLimited("missing", 100) }
        assertFailsWith<IllegalArgumentException> { store.readLimited("file", -1) }
    }

    @Test
    fun missingPathsThrowNoSuchFileException() {
        val store = newStore()
        assertFalse(store.exists("missing"))
        assertFalse(store.isFile("missing"))
        assertFalse(store.isDirectory("missing"))
        assertFailsWith<NoSuchFileException> { store.read("missing") }
        assertFailsWith<NoSuchFileException> { store.list("missing") }
        assertFailsWith<NoSuchFileException> { store.size("missing") }
        assertFailsWith<NoSuchFileException> { store.lastModified("missing") }
        assertFailsWith<NoSuchFileException> { store.delete("missing") }
        assertFailsWith<NoSuchFileException> { store.setExecutable("missing", true) }
        assertFailsWith<NoSuchFileException> { store.move("missing", "elsewhere") }
        // Recursive deletion of a missing path is deliberately a no-op.
        store.deleteRecursively("missing")
    }

    @Test
    fun mkdirsIsIdempotentAndRejectsFileAncestors() {
        val store = newStore()
        store.mkdirs("a/b/c")
        store.mkdirs("a/b/c")
        assertTrue(store.isDirectory("a/b/c"))
        store.write("a/file", byteArrayOf(1))
        assertFails { store.mkdirs("a/file/sub") }
    }

    @Test
    fun deleteRemovesFilesAndEmptyDirectories() {
        val store = newStore()
        store.write("dir/file", byteArrayOf(1))
        assertFails { store.delete("dir") }
        store.delete("dir/file")
        assertFalse(store.exists("dir/file"))
        store.delete("dir")
        assertFalse(store.exists("dir"))

        store.mkdirs("empty")
        store.delete("empty")
        assertFalse(store.exists("empty"))
    }

    @Test
    fun deleteRecursivelyRemovesNestedTrees() {
        val store = newStore()
        store.write("tree/a/b/file", "x".encodeToByteArray())
        store.write("tree/a/other", "y".encodeToByteArray())
        store.write("keep", "z".encodeToByteArray())
        store.deleteRecursively("tree")
        assertFalse(store.exists("tree"))
        assertTrue(store.exists("keep"))
    }

    @Test
    fun deleteRecursivelyLeavesAnEmptyRootWhenGivenTheRoot() {
        val store = newStore()
        store.write("a/b", byteArrayOf(1))
        store.deleteRecursively("")
        assertTrue(store.exists(""))
        assertTrue(store.list("").isEmpty())
    }

    @Test
    fun moveHandlesFilesAndDirectories() {
        val store = newStore()
        store.write("from.txt", "content".encodeToByteArray())
        store.move("from.txt", "nested/to.txt")
        assertFalse(store.exists("from.txt"))
        assertContentEquals("content".encodeToByteArray(), store.read("nested/to.txt"))

        store.write("tree/a/one", "1".encodeToByteArray())
        store.write("tree/b/two", "2".encodeToByteArray())
        store.move("tree", "moved")
        assertFalse(store.exists("tree"))
        assertContentEquals("1".encodeToByteArray(), store.read("moved/a/one"))
        assertContentEquals("2".encodeToByteArray(), store.read("moved/b/two"))

        store.write("replace", "old".encodeToByteArray())
        store.write("new", "new".encodeToByteArray())
        store.move("new", "replace")
        assertContentEquals("new".encodeToByteArray(), store.read("replace"))
    }

    @Test
    fun executableFlagCanBeSetAndCleared() {
        if (!supportsExecutableBit()) return
        val store = newStore()
        store.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        assertTrue(store.exists("run.sh"))
        assertTrue(store.isExecutable("run.sh"))
        store.setExecutable("run.sh", false)
        assertFalse(store.isExecutable("run.sh"))
        store.setExecutable("run.sh", true)
        assertTrue(store.isExecutable("run.sh"))
        store.write("plain.txt", byteArrayOf(1))
        assertFalse(store.isExecutable("plain.txt"))
        assertContentEquals("#!/bin/sh\n".encodeToByteArray(), store.read("run.sh"))
    }

    @Test
    fun symbolicLinksAreListedAsNonDirectories() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("target.txt", "target\n".encodeToByteArray())
        store.mkdirs("directory")
        store.writeSymbolicLink("file-link", "target.txt")
        store.writeSymbolicLink("dir-link", "directory")

        assertTrue(store.exists("file-link"))
        assertTrue(store.isSymbolicLink("file-link"))
        assertFalse(store.isFile("file-link"))
        assertFalse(store.isDirectory("file-link"))
        assertEquals("target.txt", store.readSymbolicLink("file-link"))

        assertTrue(store.isSymbolicLink("dir-link"))
        assertFalse(store.isDirectory("dir-link"), "a link to a directory must not be a directory")
        assertFalse(store.isFile("dir-link"))

        val entries = store.list("").associateBy { it.name }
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

        store.move("link", "nested/moved-link")
        assertFalse(store.exists("link"))
        assertEquals("target.txt", store.readSymbolicLink("nested/moved-link"))

        store.delete("nested/moved-link")
        assertFalse(store.exists("nested/moved-link"))
        assertTrue(store.exists("target.txt"))
        assertContentEquals("target\n".encodeToByteArray(), store.read("target.txt"))
    }

    @Test
    fun linkToMissingTargetExists() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.writeSymbolicLink("dangling", "missing-target")

        assertTrue(store.exists("dangling"))
        assertTrue(store.isSymbolicLink("dangling"))
        assertFalse(store.isFile("dangling"))
        assertFalse(store.isDirectory("dangling"))
        assertEquals("missing-target", store.readSymbolicLink("dangling"))
        assertEquals("missing-target".encodeToByteArray().size.toLong(), store.size("dangling"))

        store.delete("dangling")
        assertFalse(store.exists("dangling"))
    }

    @Test
    fun writingThroughASymbolicLinkIsRefused() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("target.txt", "original".encodeToByteArray())
        store.writeSymbolicLink("link", "target.txt")

        assertFails { store.write("link", "replacement".encodeToByteArray()) }
        assertEquals("target.txt", store.readSymbolicLink("link"))
        assertContentEquals("original".encodeToByteArray(), store.read("target.txt"))
    }

    @Test
    fun writeSymbolicLinkReplacesRegularFiles() {
        if (!supportsSymbolicLinks()) return
        val store = newStore()
        store.write("path", "old".encodeToByteArray())
        store.writeSymbolicLink("path", "../elsewhere")
        assertTrue(store.isSymbolicLink("path"))
        assertEquals("../elsewhere", store.readSymbolicLink("path"))
    }

    @Test
    fun lastModifiedIsReportedForFilesAndDirectories() {
        val store = newStore()
        store.write("file", byteArrayOf(1))
        assertTrue(store.lastModified("file") >= 0L)
        assertTrue(store.lastModified("") >= 0L)
        val before = store.lastModified("file")
        store.write("file", byteArrayOf(1, 2))
        assertTrue(store.lastModified("file") >= before)
    }

    @Test
    fun listRejectsRegularFiles() {
        val store = newStore()
        store.write("file", byteArrayOf(1))
        assertFails { store.list("file") }
    }
}
