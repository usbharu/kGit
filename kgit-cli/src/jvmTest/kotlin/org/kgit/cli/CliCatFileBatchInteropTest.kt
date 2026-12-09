package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interoperability coverage for `kgit cat-file` batch modes.
 *
 * Every assertion compares complete stdout byte-for-byte with Git 2.56 so
 * binary payloads, record terminators, missing-object echoes and on-disk sizes
 * are verified rather than inferred from text.
 */
@MutationTest
class CliCatFileBatchInteropTest {
    private data class Fixture(
        val commit: String,
        val tree: String,
        val blob: String,
        val tag: String,
        val unreachableBlob: String
    )

    private fun createRepository(repo: Path): Fixture {
        initGitRepository(repo)
        Files.writeString(repo.resolve("hello.txt"), "hello\n")
        Files.createDirectories(repo.resolve("dir"))
        Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
        Files.write(repo.resolve("binary.bin"), ByteArray(256) { it.toByte() })
        git(repo, "add", "-A")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        git(repo, "tag", "-a", "v1", "-m", "release")
        git(repo, "tag", "light", "HEAD")

        Files.writeString(repo.resolve("unreachable.txt"), "unreachable\n")
        val unreachable = git(repo, "hash-object", "-w", "unreachable.txt").trim()
        Files.delete(repo.resolve("unreachable.txt"))

        return Fixture(
            commit = git(repo, "rev-parse", "HEAD").trim(),
            tree = git(repo, "rev-parse", "HEAD^{tree}").trim(),
            blob = git(repo, "rev-parse", "HEAD:hello.txt").trim(),
            tag = git(repo, "rev-parse", "v1").trim(),
            unreachableBlob = unreachable
        )
    }

    private fun assertSameStdout(repo: Path, args: List<String>, stdin: ByteArray) {
        val gitResult = runGit(repo, *args.toTypedArray(), input = stdin)
        val kgitResult = runKg(repo, *args.toTypedArray(), stdin = stdin)
        val label = "kgit ${args.joinToString(" ")}"
        assertEquals(gitResult.exitCode, kgitResult.exitCode, "$label exit code")
        assertContentEquals(gitResult.stdout, kgitResult.stdout, "$label stdout")
    }

    private fun commonInput(fixture: Fixture): ByteArray = buildString {
        appendLine("HEAD")
        appendLine(fixture.commit.take(8))
        appendLine("v1")
        appendLine("light")
        appendLine("HEAD^{tree}")
        appendLine(fixture.tree)
        appendLine("HEAD:hello.txt")
        appendLine(fixture.blob)
        appendLine(fixture.tag)
        appendLine(fixture.unreachableBlob)
        appendLine("missing")
        appendLine("4444444444444444444444444444444444444444")
        appendLine()
        append("HEAD\r\n")
    }.encodeToByteArray()

    @Test
    fun batchAndBatchCheckMatchGitForRevisionsAndMissingObjects() {
        withTempDir { repo ->
            val fixture = createRepository(repo)
            val input = commonInput(fixture)

            assertSameStdout(repo, listOf("cat-file", "--batch"), input)
            assertSameStdout(repo, listOf("cat-file", "--batch-check"), input)
        }
    }

