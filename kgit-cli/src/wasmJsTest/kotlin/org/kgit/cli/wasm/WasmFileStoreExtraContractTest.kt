package org.kgit.cli.wasm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.fs.HostPath
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException

/**
 * Additional [WasmNodeFileStore] contract cases on the real Node.js filesystem.
 *
 * Complements `WasmNodeFileStoreTest` with the failure and replacement paths
 * the common `FileStore` contract requires: exclusive-create collisions,
 * bounded reads, moves, dangling links and symlink-based root escapes.
 */
class WasmFileStoreExtraContractTest {
    private val windows = nodePlatform() == "win32"

    @Test
    fun createNewRejectsDirectoriesAndTheRoot() {
        withStore { _, store ->
            store.mkdirs("a-directory")
            assertFalse(store.createNew("a-directory", byteArrayOf(1)))
            assertTrue(store.isDirectory("a-directory"))
            assertFailsWith<IllegalArgumentException> {
                store.createNew("", byteArrayOf(1))
            }
            assertFailsWith<IllegalArgumentException> {
                store.createNew(".", byteArrayOf(1))
            }
        }
    }

    @Test
    fun readLimitedRejectsNegativeAndOversizedReads() {
        withStore { _, store ->
            store.write("file", "hello\n".encodeToByteArray())
            assertEquals("hello\n", store.readLimited("file", 6).decodeToString())
            assertEquals("hello\n", store.readLimited("file", 100).decodeToString())
            assertFailsWith<FileTooLargeException> { store.readLimited("file", 5) }
            assertFailsWith<FileTooLargeException> { store.readLimited("file", 0) }
            assertFailsWith<IllegalArgumentException> { store.readLimited("file", -1) }
            assertFailsWith<NoSuchFileException> { store.readLimited("missing", 1) }
        }
    }

    @Test
    fun readRangeRejectsInvalidArgumentsAndMissingPaths() {
        withStore { _, store ->
            store.write("data.bin", ByteArray(10) { it.toByte() })
            assertEquals(3, store.readRange("data.bin", 2, 3).size)
            assertEquals(0, store.readRange("data.bin", 10, 0).size)
            assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", -1, 1) }
            assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", 0, -1) }
            assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", 10, 1) }
            assertFailsWith<IllegalArgumentException> { store.readRange("data.bin", 11, 0) }
            assertFailsWith<IllegalArgumentException> {
                store.readRange("data.bin", Long.MAX_VALUE, 0)
            }
            assertFailsWith<NoSuchFileException> { store.readRange("missing", 0, 0) }
        }
    }

    @Test
    fun moveHandlesFilesDirectoriesAndReplacement() {
        withStore { _, store ->
            store.write("from.txt", "content".encodeToByteArray())
            store.move("from.txt", "nested/to.txt")
            assertFalse(store.exists("from.txt"))
            assertEquals("content", store.read("nested/to.txt").decodeToString())

            store.write("replacement.txt", "new".encodeToByteArray())
            store.move("replacement.txt", "nested/to.txt")
            assertFalse(store.exists("replacement.txt"))
            assertEquals("new", store.read("nested/to.txt").decodeToString())

            store.write("tree/a/one", "1".encodeToByteArray())
            store.write("tree/b/two", "2".encodeToByteArray())
            store.move("tree", "moved")
            assertFalse(store.exists("tree"))
            assertEquals("1", store.read("moved/a/one").decodeToString())
            assertEquals("2", store.read("moved/b/two").decodeToString())

            assertFailsWith<NoSuchFileException> { store.move("missing", "elsewhere") }
            assertFailsWith<IllegalArgumentException> { store.move("moved", "") }
        }
    }

    @Test
    fun missingPathsAndInvalidArgumentsFollowTheCommonContract() {
        withStore { _, store ->
            store.write("file", byteArrayOf(1))
            store.write("directory/child", byteArrayOf(1))
            assertFalse(store.exists("missing"))
            assertFalse(store.isFile("missing"))
            assertFalse(store.isDirectory("missing"))
            assertFailsWith<NoSuchFileException> { store.read("missing") }
            assertFailsWith<NoSuchFileException> { store.list("missing") }
            assertFailsWith<NoSuchFileException> { store.size("missing") }
            assertFailsWith<NoSuchFileException> { store.lastModified("missing") }
            assertFailsWith<NoSuchFileException> { store.delete("missing") }
            assertFailsWith<NoSuchFileException> { store.move("missing", "elsewhere") }
            if (!windows) {
                assertFailsWith<NoSuchFileException> { store.setExecutable("missing", true) }
            }
            assertFailsWith<IllegalArgumentException> { store.list("file") }
            assertFailsWith<NodeFileSystemException> { store.delete("directory") }
            assertFailsWith<NodeFileSystemException> { store.write("directory", byteArrayOf(1)) }
            assertFailsWith<IllegalArgumentException> { store.write("", byteArrayOf(1)) }
            store.deleteRecursively("missing")

            store.write("tree/a/b/file", byteArrayOf(1))
            store.deleteRecursively("")
            assertTrue(store.exists(""))
            assertTrue(store.list("").isEmpty())
        }
    }

