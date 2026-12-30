package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage2UnitTest {
    @Test
    fun addRmAndLsFilesUsageAndBasicOutput() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q").exitCode)

            val noAddSpec = runKg(directory, "add")
            assertEquals(0, noAddSpec.exitCode)
            assertEquals("", noAddSpec.stdoutText())
            assertTrue(
                noAddSpec.stderr.startsWith("Nothing specified, nothing added.\n"),
                noAddSpec.stderr
            )

            val noRmSpec = runKg(directory, "rm")
            assertEquals(128, noRmSpec.exitCode)

            val empty = runKg(directory, "ls-files")
            assertEquals(0, empty.exitCode)
            assertEquals("", empty.stdoutText())
            assertEquals(0, runKg(directory, "ls-files", "nope").exitCode)

            Files.writeString(directory.resolve("a.txt"), "alpha\n")
            val add = runKg(directory, "add", ".")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals("", add.stdoutText())

            assertEquals("a.txt\n", runKg(directory, "ls-files").stdoutText())
            val staged = runKg(directory, "ls-files", "--stage").stdoutText()
            assertTrue(staged.startsWith("100644 "))
            assertTrue(staged.endsWith(" 0\ta.txt\n"))

            assertContentEquals(
                "a.txt\u0000".encodeToByteArray(),
                runKg(directory, "ls-files", "-z").stdout
            )

            Files.delete(directory.resolve("a.txt"))
            assertEquals("a.txt\n", runKg(directory, "ls-files", "-d").stdoutText())
            assertEquals(0, runKg(directory, "ls-files", "-m").exitCode)
            // Git reports a deleted tracked file as modified as well as deleted.
            assertEquals("a.txt\n", runKg(directory, "ls-files", "-m").stdoutText())
            assertEquals("a.txt\na.txt\n", runKg(directory, "ls-files", "-m", "-d").stdoutText())

            val rm = runKg(directory, "rm", "a.txt")
            assertEquals(0, rm.exitCode, rm.stderr)
            assertEquals("rm 'a.txt'\n", rm.stdoutText())
            assertEquals(0, runKg(directory, "ls-files").exitCode)
        }
    }

    @Test
    fun lsFilesQuotesUnusualPathsUnlessNulTerminated() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q").exitCode)
            Files.writeString(directory.resolve("日本語.txt"), "unicode\n")
            assertEquals(0, runKg(directory, "add", ".").exitCode)

            val quoted = runKg(directory, "ls-files").stdoutText()
            assertTrue(quoted.startsWith("\""), quoted)
            assertTrue(quoted.contains("\\346\\227\\245"), quoted)

            assertContentEquals(
                "日本語.txt\u0000".encodeToByteArray(),
                runKg(directory, "ls-files", "-z").stdout
            )
        }
    }

    @Test
    fun lsFilesRespectsCoreQuotepathFalse() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q").exitCode)
            Files.writeString(directory.resolve("日本語.txt"), "unicode\n")
            assertEquals(0, runKg(directory, "add", ".").exitCode)
            assertTrue(runKg(directory, "ls-files").stdoutText().startsWith("\""))

            val config = directory.resolve(".git/config")
            Files.writeString(
                config,
                Files.readString(config) + "[core]\n\tquotepath = false\n"
            )
            assertEquals("日本語.txt\n", runKg(directory, "ls-files").stdoutText())
        }
    }

    @Test
    fun lsFilesOthersRespectsExcludeStandard() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q").exitCode)
            Files.writeString(directory.resolve(".gitignore"), "*.log\n")
            Files.writeString(directory.resolve("ignored.log"), "ignored\n")
            Files.writeString(directory.resolve("untracked.txt"), "new\n")
            assertEquals(0, runKg(directory, "add", ".gitignore").exitCode)

            val all = runKg(directory, "ls-files", "-o")
            assertEquals(0, all.exitCode, all.stderr)
            assertEquals(
                listOf("ignored.log", "untracked.txt"),
                all.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            val standard = runKg(directory, "ls-files", "-o", "--exclude-standard")
            assertEquals(0, standard.exitCode, standard.stderr)
            assertEquals("untracked.txt\n", standard.stdoutText())
        }
    }

    @Test
    fun addAndRmRequireAWorkTree() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q", "--bare", "bare.git").exitCode)
            val bare = directory.resolve("bare.git")
            val add = runKg(bare, "add", "x")
            assertEquals(128, add.exitCode)
            assertTrue(add.stderr.contains("work tree"))

            // Even the no-op form still requires a work tree, like git.
            val emptyAdd = runKg(bare, "add")
            assertEquals(128, emptyAdd.exitCode)
            assertTrue(emptyAdd.stderr.contains("work tree"))

            val rm = runKg(bare, "rm", "x")
            assertEquals(128, rm.exitCode)
            assertTrue(rm.stderr.contains("work tree"))

            assertEquals(0, runKg(bare, "ls-files").exitCode)
        }
    }

    @Test
    fun lsFilesUnknownOptionsFailWithUsage() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q").exitCode)
            val result = runKg(directory, "ls-files", "--not-an-option")
            assertEquals(129, result.exitCode)
            assertTrue(result.stderr.startsWith("error: unknown option"), result.stderr)
            assertTrue(result.stderr.contains("usage: kgit ls-files"), result.stderr)
        }
    }
}
