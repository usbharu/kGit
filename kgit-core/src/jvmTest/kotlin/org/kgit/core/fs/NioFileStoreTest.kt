package org.kgit.core.fs

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@MutationTest
class NioFileStoreTest : FileStoreContractTest() {
    private val temporaryDirectories = mutableListOf<Path>()

    override fun newStore(): FileStore {
        val directory = Files.createTempDirectory("kgit-nio-store-")
        temporaryDirectories.add(directory)
        return NioFileStore(directory)
    }

    override fun supportsSymbolicLinks(): Boolean = supportsSymlinks()

    override fun supportsExecutableBit(): Boolean =
        "posix" in FileSystems.getDefault().supportedFileAttributeViews()

    @AfterEach
    fun cleanUp() {
        for (directory in temporaryDirectories) {
            deleteRecursively(directory)
        }
        temporaryDirectories.clear()
    }

    @Test
    fun executableBitIsAppliedOnPosixFilesystems() {
        assumeTrue(
            "posix" in FileSystems.getDefault().supportedFileAttributeViews(),
            "POSIX permissions are not supported"
        )
        val root = Files.createTempDirectory("kgit-nio-exec-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)

        runUnderTest { store.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true) }
        assertTrue(Files.isExecutable(root.resolve("run.sh")))
        runUnderTest { store.setExecutable("run.sh", false) }
        assertFalse(Files.isExecutable(root.resolve("run.sh")))
        runUnderTest { store.setExecutable("run.sh", true) }
        assertTrue(Files.isExecutable(root.resolve("run.sh")))
    }

    @Test
    fun writesAndCreatesRespectProcessUmaskForPlainAndExecutableFiles() {
        assumeTrue(
            "posix" in FileSystems.getDefault().supportedFileAttributeViews(),
            "POSIX permissions are not supported"
        )
        assumeTrue(java.io.File.separatorChar == '/', "setting umask requires a POSIX shell")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("java.class.path")
        val expectations = listOf(
            // umask to plain write, executable write, executable createNew
            "022" to listOf("rw-r--r--", "rwxr--r--", "rwxr--r--"),
            "077" to listOf("rw-------", "rwx------", "rwx------")
        )
        for ((mask, expected) in expectations) {
            val root = Files.createTempDirectory("kgit-nio-umask-$mask-")
            temporaryDirectories.add(root)
            val process = ProcessBuilder(
                "sh",
                "-c",
                "umask $mask; exec \"$java\" -cp \"$classpath\" " +
                    "org.kgit.core.fs.NioFileStoreUmaskProbe \"$root\""
            ).redirectErrorStream(true).start()
            process.outputStream.close()
            val output = process.inputStream.readBytes().decodeToString()
            val exitCode = process.waitFor()
            assertEquals(0, exitCode, output)
            assertEquals(expected, output.lines().filter { it.isNotEmpty() }, "umask $mask")
        }
    }

    @Test
    fun setExecutablePreservesExistingGroupAndOtherPermissions() {
        assumeTrue(
            "posix" in FileSystems.getDefault().supportedFileAttributeViews(),
            "POSIX permissions are not supported"
        )
        val root = Files.createTempDirectory("kgit-nio-exec-preserve-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)
        runUnderTest {
            store.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = false)
        }
        val path = root.resolve("run.sh")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r-----"))

        runUnderTest { store.setExecutable("run.sh", true) }
        assertEquals(
            "rwxr-----",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
        )
        runUnderTest { store.setExecutable("run.sh", false) }
        assertEquals(
            "rw-r-----",
            PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
        )
    }

