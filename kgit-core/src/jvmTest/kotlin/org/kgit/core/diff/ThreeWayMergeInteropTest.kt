package org.kgit.core.diff

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Compares kGit's content merge byte-for-byte with `git merge-file`. */
class ThreeWayMergeInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    private fun mergeFile(
        directory: Path,
        base: ByteArray,
        ours: ByteArray,
        theirs: ByteArray,
        label: String = "side"
    ): GitResult {
        val baseFile = directory.resolve("base.txt")
        val oursFile = directory.resolve("ours.txt")
        val theirsFile = directory.resolve("theirs.txt")
        Files.write(baseFile, base)
        Files.write(oursFile, ours)
        Files.write(theirsFile, theirs)
        val process = ProcessBuilder(
            "git", "merge-file", "--no-diff3", "--stdout",
            "-L", "HEAD", "-L", "base", "-L", label,
            oursFile.toString(), baseFile.toString(), theirsFile.toString()
        ).directory(directory.toFile()).apply {
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            environment()["GIT_CONFIG_GLOBAL"] = emptyGlobalConfig.toString()
        }.start()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun assertMatchesGit(
        base: ByteArray,
        ours: ByteArray,
        theirs: ByteArray,
        mergeFileStyle: Boolean = false
    ) {
        withTempDirectory { directory ->
            val expected = mergeFile(directory, base, ours, theirs)
            val actual = ThreeWayMerge().merge(
                base,
                ours,
                theirs,
                oursLabel = "HEAD",
                theirsLabel = "side",
                mergeFileStyle = mergeFileStyle
            )
            assertContentEquals(
                expected.stdout,
                actual.merged,
                actual.merged.decodeToString()
            )
            assertEquals(expected.exitCode, actual.conflictCount, expected.stderr)
        }
    }

    @Test
    fun representativeTextMergesMatchGitMergeFile() {
        requireGit()
        val cases = listOf(
            Triple(
                "a\nb\nc\nd\ne\n",
                "A\nb\nc\nd\ne\n",
                "a\nb\nc\nd\nE\n"
            ),
            Triple("a\nb\nc\n", "a\nX\nc\n", "a\nX\nc\n"),
            Triple("a\nb\nc\n", "a\nB1\nc\n", "a\nB2\nc\n"),
            Triple("a\nb\nc\n", "a\nX\nb\nc\n", "a\nb\nY\nc\n"),
            Triple("a\nb\n", "a\nX\nb\n", "a\nY\nb\n"),
            Triple("a\nb\nc\n", "a\nc\n", "a\nB\nc\n"),
            Triple("", "ours\n", "theirs\n"),
            Triple("", "", "theirs\n"),
            Triple("a\nb\n", "", "a\nB\n"),
            Triple("a\nb\n", "A\nb\n", ""),
            Triple("a\nb", "a\nX", "a\nY"),
            Triple("a\r\nb\r\nc\r\n", "a\r\nX\r\nc\r\n", "a\r\nY\r\nc\r\n"),
            Triple("a\nb\nc\n", "a\nX\nc\n", "a\nX\nZ\nc\n"),
            Triple(
                "a\nb\nc\nd\ne\nf\ng\nh\n",
                "a\nONE\nc\nd\ne\nf\nTWO\nh\n",
                "a\nUNO\nc\nd\ne\nf\nDOS\nh\n"
            )
        )
        for ((base, ours, theirs) in cases) {
            assertMatchesGit(
                base.encodeToByteArray(),
                ours.encodeToByteArray(),
                theirs.encodeToByteArray()
            )
        }
    }

    @Test
    fun mergeFileStyleSimplificationMatchesGitMergeFile() {
        requireGit()
        // Two conflicts separated by a short, non-alphanumeric line. Git's
        // merge-file folds them into one conflict; git merge (and the normal
        // ThreeWayMerge mode) keeps them separate.
        val base = "a\nb\n1\n2\n3\nc\n"
        val ours = "a\nOURS1\n1\n2\n3\nOURS2\n"
        val theirs = "a\nTHEIRS1\n1\n2\n3\nTHEIRS2\n"
        assertMatchesGit(
            base.encodeToByteArray(),
            ours.encodeToByteArray(),
            theirs.encodeToByteArray(),
            mergeFileStyle = true
        )

        // Tree merges use the same simplification; only the short shared
        // middle stays outside one merged conflict.
        assertMatchesGit(
            "c\na\nb\nf\n".encodeToByteArray(),
            "o1\na\nb\no2\n".encodeToByteArray(),
            "t1\na\nb\nt2\n".encodeToByteArray(),
            mergeFileStyle = true
        )
    }

    private fun requireGit() {
        val available = try {
            val process = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor() == 0
        } catch (_: Exception) {
            false
        }
        assumeTrue(available, "git CLI is not available")
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-merge-file-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private companion object {
        val emptyGlobalConfig: Path =
            Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
                Files.writeString(it, "")
                it.toFile().deleteOnExit()
            }
    }
}
