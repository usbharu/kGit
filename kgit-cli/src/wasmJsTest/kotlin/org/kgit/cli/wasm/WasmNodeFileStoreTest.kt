@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package org.kgit.cli.wasm

import org.kgit.cli.fs.HostPath
import org.kgit.cli.fs.platformIsExecutable
import org.kgit.cli.fs.platformSetExecutable
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Contract exercise for the wasmJs Node filesystem backend.
 *
 * The same operations are covered for Okio on JS/Native. Keeping this test in
 * wasmJsTest verifies that the Node `fs` interop (base64 payloads, lstat
 * metadata, exclusive create, rename, chmod and symlinks) actually behaves like
 * the common [org.kgit.core.fs.FileStore] contract.
 */
class WasmNodeFileStoreTest {
    private val windows = nodePlatform() == "win32"

    @Test
    fun fileStoreContract() {
        val scratch = wasmTestTempRoot("kgit-wasm-store-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            val store = WasmNodeFileStore(root)
            assertEquals(root, store.rootPath)

            // Basic write/read, binary safety, listing, sizes and timestamps.
            val binary = byteArrayOf(0, 1, 2, 10, 13, 127, -1, -128)
            store.write("dir/hello.bin", binary)
            assertTrue(store.exists("dir/hello.bin"))
            assertTrue(store.isFile("dir/hello.bin"))
            assertTrue(store.isRegularFile("dir/hello.bin"))
            assertFalse(store.isRegularFile("dir"))
            assertFalse(store.isDirectory("dir/hello.bin"))
            assertFalse(store.isSymbolicLink("dir/hello.bin"))
            assertEquals(binary.toList(), store.read("dir/hello.bin").toList())
            assertEquals(8L, store.size("dir/hello.bin"))
            assertEquals(0L, store.size("dir"))
            assertEquals(listOf("hello.bin"), store.list("dir").map { it.name })
            assertTrue(store.lastModified("dir/hello.bin") >= 0L)

            // Unicode names survive base64 encode/decode; POSIX control
            // characters are covered when the host filesystem allows them.
            store.write("dir/café.txt", "unicode\n".encodeToByteArray())
            if (!windows) store.write("dir/line\nbreak.txt", "odd\n".encodeToByteArray())
            val names = store.list("dir").map { it.name }
            assertTrue(names.contains("café.txt"))
            if (!windows) assertTrue(names.contains("line\nbreak.txt"))
            val binaryInfo = store.list("dir").first { it.name == "hello.bin" }
            assertEquals(8L, binaryInfo.size)
            assertTrue(binaryInfo.lastModified >= 0L)
            assertFalse(binaryInfo.isDirectory)

            // Ranged and bounded reads reject out-of-range requests.
            store.write("range.txt", "hello\n".encodeToByteArray())
            assertEquals("ell", store.readRange("range.txt", 1, 3).decodeToString())
            assertEquals(ByteArray(0).toList(), store.readRange("range.txt", 6, 0).toList())
            assertFailsWith<IllegalArgumentException> {
                store.readRange("range.txt", 5, 2)
            }
            assertEquals("hello\n", store.readLimited("range.txt", 6).decodeToString())
            assertFailsWith<FileTooLargeException> {
                store.readLimited("range.txt", 5)
            }
            assertFailsWith<NoSuchFileException> { store.read("missing.txt") }
            assertFailsWith<NoSuchFileException> { store.readRange("missing.txt", 0, 1) }
            assertFailsWith<NoSuchFileException> { store.readLimited("missing.txt", 1) }

            // Exclusive create is the lock primitive.
            assertTrue(store.createNew("lock", "first".encodeToByteArray()))
            assertFalse(store.createNew("lock", "second".encodeToByteArray()))
            assertEquals("first", store.read("lock").decodeToString())

            // Atomic writes leave no temporary file behind.
            store.write("atomic.txt", "old".encodeToByteArray())
            store.write("atomic.txt", "new".encodeToByteArray())
            assertEquals("new", store.read("atomic.txt").decodeToString())
            assertTrue(store.list("").none { it.name.startsWith(".kgit-") })

            // Move replaces an existing file and creates destination parents.
            store.write("moved/old.txt", "old".encodeToByteArray())
            store.move("moved/old.txt", "moved/new/deep.txt")
            assertFalse(store.exists("moved/old.txt"))
            assertEquals("old", store.read("moved/new/deep.txt").decodeToString())
            store.write("moved/replacement.txt", "replacement".encodeToByteArray())
            store.move("moved/replacement.txt", "moved/new/deep.txt")
            assertFalse(store.exists("moved/replacement.txt"))
            assertEquals("replacement", store.read("moved/new/deep.txt").decodeToString())

            // Directory operations, recursive delete and file delete.
            store.mkdirs("a/b/c")
            assertTrue(store.isDirectory("a/b/c"))
            store.write("a/b/c/file.txt", byteArrayOf(1, 2, 3))
            assertEquals(listOf("file.txt"), store.list("a/b/c").map { it.name })
            store.delete("a/b/c/file.txt")
            assertFalse(store.exists("a/b/c/file.txt"))
            assertFailsWith<NoSuchFileException> { store.delete("a/b/c/file.txt") }
            store.deleteRecursively("a")
            assertFalse(store.exists("a"))
            store.deleteRecursively("a")

            // Path traversal is rejected before touching the filesystem.
            assertFailsWith<IllegalArgumentException> {
                store.write("../escape.txt", byteArrayOf(1))
            }
            assertFailsWith<IllegalArgumentException> {
                store.read("/absolute.txt")
            }
            assertFailsWith<IllegalArgumentException> { store.exists("bad\u0000name") }

            if (!windows) {
                store.write("script.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
                assertTrue(store.isExecutable("script.sh"))
                store.setExecutable("script.sh", false)
                assertFalse(store.isExecutable("script.sh"))
                store.setExecutable("script.sh", true)
                assertTrue(store.isExecutable("script.sh"))
            }

            if (!windows) {
                store.write("target.txt", "target-content".encodeToByteArray())
                store.writeSymbolicLink("link.txt", "target.txt")
                assertTrue(store.isSymbolicLink("link.txt"))
                assertFalse(store.isDirectory("link.txt"))
                assertFalse(store.isFile("link.txt"))
                assertFalse(store.isRegularFile("link.txt"))
                assertEquals("target.txt", store.readSymbolicLink("link.txt"))

                val rawTarget = byteArrayOf(0xFF.toByte())
                store.writeSymbolicLinkBytes("raw-link", rawTarget)
                assertContentEquals(rawTarget, store.readSymbolicLinkBytes("raw-link"))
                assertEquals(1L, store.size("raw-link"))
                val rawListed = store.list("").first { it.name == "raw-link" }
                assertTrue(rawListed.isSymbolicLink)
                assertFalse(rawListed.isRegularFile)
                assertEquals("target-content", store.read("link.txt").decodeToString())
                val listed = store.list("").associateBy { it.name }
                assertTrue(listed.getValue("link.txt").isSymbolicLink)
                assertFalse(listed.getValue("link.txt").isDirectory)

                // Writes may not escape the root through a symlink.
                val outside = HostPath.resolve(scratch, "outside", windows)
                decodeNodeUnit(outside, nodeMkdirs(outside))
                store.writeSymbolicLink("escape", "../outside")
                assertFailsWith<NodeFileSystemException> {
                    store.write("escape/escaped.txt", "nope".encodeToByteArray())
                }
                val escaped = HostPath.resolve(outside, "escaped.txt", windows)
                assertTrue(decodeNodeMetadataOrNull(escaped, nodeLstat(escaped)) == null)

                // Replacing a link is allowed even when the old target pointed
                // outside the store; the link itself is deleted, not followed.
                store.writeSymbolicLink("escape", "target.txt")
                assertEquals("target.txt", store.readSymbolicLink("escape"))

                // Dangling links outside the store fail closed instead of
                // being treated as an inside path.
                store.writeSymbolicLink("dangling", "../missing-outside")
                assertFailsWith<NodeFileSystemException> {
                    store.write("dangling/file.txt", "nope".encodeToByteArray())
                }
            }

            // Re-opening an existing root is allowed.
            val reopened = WasmNodeFileStore(root)
            assertEquals(root, reopened.rootPath)
            assertTrue(reopened.exists("dir/hello.bin"))
        } finally {
            wasmTestCleanup(scratch)
        }
    }

    @Test
    fun failedMoveKeepsTheExistingDestination() {
        val scratch = wasmTestTempRoot("kgit-wasm-move-failure-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            val store = WasmNodeFileStore(root)
            store.write("existing.txt", "keep".encodeToByteArray())
            val existing = HostPath.resolve(root, "existing.txt", windows)
            val missing = HostPath.resolve(root, "missing.txt", windows)

            // A missing source must not delete an existing file destination.
            val missingFileResult = nodeMove(missing, existing, replaceExisting = true)
            assertTrue(missingFileResult.startsWith("E|"), missingFileResult)
            assertEquals("keep", store.read("existing.txt").decodeToString())

            // Nor may it delete an existing empty directory destination.
            store.mkdirs("empty-dest")
            val emptyDest = HostPath.resolve(root, "empty-dest", windows)
            val missingDirResult = nodeMove(missing, emptyDest, replaceExisting = true)
            assertTrue(missingDirResult.startsWith("E|"), missingDirResult)
            assertTrue(store.isDirectory("empty-dest"))

            // A non-empty destination directory must be preserved as well.
            store.write("source.txt", "source".encodeToByteArray())
            store.mkdirs("nonempty-dest")
            store.write("nonempty-dest/child.txt", "child".encodeToByteArray())
            val source = HostPath.resolve(root, "source.txt", windows)
            val nonEmptyDest = HostPath.resolve(root, "nonempty-dest", windows)
            val nonEmptyResult = nodeMove(source, nonEmptyDest, replaceExisting = true)
            assertTrue(nonEmptyResult.startsWith("E|"), nonEmptyResult)
            assertTrue(store.isDirectory("nonempty-dest"))
            assertEquals("child", store.read("nonempty-dest/child.txt").decodeToString())
            assertEquals("source", store.read("source.txt").decodeToString())

            if (!windows) {
                // A permission failure is not a destination conflict. The
                // fallback must not unlink the existing destination.
                store.write("locked/source.txt", "locked-source".encodeToByteArray())
                store.write("locked-target.txt", "locked-target".encodeToByteArray())
                val lockedDir = HostPath.resolve(root, "locked", windows)
                val lockedSource = HostPath.resolve(lockedDir, "source.txt", windows)
                val lockedTarget = HostPath.resolve(root, "locked-target.txt", windows)
                wasmTestChmod(lockedDir, 0x16D) // 0o555
                try {
                    val lockedResult = nodeMove(lockedSource, lockedTarget, replaceExisting = true)
                    assertTrue(lockedResult.startsWith("E|"), lockedResult)
                    assertEquals("locked-target", store.read("locked-target.txt").decodeToString())
                    assertEquals("locked-source", store.read("locked/source.txt").decodeToString())
                } finally {
                    wasmTestChmod(lockedDir, 0x1ED) // 0o755
                }
            }
        } finally {
            wasmTestCleanup(scratch)
        }
    }

    @Test
    fun readLimitedAcceptsTheExactLimitAndRejectsOneExtraByte() {
        val scratch = wasmTestTempRoot("kgit-wasm-limited-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            val store = WasmNodeFileStore(root)
            // Cross a read chunk boundary while staying exact at the limit.
            val data = ByteArray(64 * 1024 + 37) { index -> (index * 31).toByte() }
            store.write("bounded.bin", data)
            val path = HostPath.resolve(root, "bounded.bin", windows)

            assertContentEquals(data, store.readLimited("bounded.bin", data.size.toLong()))

            val failure = assertFailsWith<FileTooLargeException> {
                store.readLimited("bounded.bin", data.size.toLong() - 1)
            }
            assertEquals(data.size.toLong(), failure.size)
            assertEquals(data.size.toLong() - 1, failure.maxBytes)

            // One byte over the limit must be rejected with exactly the
            // observed size, without reading the rest of the file.
            val encoded = nodeReadFileLimited(path, (data.size - 1).toString())
            assertTrue(encoded.startsWith("E|ETOOLARGE|"), encoded)
            assertEquals(
                data.size.toLong(),
                encoded.substringAfter("E|ETOOLARGE|").toLong()
            )
        } finally {
            wasmTestCleanup(scratch)
        }
    }

    @Test
    fun initFollowsSymlinkedGitDirectoryAndRejectsInvalidLinks() {
        if (windows) return
        val scratch = wasmTestTempRoot("kgit-wasm-gitlink-")
        try {
            val work = HostPath.resolve(scratch, "work", windows)
            val realGit = HostPath.resolve(scratch, "real-git", windows)
            val workStore = WasmNodeFileStore(work)
            val realStore = WasmNodeFileStore(realGit)
            realStore.write("HEAD", "ref: refs/heads/main\n".encodeToByteArray())
            workStore.writeSymbolicLink(".git", "../real-git")

            val linked = WasmNodeFileStore(HostPath.resolve(work, ".git", windows))
            assertEquals("ref: refs/heads/main\n", linked.read("HEAD").decodeToString())
            linked.write("extra", "written-through-link".encodeToByteArray())
            assertEquals("written-through-link", realStore.read("extra").decodeToString())

            workStore.writeSymbolicLink("dangling", "../missing-git")
            assertFailsWith<IllegalArgumentException> {
                WasmNodeFileStore(HostPath.resolve(work, "dangling", windows))
            }

            realStore.write("not-a-dir", "file".encodeToByteArray())
            workStore.writeSymbolicLink("file-link", "../real-git/not-a-dir")
            assertFailsWith<IllegalArgumentException> {
                WasmNodeFileStore(HostPath.resolve(work, "file-link", windows))
            }
        } finally {
            wasmTestCleanup(scratch)
        }
    }

    @Test
    fun setExecutableValidatesTheTargetBeforePlatformHandling() {
        val scratch = wasmTestTempRoot("kgit-wasm-exec-contract-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            val store = WasmNodeFileStore(root)

            assertFailsWith<NoSuchFileException> {
                store.setExecutable("missing.sh", true)
            }
            store.mkdirs("dir")
            assertFailsWith<IllegalArgumentException> {
                store.setExecutable("dir", true)
            }
            if (!windows) {
                store.write("target.txt", "target".encodeToByteArray())
                store.writeSymbolicLink("link.txt", "target.txt")
                assertFailsWith<IllegalArgumentException> {
                    store.setExecutable("link.txt", true)
                }
            }
        } finally {
            wasmTestCleanup(scratch)
        }
    }

    @Test
    fun executableWritesRespectUmaskAndPreserveExistingBits() {
        if (windows) return
        val scratch = wasmTestTempRoot("kgit-wasm-exec-mode-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            val store = WasmNodeFileStore(root)
            val umask = wasmTestUmask()
            val expectedPlain = 0x1B6 and umask.inv() // 0o666 & ~umask
            val expectedWritten = expectedPlain or 0x40 // executable adds 0o100

            store.write("plain.txt", "plain\n".encodeToByteArray())
            assertEquals(
                expectedPlain,
                wasmTestStatMode(HostPath.resolve(root, "plain.txt", windows))
            )
            assertTrue(store.createNew("plain-created.txt", "plain\n".encodeToByteArray()))
            assertEquals(
                expectedPlain,
                wasmTestStatMode(HostPath.resolve(root, "plain-created.txt", windows))
            )

            store.write("new.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
            val writtenPath = HostPath.resolve(root, "new.sh", windows)
            assertEquals(expectedWritten, wasmTestStatMode(writtenPath))

            assertTrue(
                store.createNew("created.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
            )
            val createdPath = HostPath.resolve(root, "created.sh", windows)
            assertEquals(expectedWritten, wasmTestStatMode(createdPath))

            store.write("existing.sh", "#!/bin/sh\n".encodeToByteArray())
            val existingPath = HostPath.resolve(root, "existing.sh", windows)
            wasmTestChmod(existingPath, 0x180) // 0o600: no group/other bits
            store.setExecutable("existing.sh", true)
            assertEquals(0x1C0, wasmTestStatMode(existingPath)) // 0o700
            platformSetExecutable(existingPath, false)
            assertEquals(0x180, wasmTestStatMode(existingPath))
        } finally {
            wasmTestCleanup(scratch)
        }
    }

    @Test
    fun executableCheckUsesOwnerExecuteBitOnly() {
        if (windows) return
        val scratch = wasmTestTempRoot("kgit-wasm-exec-")
        try {
            val root = HostPath.resolve(scratch, "store", windows)
            val store = WasmNodeFileStore(root)
            val path = HostPath.resolve(root, "mode.sh", windows)
            store.write("mode.sh", "#!/bin/sh\n".encodeToByteArray())

            // Group execute alone is not an executable file for git/kGit.
            wasmTestChmod(path, 0x8)
            assertFalse(store.isExecutable("mode.sh"))
            assertFalse(platformIsExecutable(path))

            // Owner execute is the single bit that counts.
            wasmTestChmod(path, 0x40)
            assertTrue(store.isExecutable("mode.sh"))
            assertTrue(platformIsExecutable(path))
        } finally {
            wasmTestCleanup(scratch)
        }
    }
}

@JsFun(
    """(path, mode) => {
        try {
            const fs = process.getBuiltinModule('fs');
            fs.chmodSync(path, mode);
            return 'K';
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
private external fun wasmTestChmod(path: String, mode: Int): String

@JsFun(
    """(path) => {
        try {
            const fs = process.getBuiltinModule('fs');
            return 'M|' + (fs.statSync(path).mode & 0o7777);
        } catch (e) {
            return 'E|' + ((e && e.code) || 'EIO') + '|' + String((e && e.message) || e);
        }
    }"""
)
private external fun wasmTestStatModeEncoded(path: String): String

private fun wasmTestStatMode(path: String): Int {
    val encoded = wasmTestStatModeEncoded(path)
    require(encoded.startsWith("M|")) { "could not stat $path: $encoded" }
    return encoded.substringAfter("M|").toInt()
}

@JsFun(
    "() => process.umask()"
)
private external fun wasmTestUmask(): Int