    @Test
    fun pathsAreNormalizedAndCannotEscapeTheRoot() {
        withStore { _, store ->
            store.write("./a//b/./c", "x".encodeToByteArray())
            assertTrue(store.exists("a/b/c"))
            assertEquals("x", store.read("a/b/c").decodeToString())
            for (bad in listOf("../escape", "a/../../escape", "/absolute", "a/..")) {
                assertFailsWith<IllegalArgumentException>("expected rejection of $bad") {
                    store.write(bad, "bad".encodeToByteArray())
                }
            }
            assertFailsWith<IllegalArgumentException> { store.exists("bad\u0000name") }
            store.mkdirs("a/b/d")
            store.mkdirs("a/b/d")
            assertTrue(store.isDirectory("a/b/d"))
            store.write("a/file", byteArrayOf(1))
            assertFailsWith<NoSuchFileException> { store.mkdirs("a/file/sub") }
        }
    }

    @Test
    fun danglingSymlinksAreReportedAndDeletedAsLinks() {
        if (windows) return
        withStore { _, store ->
            store.writeSymbolicLink("dangling", "missing-target")
            assertTrue(store.exists("dangling"))
            assertTrue(store.isSymbolicLink("dangling"))
            assertFalse(store.isFile("dangling"))
            assertFalse(store.isRegularFile("dangling"))
            assertFalse(store.isDirectory("dangling"))
            assertEquals("missing-target", store.readSymbolicLink("dangling"))
            assertEquals(
                "missing-target".encodeToByteArray().size.toLong(),
                store.size("dangling")
            )
            store.delete("dangling")
            assertFalse(store.exists("dangling"))
        }
    }

    @Test
    fun symlinksCannotExposeOrWriteOutsideTheRoot() {
        if (windows) return
        withStore { scratch, store ->
            val outside = HostPath.resolve(scratch, "outside", windows)
            val outsideStore = WasmNodeFileStore(outside)
            outsideStore.write("secret.txt", "secret".encodeToByteArray())
            store.writeSymbolicLink("escape", "../outside")

            assertFailsWith<NodeFileSystemException> { store.read("escape/secret.txt") }
            assertFailsWith<NodeFileSystemException> { store.list("escape") }
            assertFailsWith<NodeFileSystemException> {
                store.write("escape/escaped.txt", "nope".encodeToByteArray())
            }
            assertFalse(outsideStore.exists("escaped.txt"))
            assertFailsWith<NodeFileSystemException> { store.createNew("escape/lock", byteArrayOf(1)) }
            assertFailsWith<NodeFileSystemException> { store.mkdirs("escape/dir") }
            assertFailsWith<NodeFileSystemException> {
                store.write("escape", "nope".encodeToByteArray())
            }

            store.write("target.txt", "original".encodeToByteArray())
            store.writeSymbolicLink("link", "target.txt")
            assertFalse(store.isDirectory("link"))
            assertFalse(store.isFile("link"))
            assertFalse(store.isRegularFile("link"))
            assertFailsWith<NodeFileSystemException> {
                store.write("link", "replacement".encodeToByteArray())
            }
            assertEquals("original", store.read("target.txt").decodeToString())

            store.write("replace-file", "old".encodeToByteArray())
            store.writeSymbolicLink("replace-file", "../elsewhere")
            assertTrue(store.isSymbolicLink("replace-file"))
            assertEquals("../elsewhere", store.readSymbolicLink("replace-file"))
            assertEquals(
                "../elsewhere".encodeToByteArray().size.toLong(),
                store.list("").first { it.name == "replace-file" }.size
            )
        }
    }

    private fun withStore(block: (String, WasmNodeFileStore) -> Unit) {
        val scratch = wasmTestTempRoot("kgit-wasm-extra-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            block(scratch, WasmNodeFileStore(root))
        } finally {
            wasmTestCleanup(scratch)
        }
    }
}