    @Test
    fun batchOutputIsByteSafeForBinaryBlobs() {
        withTempDir { repo ->
            createRepository(repo)
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch"),
                "HEAD:binary.bin\nHEAD:binary.bin\n".encodeToByteArray()
            )
        }
    }

    @Test
    fun batchZTerminatesInputAndOutputWithNul() {
        withTempDir { repo ->
            val fixture = createRepository(repo)
            val input = (
                "HEAD\u0000" +
                    "${fixture.commit.take(10)}\u0000" +
                    "HEAD:hello.txt\u0000" +
                    "missing\u0000" +
                    "HEAD\r\u0000"
                ).encodeToByteArray()

            assertSameStdout(repo, listOf("cat-file", "--batch", "-Z"), input)
            assertSameStdout(repo, listOf("cat-file", "--batch-check", "-Z"), input)
        }
    }

    @Test
    fun batchFormatsMatchGitForLooseAndPackedObjects() {
        withTempDir { repo ->
            val fixture = createRepository(repo)
            val input = (
                "HEAD\n" +
                    "v1\n" +
                    "HEAD:hello.txt\n" +
                    "HEAD extra  text\n" +
                    "missing\n" +
                    "missing trailing words\n" +
                    " extra-leading-space\n"
                ).encodeToByteArray()
            val format = "%(objectname)|%(objecttype)|%(objectsize)|" +
                "%(objectsize:disk)|%(deltabase)|%(rest)|"
            val args = listOf("cat-file", "--batch-check=$format")

            assertSameStdout(repo, args, input)
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-check=%(objectname) %(rest)"),
                input
            )
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-check=%(objectname) %(objectsize:disk) %(deltabase)"),
                input
            )
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch=%(objecttype)|%(rest)"),
                input
            )

            git(repo, "gc", "-q")
            assertSameStdout(repo, args, input)
            assertSameStdout(repo, listOf("cat-file", "--batch-check"), input)
        }
    }

    @Test
    fun packedDeltaMetadataMatchesGit() {
        withTempDir { repo ->
            initGitRepository(repo)
            val base = buildString {
                for (line in 0 until 6000) {
                    append("line ").append(line).append(" abcdefghijklmnopqrstuvwxyz\n")
                }
            }
            Files.writeString(repo.resolve("base.txt"), base)
            Files.writeString(
                repo.resolve("variant.txt"),
                base.replaceFirst("line 100 abc", "line 100 CHANGED")
            )
            git(repo, "add", "-A")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "similar blobs")
            git(repo, "gc", "-q")

            val format = "%(objectname) %(objectsize:disk) %(deltabase)"
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-all-objects", "--batch-check=$format"),
                ByteArray(0)
            )

            val output = runGit(
                repo,
                "cat-file",
                "--batch-all-objects",
                "--batch-check=$format"
            ).stdoutText()
            val zero = "0".repeat(40)
            assertTrue(
                output.lineSequence().any { it.substringAfterLast(' ') != zero },
                "expected Git to store at least one object as a delta:\n$output"
            )
        }
    }

    @Test
    fun batchAllObjectsMatchesGitIncludingUnreachableObjects() {
        withTempDir { repo ->
            createRepository(repo)

            assertSameStdout(repo, listOf("cat-file", "--batch-all-objects", "--batch-check"), ByteArray(0))
            assertSameStdout(repo, listOf("cat-file", "--batch-all-objects", "--batch"), ByteArray(0))

            git(repo, "gc", "-q")
            assertSameStdout(repo, listOf("cat-file", "--batch-all-objects", "--batch-check"), ByteArray(0))
            assertSameStdout(repo, listOf("cat-file", "--batch-all-objects", "--batch"), ByteArray(0))
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-all-objects", "--batch-check", "-Z"),
                ByteArray(0)
            )
        }
    }

    @Test
    fun batchCommandMatchesGitForInfoContentsAndFlush() {
        withTempDir { repo ->
            val fixture = createRepository(repo)
            val input = (
                "info HEAD\n" +
                    "contents HEAD:hello.txt\n" +
                    "info missing\n" +
                    "flush\n" +
                    "info v1\n" +
                    "contents ${fixture.commit}\n"
                ).encodeToByteArray()

            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-command", "--buffer"),
                input
            )
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-command=%(objectname) %(objecttype) %(objectsize)", "--buffer"),
                input
            )
            assertSameStdout(
                repo,
                listOf("cat-file", "--batch-command", "-Z", "--buffer"),
                input.map { if (it == '\n'.code.toByte()) 0.toByte() else it }.toByteArray()
            )
        }
    }

    @Test
    fun invalidFormatsAndMissingArgumentsAreRejectedLikeGit() {
        withTempDir { repo ->
            createRepository(repo)
            val input = "HEAD\n".encodeToByteArray()

            val badAtom = runKg(repo, "cat-file", "--batch-check=%(bogus)", stdin = input)
            val gitBadAtom = runGit(repo, "cat-file", "--batch-check=%(bogus)", input = input)
            assertEquals(gitBadAtom.exitCode, badAtom.exitCode)
            assertEquals(gitBadAtom.stderr, badAtom.stderr)

            val unterminated = runKg(repo, "cat-file", "--batch-check=%(objectname", stdin = input)
            val gitUnterminated = runGit(repo, "cat-file", "--batch-check=%(objectname", input = input)
            assertEquals(gitUnterminated.exitCode, unterminated.exitCode)
            assertEquals(gitUnterminated.stderr, unterminated.stderr)
        }
    }

    @Test
    fun unsupportedBatchOptionsAreReportedExplicitly() {
        withTempDir { repo ->
            createRepository(repo)
            for (option in listOf("--unordered", "--follow-symlinks", "--textconv", "--filters")) {
                val result = runKg(
                    repo,
                    "cat-file",
                    "--batch",
                    option,
                    stdin = ByteArray(0)
                )
                assertEquals(129, result.exitCode, option)
                assertTrue(result.stderr.contains("not supported"), result.stderr)
            }
        }
    }

    @Test
    fun singleObjectModesAndTypeObjectFormStillMatchGit() {
        withTempDir { repo ->
            val fixture = createRepository(repo)
            val modes = listOf(
                listOf("cat-file", "-t", "HEAD"),
                listOf("cat-file", "-s", "HEAD:binary.bin"),
                listOf("cat-file", "-p", "HEAD:hello.txt"),
                listOf("cat-file", "-p", "HEAD^{tree}"),
                listOf("cat-file", "-e", fixture.blob),
                listOf("cat-file", "blob", fixture.blob),
                listOf("cat-file", "tree", fixture.tree),
                listOf("cat-file", "commit", fixture.commit),
                listOf("cat-file", "tag", fixture.tag)
            )
            for (args in modes) {
                assertSameStdout(repo, args, ByteArray(0))
            }
            assertEquals(
                1,
                runKg(repo, "cat-file", "-e", "4444444444444444444444444444444444444444").exitCode
            )
        }
    }
}
