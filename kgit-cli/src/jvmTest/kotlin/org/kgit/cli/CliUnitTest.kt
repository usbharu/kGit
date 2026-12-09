package org.kgit.cli

import org.kgit.VERSION
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliUnitTest {
    @Test
    fun versionAndHelp() {
        withTempDir { directory ->
            val version = runKg(directory, "--version")
            assertEquals(0, version.exitCode)
            assertEquals("kgit version $VERSION\n", version.stdoutText())
            assertEquals("0.1.0", VERSION)
            assertEquals(VERSION, KGIT_VERSION)
            assertEquals("", version.stderr)

            val help = runKg(directory, "--help")
            assertEquals(0, help.exitCode)
            assertTrue(help.stdoutText().contains("usage: kgit"))
            assertTrue(help.stdoutText().contains("hash-object"))
        }
    }

    @Test
    fun usageErrorsUseGitLikeExitCodes() {
        withTempDir { directory ->
            val noArgs = runKg(directory)
            assertEquals(1, noArgs.exitCode)
            assertTrue(noArgs.stdoutText().startsWith("usage: kgit"))
            assertEquals("", noArgs.stderr)

            val unknown = runKg(directory, "frobnicate")
            assertEquals(1, unknown.exitCode)
            assertEquals(
                "kgit: 'frobnicate' is not a kgit command.\n",
                unknown.stderr
            )
            assertFalse(unknown.stderr.contains("Exception"))
            assertFalse(unknown.stderr.contains("\tat "))
            assertEquals("", unknown.stdoutText())

            assertEquals(128, runKg(directory, "cat-file", "-t").exitCode)

            val unknownOption = runKg(directory, "init", "--not-an-option")
            assertEquals(129, unknownOption.exitCode)
            assertTrue(unknownOption.stderr.startsWith("error: unknown option"))
            assertTrue(unknownOption.stderr.contains("usage: kgit init"))
        }
    }

    @Test
    fun initCreatesAndReinitializesRepositories() {
        withTempDir { directory ->
            val first = runKg(directory, "init", "project")
            assertEquals(0, first.exitCode)
            assertTrue(first.stdoutText().contains("Initialized empty kGit repository in"))
            assertTrue(first.stdoutText().trim().endsWith("/.git/"))
            assertTrue(Files.isRegularFile(directory.resolve("project/.git/HEAD")))

            val second = runKg(directory, "init", "project")
            assertEquals(0, second.exitCode)
            assertTrue(second.stdoutText().contains("Reinitialized existing kGit repository in"))

            val quiet = runKg(directory, "init", "-q", "project")
            assertEquals(0, quiet.exitCode)
            assertEquals("", quiet.stdoutText())
        }
    }

    @Test
    fun bareInitUsesTheDirectoryItself() {
        withTempDir { directory ->
            val result = runKg(
                directory,
                "init", "--bare", "--initial-branch=trunk", "bare.git"
            )
            assertEquals(0, result.exitCode)
            assertTrue(result.stdoutText().trim().endsWith("/bare.git/"))
            assertTrue(Files.isRegularFile(directory.resolve("bare.git/HEAD")))
            assertFalse(Files.exists(directory.resolve("bare.git/.git")))
            assertEquals(
                "ref: refs/heads/trunk\n",
                Files.readString(directory.resolve("bare.git/HEAD"))
            )
            assertTrue(
                Files.readString(directory.resolve("bare.git/config"))
                    .contains("bare = true")
            )
        }
    }

    @Test
    fun hashObjectWorksOutsideARepositoryWithoutWrite() {
        withTempDir { directory ->
            val result = runKg(
                directory,
                "hash-object", "--stdin",
                stdin = "hello\n".encodeToByteArray()
            )
            assertEquals(0, result.exitCode)
            assertEquals("ce013625030ba8dba906f756967f9e9ca394464a\n", result.stdoutText())
            assertFalse(Files.exists(directory.resolve(".git")))
        }
    }

    @Test
    fun catFileModesAndExitCodes() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            Files.writeString(directory.resolve("hello.txt"), "hello\n")
            val hash = runKg(directory, "hash-object", "-w", "hello.txt")
            assertEquals(0, hash.exitCode)
            val id = hash.stdoutText().trim()
            assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", id)

            assertEquals("blob\n", runKg(directory, "cat-file", "-t", id).stdoutText())
            assertEquals("6\n", runKg(directory, "cat-file", "-s", id).stdoutText())
            assertContentEquals(
                "hello\n".encodeToByteArray(),
                runKg(directory, "cat-file", "-p", id).stdout
            )
            assertEquals(0, runKg(directory, "cat-file", "-e", id).exitCode)
            assertEquals(
                1,
                runKg(directory, "cat-file", "-e", "4444444444444444444444444444444444444444").exitCode
            )
            assertEquals(128, runKg(directory, "cat-file", "-t", "no-such-revision").exitCode)
        }
    }

    @Test
    fun binaryBlobsRoundTripThroughStdout() {
        withTempDir { directory ->
            getOrInit(directory)
            val bytes = ByteArray(256) { it.toByte() }
            val hash = runKg(directory, "hash-object", "-w", "--stdin", stdin = bytes)
            assertEquals(0, hash.exitCode)
            val id = hash.stdoutText().trim()
            val cat = runKg(directory, "cat-file", "-p", id)
            assertEquals(0, cat.exitCode)
            assertContentEquals(bytes, cat.stdout)
        }
    }

    @Test
    fun revParseEmptyRepositoryFailsCleanly() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            val result = runKg(directory, "rev-parse", "HEAD")
            assertEquals(128, result.exitCode)
            assertTrue(result.stderr.startsWith("fatal: "))
            assertFalse(result.stderr.contains("\tat "))
        }
    }

    @Test
    fun shortAbbreviationsAndAbbrevRef() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            Files.writeString(directory.resolve("hello.txt"), "hello\n")
            val id = runKg(directory, "hash-object", "-w", "hello.txt").stdoutText().trim()

            assertEquals(
                "ce01362\n",
                runKg(directory, "rev-parse", "--short=7", id).stdoutText()
            )
            assertEquals(
                "ce01362\n",
                runKg(directory, "rev-parse", "--verify", "--short=7", id).stdoutText()
            )
            assertEquals(
                "HEAD\n",
                runKg(directory, "rev-parse", "--abbrev-ref", "HEAD").stdoutText()
            )
            assertEquals(
                "refs/heads/main\n",
                runKg(directory, "symbolic-ref", "HEAD").stdoutText()
            )
            assertEquals(
                "main\n",
                runKg(directory, "symbolic-ref", "--short", "HEAD").stdoutText()
            )
        }
    }

    @Test
    fun symbolicRefWritesAndDeletes() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            assertEquals(
                0,
                runKg(directory, "symbolic-ref", "HEAD", "refs/heads/topic").exitCode
            )
            assertEquals(
                "refs/heads/topic\n",
                runKg(directory, "symbolic-ref", "HEAD").stdoutText()
            )
            assertEquals("topic\n", runKg(directory, "symbolic-ref", "--short", "HEAD").stdoutText())

            val deleteHead = runKg(directory, "symbolic-ref", "-d", "HEAD")
            assertEquals(128, deleteHead.exitCode)
            assertTrue(deleteHead.stderr.contains("deleting 'HEAD' is not allowed"))
            assertTrue(Files.isRegularFile(directory.resolve(".git/HEAD")))
            assertEquals(
                "refs/heads/topic\n",
                runKg(directory, "symbolic-ref", "HEAD").stdoutText()
            )
        }
    }

    @Test
    fun updateRefUsageAndValidationErrors() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            assertEquals(
                128,
                runKg(directory, "update-ref", "refs/heads/topic", "no-such-revision").exitCode
            )
            assertEquals(
                128,
                runKg(directory, "update-ref", "bad name", "4444444444444444444444444444444444444444").exitCode
            )
            // Deleting a missing ref without an old value is a successful no-op.
            assertEquals(0, runKg(directory, "update-ref", "-d", "refs/heads/missing").exitCode)
        }
    }

    @Test
    fun updateRefNoDerefWritesHeadDirectly() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            Files.writeString(directory.resolve("hello.txt"), "hello\n")
            assertEquals(0, runKg(directory, "add", "hello.txt").exitCode)
            val tree = runKg(directory, "write-tree").stdoutText().trim()
            val id = runKg(
                directory,
                "commit-tree", tree, "-m", "initial",
                env = mapOf(
                    "GIT_AUTHOR_NAME" to "Alice",
                    "GIT_AUTHOR_EMAIL" to "alice@example.com",
                    "GIT_COMMITTER_NAME" to "Alice",
                    "GIT_COMMITTER_EMAIL" to "alice@example.com"
                )
            ).stdoutText().trim()
            assertEquals(0, runKg(directory, "update-ref", "refs/heads/main", id).exitCode)
            assertEquals(
                0,
                runKg(directory, "symbolic-ref", "HEAD", "refs/heads/main").exitCode
            )

            assertEquals(
                0,
                runKg(directory, "update-ref", "--no-deref", "HEAD", id).exitCode
            )
            assertEquals(128, runKg(directory, "symbolic-ref", "HEAD").exitCode)
            assertEquals("commit\n", runKg(directory, "cat-file", "-t", "HEAD").stdoutText())
        }
    }

    @Test
    fun showRefVerifyMissingMatchesGitExitCodes() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            val result = runKg(directory, "show-ref", "--verify", "refs/heads/main")
            assertEquals(128, result.exitCode)
            assertTrue(result.stderr.startsWith("fatal: "))
            assertTrue(result.stderr.contains("not a valid ref"))

            val quiet = runKg(directory, "show-ref", "--verify", "-q", "refs/heads/main")
            assertEquals(1, quiet.exitCode)
            assertEquals("", quiet.stderr)
            assertEquals("", quiet.stdoutText())
        }
    }

    @Test
    fun hashObjectValidatesTypedPayloadsUnlessLiterally() {
        withTempDir { directory ->
            val garbage = "not a tree".encodeToByteArray()
            val rejected = runKg(
                directory,
                "hash-object", "-t", "tree", "--stdin",
                stdin = garbage
            )
            assertEquals(128, rejected.exitCode)
            assertTrue(rejected.stderr.startsWith("fatal: "))

            val literal = runKg(
                directory,
                "hash-object", "-t", "tree", "--stdin", "--literally",
                stdin = garbage
            )
            assertEquals(0, literal.exitCode, literal.stderr)
            assertEquals(40, literal.stdoutText().trim().length)
        }
    }

    @Test
    fun hashObjectWithoutStdinOrFilesDoesNothing() {
        withTempDir { directory ->
            val result = runKg(directory, "hash-object", stdin = "ignored".encodeToByteArray())
            assertEquals(0, result.exitCode)
            assertEquals("", result.stdoutText())
            assertEquals("", result.stderr)
        }
    }

    @Test
    fun catFileRejectsMutuallyExclusiveModes() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init").exitCode)
            val result = runKg(directory, "cat-file", "-t", "-p", "HEAD")
            assertEquals(129, result.exitCode)
            assertEquals(
                "error: options '-p' and '-t' cannot be used together\n",
                result.stderr
            )
        }
    }

    @Test
    fun globalOptionsChangeTheWorkingDirectoryAndGitDir() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "project").exitCode)
            val project = directory.resolve("project").toAbsolutePath().normalize()
            val nested = project.resolve("nested")
            Files.createDirectories(nested)

            val topLevel = runKg(directory, "-C", "project", "rev-parse", "--show-toplevel")
            assertEquals(0, topLevel.exitCode)
            assertEquals(project.toString() + "\n", topLevel.stdoutText())

            val inside = runKg(nested, "rev-parse", "--is-inside-work-tree")
            assertEquals("true\n", inside.stdoutText())

            val insideGitDir = runKg(project.resolve(".git"), "rev-parse", "--is-inside-work-tree")
            assertEquals("false\n", insideGitDir.stdoutText())

            val gitDir = runKg(directory, "--git-dir", "project/.git", "rev-parse", "--git-dir")
            assertEquals(0, gitDir.exitCode)
            assertEquals(project.resolve(".git").toString() + "\n", gitDir.stdoutText())

            val rootGitDir = runKg(project, "rev-parse", "--git-dir")
            assertEquals(".git\n", rootGitDir.stdoutText())

            val bare = runKg(directory, "init", "--bare", "bare.git")
            assertEquals(0, bare.exitCode)
            assertEquals(
                128,
                runKg(directory, "-C", "bare.git", "rev-parse", "--show-toplevel").exitCode
            )
        }
    }

    private fun getOrInit(directory: java.nio.file.Path) {
        assertEquals(0, runKg(directory, "init").exitCode)
    }
}