    @Test
    fun writeRefusesSymbolicLinksThatEscapeTheRoot() {
        assumeTrue(supportsSymlinks(), "symbolic links are not supported")
        val root = Files.createTempDirectory("kgit-nio-symlink-root-")
        val outside = Files.createTempDirectory("kgit-nio-symlink-outside-")
        temporaryDirectories.add(root)
        temporaryDirectories.add(outside)
        val store = NioFileStore(root)

        Files.createSymbolicLink(root.resolve("escape"), outside)
        assertFailsWith<IOException> {
            runUnderTest { store.write("escape/planted", "bad".encodeToByteArray()) }
        }
        assertFalse(Files.exists(outside.resolve("planted")))

        Files.writeString(outside.resolve("victim"), "keep me")
        assertFailsWith<IOException> {
            runUnderTest { store.delete("escape/victim") }
        }
        assertTrue(Files.exists(outside.resolve("victim")))
        assertFailsWith<IOException> {
            runUnderTest { store.list("escape") }
        }

        Files.writeString(outside.resolve("target"), "outside")
        Files.createSymbolicLink(root.resolve("link"), outside.resolve("target"))
        assertFailsWith<IOException> {
            runUnderTest { store.write("link", "overwrite".encodeToByteArray()) }
        }
        assertEquals("outside", Files.readString(outside.resolve("target")))
    }

