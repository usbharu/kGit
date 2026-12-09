package org.kgit.core.diff

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Compares kGit's content merge byte-for-byte with Git. */
class ThreeWayMergeInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    private fun mergeFile(
        directory: Path,
        base: ByteArray,
        ours: ByteArray,
        theirs: ByteArray,
        label: String = "side",
        style: ConflictStyle = ConflictStyle.MERGE
    ): GitResult {
        val baseFile = directory.resolve("base.txt")
        val oursFile = directory.resolve("ours.txt")
        val theirsFile = directory.resolve("theirs.txt")
        Files.write(baseFile, base)
        Files.write(oursFile, ours)
        Files.write(theirsFile, theirs)
        val arguments = mutableListOf("git", "merge-file")
        when (style) {
            ConflictStyle.MERGE -> arguments.add("--no-diff3")
            ConflictStyle.DIFF3 -> arguments.add("--diff3")
            ConflictStyle.ZDIFF3 -> arguments.add("--zdiff3")
        }
        arguments.addAll(
            listOf(
                "--stdout",
                "-L", "HEAD", "-L", "base", "-L", label,
                oursFile.toString(), baseFile.toString(), theirsFile.toString()
            )
        )
        val process = ProcessBuilder(arguments)
            .directory(directory.toFile()).apply {
                environment().isolatedEnvironment()
            }.start()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun assertMatchesGit(
        base: ByteArray,
        ours: ByteArray,
        theirs: ByteArray,
        mergeFileStyle: Boolean = false,
        conflictStyle: ConflictStyle = ConflictStyle.MERGE
    ): MergeResult {
        return withTempDirectory { directory ->
            val expected = mergeFile(directory, base, ours, theirs, style = conflictStyle)
            val actual = ThreeWayMerge().merge(
                base,
                ours,
                theirs,
                oursLabel = "HEAD",
                theirsLabel = "side",
                mergeFileStyle = mergeFileStyle,
                conflictStyle = conflictStyle,
                baseLabel = "base"
            )
            assertContentEquals(
                expected.stdout,
                actual.merged,
                actual.merged.decodeToString()
            )
            assertEquals(expected.exitCode, actual.conflictCount, expected.stderr)
            actual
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

    /**
     * Cases where the pre-compaction Myers script placed a repeated line
     * differently from Git. Several were clean in Git but conflicts in kGit;
     * others produced misplaced or blank-line-padded conflict markers.
     */
    @Test
    fun changeCompactionRegressionMergesMatchGitMergeFile() {
        requireGit()
        val cleanCases = listOf(
            Triple(
                "  x\nb\n}\nc\n}\n  x\nb\nc\n\n",
                "  x\nb\n}\nc\n}\nb\nc\n\n",
                "  x\nb\n\n}\n  x\nb\nc\n"
            ),
            Triple(
                "}\nfoo\nb\nfoo\n  x\n}\n}\n    y\n",
                "}\nfoo\nb\nfoo\n}\n}\n    y\n",
                "}\n  x\n  x\nfoo\n  x\n}\n    y\n}\n    y\n"
            ),
            Triple(
                "foo\nb\n  x\n\n    y\n    y\n\nc\n\na\n",
                "foo\nb\n    y\n\nc\n\na\nfoo\n",
                "{\nb\n  x\n\n    y\n    y\na\nc\n\na\n"
            ),
            Triple(
                "c\n{\n{\n{\n}\na\na\nc\na\nb\n}\nc\n    y\n",
                "c\nfoo\nc\n{\n{\n{\n{\n}\na\na\nb\n}\nc\n    y\n",
                "c\n{\n{\n    y\n{\n}\na\na\nc\na\nb\n}\nc\n    y\n"
            )
        )
        for ((base, ours, theirs) in cleanCases) {
            val result = assertMatchesGit(
                base.encodeToByteArray(),
                ours.encodeToByteArray(),
                theirs.encodeToByteArray(),
                mergeFileStyle = true
            )
            assertFalse(result.conflicts, result.merged.decodeToString())
            assertEquals(0, result.conflictCount)
        }

        val conflictCases = listOf(
            // An extra blank line used to appear inside the ours side.
            Triple(
                "\n\n{\n    y\na\n  x\n}\n}\nb\n  x\n",
                "\n\nb\n  x\n",
                "}\nb\n\n{\n}\nc\n  x\n"
            ),
            // Conflict boundaries moved by one repeated line.
            Triple(
                "foo\n    y\n\n}\n{\n{\nb\nc\n  x\nfoo\n{\nb\n",
                "foo\n    y\n\n}\n{\nb\n{\nb\nc\n  x\nfoo\n{\nfoo\n    y\nb\n",
                "foo\n    y\n\n}\nb\n{\nb\nc\n  x\n  x\nfoo\n{\nb\n"
            ),
            Triple(
                "foo\nfoo\na\nb\n\n  x\nc\n{\nb\n",
                "{\nb\n}\na\na\na\na\nfoo\n",
                "{\na\nb\n}\n"
            )
        )
        for ((base, ours, theirs) in conflictCases) {
            val result = assertMatchesGit(
                base.encodeToByteArray(),
                ours.encodeToByteArray(),
                theirs.encodeToByteArray(),
                mergeFileStyle = true
            )
            assertTrue(result.conflicts, result.merged.decodeToString())
            assertEquals(1, result.conflictCount)
        }
    }

    /**
     * `git merge` uses the same change compaction for its content merge, but
     * its default histogram algorithm can differ from Myers. These cases are
     * ones where both algorithms agree, so kGit's Myers-based merge must
     * reproduce the real `git merge` result byte-for-byte.
     */
    @Test
    fun mergeResultsMatchGitMergeCli() {
        requireGit()
        val cases = listOf(
            Triple(
                "}\nfoo\nb\nfoo\n  x\n}\n}\n    y\n",
                "}\nfoo\nb\nfoo\n}\n}\n    y\n",
                "}\n  x\n  x\nfoo\n  x\n}\n    y\n}\n    y\n"
            ),
            Triple(
                "foo\nb\n  x\n\n    y\n    y\n\nc\n\na\n",
                "foo\nb\n    y\n\nc\n\na\nfoo\n",
                "{\nb\n  x\n\n    y\n    y\na\nc\n\na\n"
            ),
            Triple(
                "a\n{\n}\n}\n  x\nb\n  x\nfoo\n\n\n\na\nfoo\n",
                "a\n{\n}\n}\n  x\nb\n  x\n\nfoo\n\n\n\na\nfoo\nfoo\n",
                "a\n{\n}\n}\n  x\nb\n  x\nfoo\n\n\n\na\n{\nfoo\n"
            ),
            Triple(
                "foo\n    y\n\n}\n{\n{\nb\nc\n  x\nfoo\n{\nb\n",
                "foo\n    y\n\n}\n{\nb\n{\nb\nc\n  x\nfoo\n{\nfoo\n    y\nb\n",
                "foo\n    y\n\n}\nb\n{\nb\nc\n  x\n  x\nfoo\n{\nb\n"
            )
        )
        for ((base, ours, theirs) in cases) {
            withTempDirectory { root ->
                initRepository(root)
                write(root, FILE_NAME, base)
                commitAll(root, "base")
                git(root, "checkout", "-q", "-b", "side")
                write(root, FILE_NAME, theirs)
                commitAll(root, "theirs")
                git(root, "checkout", "-q", "main")
                write(root, FILE_NAME, ours)
                commitAll(root, "ours")

                val merge = runGit(root, "merge", "--no-edit", "side")
                assertTrue(
                    merge.exitCode == 0 || merge.exitCode == 1,
                    "git merge failed with ${merge.exitCode}: ${merge.stderr}"
                )
                val expected = Files.readAllBytes(root.resolve(FILE_NAME))
                val actual = ThreeWayMerge().merge(
                    base.encodeToByteArray(),
                    ours.encodeToByteArray(),
                    theirs.encodeToByteArray(),
                    oursLabel = "HEAD",
                    theirsLabel = "side",
                    mergeFileStyle = true
                )
                assertContentEquals(expected, actual.merged, actual.merged.decodeToString())
                assertEquals(merge.exitCode != 0, actual.conflicts)
            }
        }
    }

    @Test
    fun randomRepeatedLineMergesMatchGitMergeFile() {
        requireGit()
        val random = Random(0x6d65726765)
        val alphabet = listOf("", "a", "b", "c", "  x", "}", "{", "foo", "    y")
        fun randomLine(): String = alphabet[random.nextInt(alphabet.size)]
        fun mutate(source: List<String>): List<String> {
            val result = source.toMutableList()
            repeat(random.nextInt(1, 4)) {
                when (random.nextInt(3)) {
                    0 -> result.add(random.nextInt(result.size + 1), randomLine())
                    1 -> if (result.isNotEmpty()) {
                        val start = random.nextInt(result.size)
                        val end = minOf(result.size, start + random.nextInt(1, 4))
                        repeat(end - start) { result.removeAt(start) }
                    }
                    else -> if (result.isNotEmpty()) {
                        val start = random.nextInt(result.size)
                        val end = minOf(result.size, start + random.nextInt(1, 4))
                        repeat(end - start) { result.removeAt(start) }
                        repeat(random.nextInt(1, 4)) { result.add(start, randomLine()) }
                    }
                }
            }
            return result
        }

        repeat(150) { caseIndex ->
            val baseLines = List(random.nextInt(0, 16)) { randomLine() }
            val base = baseLines.joinToString("") { "$it\n" }
            val ours = mutate(baseLines).joinToString("") { "$it\n" }
            val theirs = mutate(baseLines).joinToString("") { "$it\n" }
            withTempDirectory { directory ->
                val expected = mergeFile(
                    directory,
                    base.encodeToByteArray(),
                    ours.encodeToByteArray(),
                    theirs.encodeToByteArray()
                )
                val actual = ThreeWayMerge().merge(
                    base.encodeToByteArray(),
                    ours.encodeToByteArray(),
                    theirs.encodeToByteArray(),
                    oursLabel = "HEAD",
                    theirsLabel = "side",
                    mergeFileStyle = true
                )
                assertContentEquals(
                    expected.stdout,
                    actual.merged,
                    "case $caseIndex\nbase=${base.replace("\n", "\\n")}\n" +
                        "ours=${ours.replace("\n", "\\n")}\n" +
                        "theirs=${theirs.replace("\n", "\\n")}\n" +
                        actual.merged.decodeToString()
                )
                assertEquals(expected.exitCode, actual.conflictCount, expected.stderr)

                // diff3/zdiff3 must agree with Git on the coarse (unrefined)
                // conflict region too, including the common-line trimming.
                if (caseIndex % 2 == 0) {
                    for (style in listOf(ConflictStyle.DIFF3, ConflictStyle.ZDIFF3)) {
                        val styledExpected = mergeFile(
                            directory,
                            base.encodeToByteArray(),
                            ours.encodeToByteArray(),
                            theirs.encodeToByteArray(),
                            style = style
                        )
                        val styledActual = ThreeWayMerge().merge(
                            base.encodeToByteArray(),
                            ours.encodeToByteArray(),
                            theirs.encodeToByteArray(),
                            oursLabel = "HEAD",
                            theirsLabel = "side",
                            mergeFileStyle = true,
                            conflictStyle = style,
                            baseLabel = "base"
                        )
                        assertContentEquals(
                            styledExpected.stdout,
                            styledActual.merged,
                            "case $caseIndex style $style\nbase=${base.replace("\n", "\\n")}\n" +
                                "ours=${ours.replace("\n", "\\n")}\n" +
                                "theirs=${theirs.replace("\n", "\\n")}\n" +
                                styledActual.merged.decodeToString()
                        )
                        assertEquals(
                            styledExpected.exitCode,
                            styledActual.conflictCount,
                            styledExpected.stderr
                        )
                    }
                }
            }
        }
    }

    @Test
    fun diff3AndZdiff3ConflictMarkersMatchGitMergeFile() {
        requireGit()
        val cases = listOf(
            Triple("a\nb\nc\n", "a\nMAIN\nc\n", "a\nSIDE\nc\n"),
            // Common leading and trailing lines must move outside the conflict
            // only for zdiff3.
            Triple(
                "a\nb\nc\nd\n",
                "a\nPREFIX\nMAIN\nSUFFIX\nc\nd\n",
                "a\nPREFIX\nSIDE\nSUFFIX\nc\nd\n"
            ),
            Triple(
                "a\nb\nc\nd\n",
                "a\nMAIN\nCOMMON\nc\nd\n",
                "a\nSIDE\nCOMMON\nc\nd\n"
            ),
            // A shared middle stays inside; diff3 must not split the coarse
            // region the way 2-way refinement does.
            Triple(
                "a\nb\nc\nd\ne\n",
                "a\nM1\nS2\nS3\nM4\ne\n",
                "a\nS1\nS2\nS3\nS4\ne\n"
            ),
            Triple("a\nb\nc\n", "a\nc\n", "a\nB\nc\n"),
            Triple("", "ours\n", "theirs\n"),
            Triple("a\nb", "a\nX", "a\nY"),
            Triple("a\r\nb\r\nc\r\n", "a\r\nX\r\nc\r\n", "a\r\nY\r\nc\r\n"),
            Triple(
                "a\nb\nc\nd\ne\nf\n",
                "a\nONE\nc\nd\ne\nTWO\nf\n",
                "a\nUNO\nc\nd\ne\nDOS\nf\n"
            ),
            Triple(
                "a\nb\n1\n2\n3\nc\n",
                "a\nOURS1\n1\n2\n3\nOURS2\n",
                "a\nTHEIRS1\n1\n2\n3\nTHEIRS2\n"
            )
        )
        for (style in listOf(ConflictStyle.DIFF3, ConflictStyle.ZDIFF3)) {
            for ((base, ours, theirs) in cases) {
                // The tree merge enables merge-file simplification, but Git
                // forces diff3/zdiff3 back to EAGER, so it must not apply.
                assertMatchesGit(
                    base.encodeToByteArray(),
                    ours.encodeToByteArray(),
                    theirs.encodeToByteArray(),
                    mergeFileStyle = true,
                    conflictStyle = style
                )
            }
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

    private fun initRepository(directory: Path) {
        Files.createDirectories(directory)
        git(directory, "init", "-q", "-b", "main")
        git(directory, "config", "user.name", "Alice")
        git(directory, "config", "user.email", "alice@example.com")
    }

    private fun write(directory: Path, name: String, text: String) {
        Files.writeString(directory.resolve(name), text)
    }

    private fun commitAll(directory: Path, message: String) {
        git(directory, "add", "-A")
        git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

    private fun git(directory: Path, vararg args: String) {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
    }

    private fun runGit(directory: Path, vararg args: String): GitResult {
        val builder = ProcessBuilder(listOf("git", "-c", "core.autocrlf=false") + args)
        builder.directory(directory.toFile())
        builder.environment().apply {
            remove("GIT_DIR")
            remove("GIT_WORK_TREE")
            remove("GIT_INDEX_FILE")
            remove("GIT_OBJECT_DIRECTORY")
            remove("GIT_ALTERNATE_OBJECT_DIRECTORIES")
            isolatedEnvironment()
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun MutableMap<String, String>.isolatedEnvironment() {
        put("GIT_CONFIG_NOSYSTEM", "1")
        put("GIT_CONFIG_GLOBAL", "/dev/null")
        put("GIT_CONFIG_SYSTEM", "/dev/null")
        put("GIT_ATTR_NOSYSTEM", "1")
        put("GIT_TERMINAL_PROMPT", "0")
        put("GIT_PAGER", "cat")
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
                try {
                    Files.walk(directory).use { stream ->
                        stream.sorted(Comparator.reverseOrder()).forEach {
                            try {
                                Files.deleteIfExists(it)
                            } catch (_: IOException) {
                                // Git's background maintenance can remove lock files
                                // while the directory is being cleaned up.
                            }
                        }
                    }
                } catch (_: IOException) {
                    // The temporary directory can disappear concurrently.
                } catch (_: UncheckedIOException) {
                    // Files.walk can discover an entry that disappears before deletion.
                }
            }
        }
    }

    private companion object {
        const val FILE_NAME = "f.txt"
    }
}
