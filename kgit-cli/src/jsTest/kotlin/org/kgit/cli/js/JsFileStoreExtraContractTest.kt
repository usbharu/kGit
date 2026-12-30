package org.kgit.cli.js

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.NodeJsFileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.kgit.cli.fs.OkioFileStore
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException

/**
 * Additional [OkioFileStore] contract cases on the real Node.js filesystem.
 *
 * `OkioContractSupport` already exercises the common round trip; these tests
 * pin the failure and replacement semantics that repository operations rely on:
 * exclusive-create collisions, bounded reads, moves, dangling links and
 * symlink-based root escapes.
 */
class JsFileStoreExtraContractTest {
    private val windows = NodeProcess.platform == "win32"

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
    fun atomicMovePreservesDestinationOnNonConflictFailure() {
        withStore { scratch, _ ->
            val host = JsCliHost(cwd = scratch.toString())
            val target = (scratch / "target.txt").toString()
            val missing = (scratch / "missing.txt").toString()
            host.writeText(target, "keep")
            assertFailsWith<okio.IOException> {
                host.atomicMove(missing, target, replaceExisting = true)
            }
            assertEquals("keep", host.readText(target))

            val source = (scratch / "source.txt").toString()
            host.writeText(source, "new")
            val directory = (scratch / "destination-dir").toString()
            host.createDirectories(directory)
            assertFailsWith<okio.IOException> {
                host.atomicMove(source, directory, replaceExisting = true)
            }
            assertTrue(host.isDirectory(directory))
            assertTrue(host.pathExists(source))
            assertEquals("new", host.readText(source))

            host.atomicMove(source, target, replaceExisting = true)
            assertFalse(host.pathExists(source))
            assertEquals("new", host.readText(target))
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
            assertFailsWith<okio.IOException> { store.delete("directory") }
            assertFailsWith<okio.IOException> { store.write("directory", byteArrayOf(1)) }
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
            assertFailsWith<okio.IOException> { store.mkdirs("a/file/sub") }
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
            val outside = scratch / "outside"
            NodeJsFileSystem.createDirectories(outside)
            val secret = outside / "secret.txt"
            NodeJsFileSystem.write(secret) { writeUtf8("secret") }
            store.writeSymbolicLink("escape", "../outside")

            assertFailsWith<okio.IOException> { store.read("escape/secret.txt") }
            assertFailsWith<okio.IOException> { store.list("escape") }
            assertFailsWith<okio.IOException> {
                store.write("escape/escaped.txt", "nope".encodeToByteArray())
            }
            assertFalse(NodeJsFileSystem.exists(outside / "escaped.txt"))
            assertFailsWith<okio.IOException> { store.createNew("escape/lock", byteArrayOf(1)) }
            assertFailsWith<okio.IOException> { store.mkdirs("escape/dir") }
            assertFailsWith<okio.IOException> { store.write("escape", "nope".encodeToByteArray()) }

            store.write("target.txt", "original".encodeToByteArray())
            store.writeSymbolicLink("link", "target.txt")
            assertFalse(store.isDirectory("link"))
            assertFalse(store.isFile("link"))
            assertFalse(store.isRegularFile("link"))
            assertFailsWith<okio.IOException> { store.write("link", "replacement".encodeToByteArray()) }
            assertEquals("original", store.read("target.txt").decodeToString())

            store.writeSymbolicLink("replace-me", "../elsewhere")
            assertEquals("../elsewhere", store.readSymbolicLink("replace-me"))
            assertEquals(
                "../elsewhere".encodeToByteArray().size.toLong(),
                store.list("").first { it.name == "replace-me" }.size
            )
        }
    }

    private fun withStore(block: (Path, OkioFileStore) -> Unit) {
        val base = NodeFs.mkdtempSync(
            if (NodeOs.tmpdir().endsWith("/") || NodeOs.tmpdir().endsWith("\\")) {
                "${NodeOs.tmpdir()}kgit-js-extra-"
            } else {
                "${NodeOs.tmpdir()}/kgit-js-extra-"
            }
        )
        val scratch = base.toPath()
        try {
            block(scratch, OkioFileStore(NodeJsFileSystem, (scratch / "store").toString()))
        } finally {
            NodeJsFileSystem.deleteRecursively(scratch, mustExist = false)
        }
    }
}