    @Test
    fun symbolicLinkByteApisPreserveRawTargets() {
        assumeTrue(supportsSymlinks(), "symbolic links are not supported")
        assumeTrue(java.io.File.separatorChar == '/', "raw link targets require POSIX")
        val root = Files.createTempDirectory("kgit-nio-raw-link-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)

        val raw = byteArrayOf(0xFF.toByte())
        runUnderTest { store.writeSymbolicLinkBytes("raw", raw) }
        assertContentEquals(raw, runUnderTest { store.readSymbolicLinkBytes("raw") })
        assertEquals(1L, runUnderTest { store.size("raw") })
        assertFalse(runUnderTest { store.isRegularFile("raw") })
        val rawInfo = runUnderTest { store.list("") }.first { it.name == "raw" }
        assertTrue(rawInfo.isSymbolicLink)
        assertFalse(rawInfo.isRegularFile)
        assertEquals(1L, rawInfo.size)

        // Dot segments are part of the stored target and must not be normalized.
        val dotted = "a/../b".encodeToByteArray()
        runUnderTest { store.writeSymbolicLinkBytes("dotted", dotted) }
        assertContentEquals(dotted, runUnderTest { store.readSymbolicLinkBytes("dotted") })

        val mixed = byteArrayOf('d'.code.toByte(), 0xFF.toByte(), '/'.code.toByte(), 0xFE.toByte())
        runUnderTest { store.writeSymbolicLinkBytes("mixed", mixed) }
        assertContentEquals(mixed, runUnderTest { store.readSymbolicLinkBytes("mixed") })

        val absolute = byteArrayOf('/'.code.toByte(), 't'.code.toByte(), 0xFF.toByte())
        runUnderTest { store.writeSymbolicLinkBytes("absolute", absolute) }
        assertContentEquals(absolute, runUnderTest { store.readSymbolicLinkBytes("absolute") })
    }

    @Test
    fun symbolicLinkTargetsForExistingDirectoriesKeepTheirExactBytes() {
        assumeTrue(supportsSymlinks(), "symbolic links are not supported")
        assumeTrue(java.io.File.separatorChar == '/', "raw link targets require POSIX")
        val root = Files.createTempDirectory("kgit-nio-directory-link-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)
        store.mkdirs("d")
        store.mkdirs("sub")
        Files.createSymbolicLink(root.resolve("linkD"), Path.of("d"))
        Files.createSymbolicLink(root.resolve("linkDot"), Path.of("."))
        Files.createSymbolicLink(root.resolve("sub/linkUp"), Path.of("../d"))
        Files.createSymbolicLink(root.resolve("linkAbsolute"), root.resolve("d"))

        // NIO adds a trailing slash to the URI of an existing directory. The
        // link must still read back as the exact target Git recorded.
        assertContentEquals("d".encodeToByteArray(), runUnderTest { store.readSymbolicLinkBytes("linkD") })
        assertEquals("d", runUnderTest { store.readSymbolicLink("linkD") })
        assertContentEquals(".".encodeToByteArray(), runUnderTest { store.readSymbolicLinkBytes("linkDot") })
        assertContentEquals(
            "../d".encodeToByteArray(),
            runUnderTest { store.readSymbolicLinkBytes("sub/linkUp") }
        )
        assertContentEquals(
            root.resolve("d").toString().encodeToByteArray(),
            runUnderTest { store.readSymbolicLinkBytes("linkAbsolute") }
        )
    }

    @Test
    fun readsThroughSymlinksInsideTheRoot() {
        assumeTrue(supportsSymlinks(), "symbolic links are not supported")
        val root = Files.createTempDirectory("kgit-nio-symlink-inside-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)
        store.write("real", "content".encodeToByteArray())
        Files.createSymbolicLink(root.resolve("alias"), root.resolve("real"))
        assertContentEquals("content".encodeToByteArray(), runUnderTest { store.read("alias") })
    }

    @Test
    fun listDoesNotReportFifosAsRegularFiles() {
        assumeTrue(java.io.File.separatorChar == '/', "FIFOs require POSIX")
        val root = Files.createTempDirectory("kgit-nio-fifo-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)
        val fifo = root.resolve("pipe")
        val process = try {
            ProcessBuilder("mkfifo", fifo.toString()).redirectErrorStream(true).start()
        } catch (exception: Exception) {
            assumeTrue(false, "mkfifo is not available: ${exception.message}")
            return
        }
        val output = process.inputStream.readBytes().decodeToString()
        assumeTrue(process.waitFor() == 0, "mkfifo failed: $output")

        val info = runUnderTest { store.list("") }.single()
        assertEquals("pipe", info.name)
        assertFalse(info.isDirectory)
        assertFalse(info.isSymbolicLink)
        assertFalse(info.isRegularFile)
        assertFalse(runUnderTest { store.isRegularFile("pipe") })
        assertFalse(runUnderTest { store.isFile("pipe") })
    }

    @Test
    fun listReportsNestedDirectoriesAndSizes() {
        val root = Files.createTempDirectory("kgit-nio-list-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)
        store.write("dir/a", byteArrayOf(1, 2, 3))
        store.write("dir/b", byteArrayOf(4))
        store.mkdirs("dir/empty")

        val entries = runUnderTest { store.list("dir") }
        assertEquals(listOf("a", "b", "empty"), entries.map { it.name })
        assertEquals(3L, entries.first { it.name == "a" }.size)
        assertEquals(0L, entries.first { it.name == "empty" }.size)
        assertTrue(entries.first { it.name == "empty" }.isDirectory)
    }

    @Test
    fun readLimitedStopsOneByteBeyondTheLimitWithoutReadingTheRest() {
        val root = Files.createTempDirectory("kgit-nio-limited-")
        temporaryDirectories.add(root)
        val store = NioFileStore(root)
        store.write("large", ByteArray(100_000) { (it * 17).toByte() })

        val failure = assertFailsWith<FileTooLargeException> {
            runUnderTest { store.readLimited("large", 4096) }
        }
        assertEquals(4097L, failure.size, "the reader must stop at maxBytes + 1")
        assertEquals(4096L, failure.maxBytes)
    }

    private fun supportsSymlinks(): Boolean = try {
        val probe = Files.createTempDirectory("kgit-symlink-probe-")
        try {
            Files.createSymbolicLink(probe.resolve("link"), probe.resolve("target"))
            true
        } finally {
            deleteRecursively(probe)
        }
    } catch (_: Exception) {
        false
    }

    private fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }
}

/** Child-process entry point so tests can exercise different process umasks. */
object NioFileStoreUmaskProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        val root = Path.of(args[0])
        val store = NioFileStore(root)
        store.write("plain.txt", "plain\n".encodeToByteArray(), executable = false)
        store.write("run.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        store.createNew("created.sh", "#!/bin/sh\n".encodeToByteArray(), executable = true)
        for (name in listOf("plain.txt", "run.sh", "created.sh")) {
            println(PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve(name))))
        }
    }
}
