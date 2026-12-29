package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.kgit.core.fs.NioFileStore
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression coverage for entries that are not regular files: Git ignores
 * untracked FIFOs and sockets, reports tracked ones as modified, and never
 * blocks reading them. kGit must do the same on a POSIX host.
 */
class CliNonRegularFileInteropTest {
    private fun requirePosixHost() {
        requireGit()
        assumeTrue(File.separatorChar == '/', "POSIX filesystem required")
        assumeTrue(
            "posix" in FileSystems.getDefault().supportedFileAttributeViews(),
            "POSIX permissions required"
        )
    }

    private fun createFifo(path: Path) {
        val process = try {
            ProcessBuilder("mkfifo", path.toString()).redirectErrorStream(true).start()
        } catch (exception: Exception) {
            assumeTrue(false, "mkfifo is not available: ${exception.message}")
            return
        }
        val output = process.inputStream.readBytes().decodeToString()
        val exit = process.waitFor()
        assumeTrue(exit == 0, "mkfifo failed with $exit: $output")
    }

    private fun assertNoIndexLock(repo: Path) {
        assertFalse(
            Files.exists(repo.resolve(".git/index.lock")),
            "a failed or interrupted command left .git/index.lock behind"
        )
    }

    @Test
    fun untrackedFifoAndSocketAreInvisibleToStatusAndAdd() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo)
            createFifo(repo.resolve("pipe"))
            val socketPath = repo.resolve("sock")
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.bind(UnixDomainSocketAddress.of(socketPath))

                val gitStatus = runGit(repo, "status", "--porcelain")
                val kgStatus = runKg(repo, "status", "--porcelain")
                assertEquals(0, gitStatus.exitCode, gitStatus.stderr)
                assertEquals(0, kgStatus.exitCode, kgStatus.stderr)
                assertEquals("", gitStatus.stdoutText())
                assertEquals(gitStatus.stdoutText(), kgStatus.stdoutText())

                assertEquals(0, runKg(repo, "add", "pipe").exitCode)
                assertEquals(0, runKg(repo, "add", "sock").exitCode)
                assertEquals(0, runKg(repo, "add", ".").exitCode)
                assertNoIndexLock(repo)

                assertEquals("", runGit(repo, "status", "--porcelain").stdoutText())
                assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())
            }
        }
    }

    @Test
    fun trackedFileReplacedByFifoMatchesGitStatusWithoutBlocking() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo, fileName = "tracked.txt")
            Files.delete(repo.resolve("tracked.txt"))
            createFifo(repo.resolve("tracked.txt"))

            val expected = runGit(repo, "status", "--porcelain")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(" M tracked.txt\n", expected.stdoutText())

            val actual = assertTimeoutPreemptively<CliResult>(Duration.ofSeconds(20)) {
                runKg(repo, "status", "--porcelain")
            }
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertNoIndexLock(repo)
        }
    }

    @Test
    fun checkoutForceReplacesDirectoryContainingFifoWithoutBlocking() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("d"))
            Files.writeString(repo.resolve("d/inner.txt"), "directory\n")
            git(repo, "add", "d")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "directory")

            git(repo, "checkout", "-q", "-b", "file")
            git(repo, "rm", "-q", "-r", "d")
            Files.writeString(repo.resolve("d"), "file\n")
            git(repo, "add", "d")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "file")

            git(repo, "checkout", "-q", "main")
            createFifo(repo.resolve("d/pipe"))

            val checkout = assertTimeoutPreemptively<CliResult>(Duration.ofSeconds(20)) {
                runKg(repo, "checkout", "-f", "file")
            }
            assertEquals(0, checkout.exitCode, checkout.stderr)
            assertTrue(Files.isRegularFile(repo.resolve("d")))
            assertEquals("file\n", Files.readString(repo.resolve("d")))
            assertNoIndexLock(repo)
            assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())
        }
    }

    @Test
    fun unreadableTrackedFileIsReportedModifiedInsteadOfFatal() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            git(repo, "config", "core.filemode", "true")
            commitFile(repo, fileName = "locked.txt")
            val locked = repo.resolve("locked.txt")
            try {
                Files.setPosixFilePermissions(locked, emptySet())
                assumeTrue(!Files.isReadable(locked), "the current user can still read mode 000")

                val expected = runGit(repo, "status", "--porcelain")
                val actual = runKg(repo, "status", "--porcelain")
                assertEquals(0, expected.exitCode, expected.stderr)
                assertEquals(0, actual.exitCode, actual.stderr)
                assertEquals(expected.stdoutText(), actual.stdoutText())
                assertEquals(" M locked.txt\n", actual.stdoutText())
                assertNoIndexLock(repo)
            } finally {
                Files.setPosixFilePermissions(
                    locked,
                    PosixFilePermissions.fromString("rw-r--r--")
                )
            }
        }
    }

    @Test
    fun unreadableUntrackedDirectoryDoesNotAbortStatusOrAdd() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo)
            val secret = repo.resolve("secret")
            Files.createDirectories(secret)
            Files.writeString(secret.resolve("hidden.txt"), "hidden\n")
            try {
                Files.setPosixFilePermissions(secret, emptySet())
                assumeTrue(
                    !Files.isReadable(secret),
                    "the current user can still read mode 000"
                )

                val status = runKg(repo, "status", "--porcelain")
                assertEquals(0, status.exitCode, status.stderr)
                assertEquals("", status.stdoutText())

                val add = runKg(repo, "add", ".")
                assertEquals(0, add.exitCode, add.stderr)
                assertNoIndexLock(repo)
            } finally {
                Files.setPosixFilePermissions(
                    secret,
                    PosixFilePermissions.fromString("rwxr-xr-x")
                )
            }
        }
    }

    @Test
    fun resetHardOverwritesAnUnreadableTrackedFile() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo, fileName = "reset.txt", contents = "committed\n")
            val file = repo.resolve("reset.txt")
            Files.writeString(file, "local\n")
            try {
                Files.setPosixFilePermissions(file, emptySet())
                assumeTrue(!Files.isReadable(file), "the current user can still read mode 000")

                val reset = runKg(repo, "reset", "--hard")
                assertEquals(0, reset.exitCode, reset.stderr)
                assertEquals("committed\n", Files.readString(file))
                assertNoIndexLock(repo)
            } finally {
                if (Files.exists(file)) {
                    Files.setPosixFilePermissions(
                        file,
                        PosixFilePermissions.fromString("rw-r--r--")
                    )
                }
            }
        }
    }

    @Test
    fun checkoutOfATrackedFifoRefusesWithoutBlocking() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo, fileName = "tracked.txt", contents = "base\n")
            git(repo, "checkout", "-q", "-b", "other")
            Files.writeString(repo.resolve("tracked.txt"), "other\n")
            git(repo, "add", "tracked.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "other")
            git(repo, "checkout", "-q", "main")
            Files.delete(repo.resolve("tracked.txt"))
            createFifo(repo.resolve("tracked.txt"))

            val expected = runGit(repo, "checkout", "other")
            assertEquals(1, expected.exitCode, expected.stderr)
            val actual = assertTimeoutPreemptively<CliResult>(Duration.ofSeconds(20)) {
                runKg(repo, "checkout", "other")
            }
            assertEquals(1, actual.exitCode, actual.stderr)
            assertTrue(
                actual.stderr.contains("local changes") ||
                    actual.stderr.contains("would be overwritten"),
                actual.stderr
            )
            assertFalse(Files.isRegularFile(repo.resolve("tracked.txt")))
            assertNoIndexLock(repo)
        }
    }

    @Test
    fun diffOnTrackedFifoFailsWithoutBlocking() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo, fileName = "tracked.txt", contents = "base\n")
            Files.delete(repo.resolve("tracked.txt"))
            createFifo(repo.resolve("tracked.txt"))

            for (args in listOf(listOf("diff"), listOf("diff", "HEAD"))) {
                val expected = runGit(repo, *args.toTypedArray())
                assertEquals(128, expected.exitCode, expected.stderr)
                assertTrue(
                    "unsupported file type" in expected.stderr,
                    expected.stderr
                )
                val actual = assertTimeoutPreemptively<CliResult>(Duration.ofSeconds(20)) {
                    runKg(repo, *args.toTypedArray())
                }
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
                assertTrue(
                    "error: tracked.txt: unsupported file type" in actual.stderr,
                    actual.stderr
                )
                assertNoIndexLock(repo)
                assertFalse(Files.isRegularFile(repo.resolve("tracked.txt")))
            }
        }
    }

    @Test
    fun rawSymlinkTargetSurvivesStatusAndAdd() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            val raw = byteArrayOf(0xFF.toByte())
            NioFileStore(repo).writeSymbolicLinkBytes("link", raw)
            git(repo, "add", "link")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "raw link")

            val blobBefore = git(repo, "rev-parse", ":link").trim()
            assertContentEquals(raw, runGit(repo, "cat-file", "blob", ":link").stdout)

            val status = runKg(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())

            val add = runKg(repo, "add", "link")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals(blobBefore, git(repo, "rev-parse", ":link").trim())
            assertContentEquals(
                raw,
                runGit(repo, "cat-file", "blob", ":link").stdout,
                "add must not rewrite a non-UTF-8 link target through a String"
            )
            assertEquals("", runKg(repo, "status", "--porcelain").stdoutText())
            assertEquals("", runGit(repo, "status", "--porcelain").stdoutText())
            assertNoIndexLock(repo)
        }
    }

    @Test
    fun symlinkTargetsPointingToDirectoriesSurviveStatusAddAndRm() {
        requirePosixHost()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            val absoluteDir = root.resolve("absolute-dir")
            Files.createDirectories(absoluteDir)
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                commitFile(repo)
                Files.createDirectories(repo.resolve("d"))
                Files.createDirectories(repo.resolve("sub"))
                Files.createSymbolicLink(repo.resolve("linkD"), Path.of("d"))
                Files.createSymbolicLink(repo.resolve("linkDot"), Path.of("."))
                Files.createSymbolicLink(repo.resolve("sub/linkUp"), Path.of("../d"))
                Files.createSymbolicLink(repo.resolve("linkAbsolute"), absoluteDir)
            }

            val store = NioFileStore(kgitRepo)
            assertContentEquals("d".encodeToByteArray(), store.readSymbolicLinkBytes("linkD"))
            assertContentEquals(".".encodeToByteArray(), store.readSymbolicLinkBytes("linkDot"))
            assertContentEquals(
                "../d".encodeToByteArray(),
                store.readSymbolicLinkBytes("sub/linkUp")
            )
            assertContentEquals(
                absoluteDir.toString().encodeToByteArray(),
                store.readSymbolicLinkBytes("linkAbsolute")
            )

            val expectedStatus = runGit(gitRepo, "status", "--porcelain")
            val actualStatus = runKg(kgitRepo, "status", "--porcelain")
            assertEquals(expectedStatus.stdoutText(), actualStatus.stdoutText())
            assertFalse(actualStatus.stdoutText().isEmpty())

            val paths = listOf("linkD", "linkDot", "sub/linkUp", "linkAbsolute")
            val expectedAdd = runGit(gitRepo, "add", *paths.toTypedArray())
            val actualAdd = runKg(kgitRepo, "add", *paths.toTypedArray())
            assertEquals(expectedAdd.exitCode, actualAdd.exitCode, actualAdd.stderr)
            assertEquals(
                git(gitRepo, "ls-files", "-s"),
                git(kgitRepo, "ls-files", "-s"),
                "add must store the same symlink blobs and modes as git"
            )
            for ((path, target) in listOf(
                "linkD" to "d",
                "linkDot" to ".",
                "sub/linkUp" to "../d",
                "linkAbsolute" to absoluteDir.toString()
            )) {
                assertEquals(
                    target,
                    git(kgitRepo, "cat-file", "-p", ":$path"),
                    "add stored a corrupted target for $path"
                )
            }
            for (repo in listOf(gitRepo, kgitRepo)) {
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "symlinks")
            }
            assertEquals("", runKg(kgitRepo, "status", "--porcelain").stdoutText())
            assertEquals("", runGit(gitRepo, "status", "--porcelain").stdoutText())

            val expectedRm = runGit(gitRepo, "rm", *paths.toTypedArray())
            val actualRm = runKg(kgitRepo, "rm", *paths.toTypedArray())
            assertEquals(expectedRm.exitCode, actualRm.exitCode, actualRm.stderr)
            assertEquals(
                git(gitRepo, "ls-files"),
                git(kgitRepo, "ls-files")
            )
            for (path in paths) {
                assertFalse(
                    Files.exists(kgitRepo.resolve(path), LinkOption.NOFOLLOW_LINKS),
                    "$path was not removed"
                )
            }
            val expectedRemovedStatus = runGit(gitRepo, "status", "--porcelain")
            val actualRemovedStatus = runKg(kgitRepo, "status", "--porcelain")
            assertEquals(expectedRemovedStatus.stdoutText(), actualRemovedStatus.stdoutText())
            assertTrue(actualRemovedStatus.stdoutText().contains("D  linkD"), actualRemovedStatus.stdoutText())
            assertNoIndexLock(kgitRepo)
        }
    }

    @Test
    fun addingATrackedFifoFailsWithoutDroppingTheIndexEntry() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            commitFile(repo, fileName = "pipe.txt")
            Files.delete(repo.resolve("pipe.txt"))
            createFifo(repo.resolve("pipe.txt"))

            val before = git(repo, "ls-files", "--stage", "pipe.txt")
            val result = runKg(repo, "add", "pipe.txt")
            assertEquals(128, result.exitCode, result.stderr)
            assertTrue(result.stderr.contains("can only add regular files"), result.stderr)
            assertEquals(before, git(repo, "ls-files", "--stage", "pipe.txt"))
            assertNoIndexLock(repo)
        }
    }

    @Test
    fun rawSymlinkTargetSurvivesHardReset() {
        requirePosixHost()
        withTempDir { repo ->
            initGitRepository(repo)
            val raw = byteArrayOf(0xFF.toByte(), 'x'.code.toByte())
            NioFileStore(repo).writeSymbolicLinkBytes("link", raw)
            git(repo, "add", "link")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "raw link")

            Files.delete(repo.resolve("link"))
            val reset = runKg(repo, "reset", "--hard")
            assertEquals(0, reset.exitCode, reset.stderr)
            assertContentEquals(
                raw,
                NioFileStore(repo).readSymbolicLinkBytes("link"),
                "reset --hard must preserve raw link target bytes"
            )
            assertNoIndexLock(repo)
        }
    }
}
