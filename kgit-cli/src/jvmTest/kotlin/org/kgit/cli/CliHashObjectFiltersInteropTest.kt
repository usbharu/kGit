package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * `hash-object` clean conversion and `filter`/`working-tree-encoding`
 * fail-closed behavior, checked against the real Git CLI.
 */
@MutationTest
class CliHashObjectFiltersInteropTest {
    private fun write(path: Path, text: String) {
        Files.createDirectories(path.parent)
        Files.write(path, text.encodeToByteArray())
    }

    private fun initRepository(directory: Path) {
        Files.createDirectories(directory)
        git(directory, "init", "-q", "-b", "main")
    }

    private fun objectFiles(directory: Path): List<Path> =
        Files.walk(directory.resolve(".git/objects")).use { stream ->
            stream.filter { Files.isRegularFile(it) }.sorted().toList()
        }

    private fun hashWithKg(
        directory: Path,
        vararg args: String,
        stdin: ByteArray = ByteArray(0)
    ): CliResult = runKg(directory, "hash-object", *args, stdin = stdin)

    private fun hashWithGit(
        directory: Path,
        vararg args: String,
        stdin: ByteArray? = null
    ): GitResult = runGit(directory, "hash-object", *args, input = stdin)

    @Test
    fun autocrlfCleanIsAppliedUnlessNoFiltersIsGiven() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            git(directory, "config", "core.autocrlf", "true")
            write(directory.resolve("a.txt"), "x\r\n")

            val expected = hashWithGit(directory, "a.txt")
            assertEquals(0, expected.exitCode, expected.stderr)
            val actual = hashWithKg(directory, "a.txt")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            // The bug stored the raw bytes; --no-filters is the raw spelling.
            val raw = hashWithGit(directory, "--no-filters", "a.txt")
            assertEquals(raw.stdoutText(), hashWithKg(directory, "--no-filters", "a.txt").stdoutText())
            assertNotEquals(expected.stdoutText(), raw.stdoutText())

            // --filters is the explicit spelling of the default.
            assertEquals(
                expected.stdoutText(),
                hashWithKg(directory, "--filters", "a.txt").stdoutText()
            )

            // -w must store the cleaned bytes, readable by Git.
            val written = hashWithKg(directory, "-w", "a.txt")
            assertEquals(0, written.exitCode, written.stderr)
            assertEquals(expected.stdoutText(), written.stdoutText())
            val cat = runGit(directory, "cat-file", "-p", written.stdoutText().trim())
            assertEquals(0, cat.exitCode, cat.stderr)
            assertEquals("x\n", cat.stdoutText())
        }
    }

    @Test
    fun attributesAndPathSelectTheCleanConversion() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            git(directory, "config", "core.autocrlf", "false")
            write(directory.resolve(".gitattributes"), "*.txt text eol=lf\n")
            write(directory.resolve("sub/a.txt"), "x\r\n")
            write(directory.resolve("sub/b.dat"), "y\r\n")

            // The file's own repository-relative path selects the attributes.
            val expectedTxt = hashWithGit(directory.resolve("sub"), "a.txt")
            val actualTxt = hashWithKg(directory.resolve("sub"), "a.txt")
            assertEquals(0, actualTxt.exitCode, actualTxt.stderr)
            assertEquals(expectedTxt.stdoutText(), actualTxt.stdoutText())
            assertNotEquals(
                expectedTxt.stdoutText(),
                hashWithKg(directory.resolve("sub"), "--no-filters", "a.txt").stdoutText()
            )

            // --path makes b.dat use a.txt's attributes, exactly like Git.
            val expectedPath = hashWithGit(directory.resolve("sub"), "--path=a.txt", "b.dat")
            assertEquals(
                expectedPath.stdoutText(),
                hashWithKg(directory.resolve("sub"), "--path=a.txt", "b.dat").stdoutText()
            )
            assertEquals(
                expectedPath.stdoutText(),
                hashWithKg(directory.resolve("sub"), "--path", "a.txt", "b.dat").stdoutText()
            )
            assertNotEquals(
                expectedPath.stdoutText(),
                hashWithKg(directory.resolve("sub"), "b.dat").stdoutText()
            )

            // stdin has no path, so Git filters it only when --path is given.
            val stdinData = "z\r\n".encodeToByteArray()
            assertEquals(
                hashWithGit(directory, "--stdin", stdin = stdinData).stdoutText(),
                hashWithKg(directory, "--stdin", stdin = stdinData).stdoutText()
            )
            val expectedStdinPath =
                hashWithGit(directory, "--stdin", "--path=a.txt", stdin = stdinData)
            assertEquals(
                expectedStdinPath.stdoutText(),
                hashWithKg(directory, "--stdin", "--path=a.txt", stdin = stdinData).stdoutText()
            )
            assertNotEquals(
                expectedStdinPath.stdoutText(),
                hashWithKg(directory, "--stdin", stdin = stdinData).stdoutText()
            )
        }
    }

    @Test
    fun stdinIsProcessedBeforeFileArgumentsWithPartialWriteSemantics() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            git(directory, "config", "core.autocrlf", "true")
            write(directory.resolve("good.txt"), "good\r\n")
            val stdinData = "from stdin\r\n".encodeToByteArray()

            // Both outputs are ordered stdin first, then the file argument.
            val expected = hashWithGit(directory, "--stdin", "good.txt", stdin = stdinData)
            assertEquals(0, expected.exitCode, expected.stderr)
            val actual = hashWithKg(directory, "--stdin", "good.txt", stdin = stdinData)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(2, actual.stdoutText().trim().lines().size)

            // A later unreadable file must not undo the earlier -w writes.
            val missing = hashWithKg(
                directory,
                "-w", "--stdin", "good.txt", "missing.txt",
                stdin = stdinData
            )
            assertEquals(128, missing.exitCode)
            assertEquals(expected.stdoutText(), missing.stdoutText())
            assertTrue(missing.stderr.startsWith("fatal: could not open 'missing.txt'"))
            for (id in missing.stdoutText().trim().lines()) {
                val cat = runGit(directory, "cat-file", "-p", id)
                assertEquals(0, cat.exitCode, "object $id was not written: ${cat.stderr}")
            }
            assertEquals(
                // stdin has no path, so Git stores the raw bytes here.
                "from stdin\r\n",
                runGit(directory, "cat-file", "-p", expected.stdoutText().trim().lines().first())
                    .stdoutText()
            )
        }
    }

    @Test
    fun duplicateStdinIsRejectedLikeGit() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            val result = hashWithKg(
                directory,
                "--stdin", "--stdin",
                stdin = "x".encodeToByteArray()
            )
            assertEquals(129, result.exitCode)
            assertTrue(
                result.stderr.startsWith("error: Multiple --stdin arguments are not supported")
            )
            assertEquals("", result.stdoutText())

            // The negation resets the flag, so a later --stdin is accepted.
            val reset = hashWithKg(
                directory,
                "--stdin", "--no-stdin", "--stdin",
                stdin = "x".encodeToByteArray()
            )
            assertEquals(0, reset.exitCode, reset.stderr)
            assertEquals(
                hashWithGit(
                    directory, "--stdin", "--no-stdin", "--stdin",
                    stdin = "x".encodeToByteArray()
                ).stdoutText(),
                reset.stdoutText()
            )
        }
    }

    @Test
    fun stdinPathsReadsOnePathPerLine() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            git(directory, "config", "core.autocrlf", "false")
            write(directory.resolve(".gitattributes"), "*.txt text eol=lf\n")
            write(directory.resolve("a.txt"), "a\r\n")
            write(directory.resolve("b.dat"), "b\r\n")
            val input = "a.txt\nb.dat\n".encodeToByteArray()

            val expected = hashWithGit(directory, "--stdin-paths", stdin = input)
            assertEquals(0, expected.exitCode, expected.stderr)
            val actual = hashWithKg(directory, "--stdin-paths", stdin = input)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(2, actual.stdoutText().trim().lines().size)

            // A CRLF-terminated path list is accepted just like Git's.
            val crlfInput = "a.txt\r\nb.dat\r\n".encodeToByteArray()
            assertEquals(
                hashWithGit(directory, "--stdin-paths", stdin = crlfInput).stdoutText(),
                hashWithKg(directory, "--stdin-paths", stdin = crlfInput).stdoutText()
            )

            // Blank lines are real (empty) paths, and earlier entries still
            // produce output before the failure, as in Git.
            val partialInput = "a.txt\n\nb.dat\n".encodeToByteArray()
            val expectedPartial = hashWithGit(directory, "--stdin-paths", stdin = partialInput)
            val actualPartial = hashWithKg(directory, "--stdin-paths", stdin = partialInput)
            assertEquals(128, expectedPartial.exitCode)
            assertEquals(128, actualPartial.exitCode)
            assertEquals(expectedPartial.stdoutText(), actualPartial.stdoutText())
            assertTrue(actualPartial.stderr.startsWith("fatal: could not open ''"))

            // --no-filters keeps the raw bytes for every path.
            val noFilters = hashWithKg(
                directory, "--stdin-paths", "--no-filters",
                stdin = input
            )
            assertEquals(
                hashWithGit(directory, "--stdin-paths", "--no-filters", stdin = input)
                    .stdoutText(),
                noFilters.stdoutText()
            )
            assertNotEquals(expected.stdoutText(), noFilters.stdoutText())
        }
    }

    @Test
    fun stdinPathsRejectsIncompatibleOptionsWith129() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            val combinations = listOf(
                arrayOf("--stdin-paths", "--stdin"),
                arrayOf("--stdin-paths", "--path=a.txt"),
                arrayOf("--stdin-paths", "a.txt")
            )
            for (arguments in combinations) {
                val gitResult = runGit(
                    directory, "hash-object", *arguments,
                    input = "a.txt\n".encodeToByteArray()
                )
                val kgitResult = runKg(
                    directory, "hash-object", *arguments,
                    stdin = "a.txt\n".encodeToByteArray()
                )
                assertEquals(129, gitResult.exitCode, "git ${arguments.joinToString(" ")}")
                assertEquals(
                    129,
                    kgitResult.exitCode,
                    "kgit ${arguments.joinToString(" ")}: ${kgitResult.stderr}"
                )
                assertTrue(kgitResult.stderr.startsWith("error: "))
                assertEquals("", kgitResult.stdoutText())
            }
        }
    }

    @Test
    fun addRefusesFilterAndWorkingTreeEncodingBeforeWritingAnything() {
        requireGit()
        for ((attribute, file, contents) in listOf(
            Triple("filter=up", "f.dat", "hello\n"),
            Triple("working-tree-encoding=UTF-16", "f.enc", "hello\n")
        )) {
            withTempDir { directory ->
                initRepository(directory)
                val extension = file.substringAfterLast('.')
                write(directory.resolve(".gitattributes"), "*.$extension $attribute\n")
                write(directory.resolve(file), contents)
                val rawId = hashWithGit(directory, "--no-filters", file).stdoutText().trim()
                val objectsBefore = objectFiles(directory)

                val result = runKg(directory, "add", file)
                assertEquals(128, result.exitCode, "$attribute: ${result.stderr}")
                assertTrue(result.stderr.startsWith("fatal: "), "$attribute: ${result.stderr}")
                assertTrue(result.stderr.contains(attribute), "$attribute: ${result.stderr}")
                assertFalse(
                    Files.exists(directory.resolve(".git/index")),
                    "$attribute: add must not publish an index"
                )
                assertEquals(
                    objectsBefore,
                    objectFiles(directory),
                    "$attribute: add must not write any object"
                )
                assertEquals(
                    1,
                    runGit(directory, "cat-file", "-e", rawId).exitCode,
                    "$attribute: add must not store the unfiltered blob"
                )
            }
        }
    }

    @Test
    fun hashObjectAndStatusFailClosedForUnsupportedFilters() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            write(directory.resolve(".gitattributes"), "*.dat filter=up\n")
            write(directory.resolve("f.dat"), "hello\n")
            val rawId = hashWithGit(directory, "--no-filters", "f.dat").stdoutText().trim()

            val hashed = hashWithKg(directory, "-w", "f.dat")
            assertEquals(128, hashed.exitCode)
            assertTrue(hashed.stderr.startsWith("fatal: "))
            assertTrue(hashed.stderr.contains("filter=up"))
            assertEquals("", hashed.stdoutText())
            assertEquals(1, runGit(directory, "cat-file", "-e", rawId).exitCode)

            // Git treats a filter without a configured driver as identity, so
            // it can stage the raw blob; kGit status must still refuse.
            git(directory, "add", "f.dat")
            assertEquals(rawId, git(directory, "rev-parse", ":f.dat").trim())
            val status = runKg(directory, "status", "--porcelain")
            assertEquals(128, status.exitCode)
            assertTrue(status.stderr.startsWith("fatal: "))
            assertTrue(status.stderr.contains("filter=up"))
        }
    }

    @Test
    fun infoAttributesFiltersFailClosedAndCanBeUnset() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            git(directory, "config", "filter.up.clean", "tr a-z A-Z")
            git(directory, "config", "filter.up.required", "true")
            write(directory.resolve(".git/info/attributes"), "*.dat filter=up\n")
            write(directory.resolve("f.dat"), "hello\n")

            val rawId = hashWithGit(directory, "--no-filters", "f.dat").stdoutText().trim()
            val convertedId = hashWithGit(directory, "f.dat").stdoutText().trim()
            assertNotEquals(rawId, convertedId)
            // `--no-filters` still bypasses info/attributes, exactly like Git.
            assertEquals(rawId, hashWithKg(directory, "--no-filters", "f.dat").stdoutText().trim())
            val objectsBefore = objectFiles(directory)

            // hash-object must see info/attributes and refuse instead of
            // writing the unfiltered blob.
            val hashed = hashWithKg(directory, "-w", "f.dat")
            assertEquals(128, hashed.exitCode, hashed.stderr)
            assertTrue(hashed.stderr.contains("filter=up"), hashed.stderr)
            assertEquals("", hashed.stdoutText())
            assertEquals(objectsBefore, objectFiles(directory))

            // add must fail before creating index.lock or writing objects.
            val added = runKg(directory, "add", "f.dat")
            assertEquals(128, added.exitCode, added.stderr)
            assertTrue(added.stderr.contains("filter=up"), added.stderr)
            assertFalse(Files.exists(directory.resolve(".git/index")), "index must not exist")
            assertEquals(objectsBefore, objectFiles(directory))

            // Status normally trusts the index, but the filter still changes
            // how the working-tree bytes would be stored, so it must refuse.
            git(directory, "add", "f.dat")
            assertEquals(convertedId, git(directory, "rev-parse", ":f.dat").trim())
            val statusIndex = Files.readAllBytes(directory.resolve(".git/index"))
            val status = runKg(directory, "status", "--porcelain", "--untracked-files=no")
            assertEquals(128, status.exitCode, status.stderr)
            assertTrue(status.stderr.contains("filter=up"), status.stderr)
            assertContentEquals(statusIndex, Files.readAllBytes(directory.resolve(".git/index")))

            // `-filter` in info/attributes unsets the worktree filter. Git
            // hashes the raw bytes; kGit must do the same and accept add.
            write(directory.resolve(".git/info/attributes"), "*.dat -filter\n")
            assertEquals(
                rawId,
                hashWithKg(directory, "f.dat").stdoutText().trim()
            )
            val unsetStatus = runKg(directory, "status", "--porcelain", "--untracked-files=no")
            assertEquals(0, unsetStatus.exitCode, unsetStatus.stderr)
            val unsetAdd = runKg(directory, "add", "f.dat")
            assertEquals(0, unsetAdd.exitCode, unsetAdd.stderr)
            assertEquals(rawId, git(directory, "rev-parse", ":f.dat").trim())
        }
    }

    @Test
    fun filterFreeRepositoriesKeepWorking() {
        requireGit()
        withTempDir { directory ->
            initRepository(directory)
            git(directory, "config", "core.autocrlf", "false")
            write(directory.resolve(".gitattributes"), "*.txt text eol=lf\n")
            write(directory.resolve("a.txt"), "a\r\nb\r\n")

            val added = runKg(directory, "add", "a.txt")
            assertEquals(0, added.exitCode, added.stderr)
            val expected = hashWithGit(directory, "a.txt").stdoutText().trim()
            assertEquals(expected, git(directory, "rev-parse", ":a.txt").trim())
            val status = runKg(directory, "status", "--porcelain", "--untracked-files=no")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("A  a.txt\n", status.stdoutText())
        }
    }
}
