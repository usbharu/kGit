package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage3AInteropTest {
    @Test
    fun diffPlacesRepeatedLinesWhereGitPlacesThem() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo, "f", "a\nb\n", "old")
            commitFile(repo, "f", "b\na\nb\nb\n", "new")
            assertDiffMatches(repo, "diff", "HEAD^", "HEAD")
        }
    }

    @Test
    fun cachedDiffMatchesGitForTextModesBinaryUnicodeAndTypeChanges() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")

            Files.writeString(repo.resolve("a.txt"), numberedText())
            Files.writeString(repo.resolve("mode.txt"), "mode\n")
            Files.writeString(repo.resolve("delete.txt"), "delete\n")
            Files.writeString(repo.resolve("type.txt"), "file content")
            Files.writeString(repo.resolve("newline.txt"), "old")
            Files.writeString(repo.resolve("crlf.txt"), "one\r\ntwo\r\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("a.txt"), numberedText(changed = true))
            assertTrue(repo.resolve("mode.txt").toFile().setExecutable(true))
            Files.delete(repo.resolve("delete.txt"))
            Files.delete(repo.resolve("type.txt"))
            Files.createSymbolicLink(repo.resolve("type.txt"), Path.of("target"))
            Files.writeString(repo.resolve("newline.txt"), "new")
            Files.writeString(repo.resolve("crlf.txt"), "one\r\nTWO\r\n")
            Files.writeString(repo.resolve("new.txt"), "new file\n")
            Files.write(repo.resolve("empty.txt"), ByteArray(0))
            Files.write(repo.resolve("bin.dat"), byteArrayOf('b'.code.toByte(), 0, 'x'.code.toByte()))
            Files.writeString(repo.resolve("a b.txt"), "space\n")
            Files.writeString(repo.resolve("日本.txt"), "unicode\n")
            Files.writeString(repo.resolve("q\"name.txt"), "quote\n")
            Files.createSymbolicLink(repo.resolve("link.txt"), Path.of("a.txt"))
            git(repo, "add", "-A")

            val gitDiff = runGit(repo, "diff", "--cached", "--no-color")
            val kgitDiff = runKg(repo, "diff", "--cached")
            assertEquals(0, gitDiff.exitCode, gitDiff.stderr)
            assertEquals(0, kgitDiff.exitCode, kgitDiff.stderr)
            assertContentEquals(gitDiff.stdout, kgitDiff.stdout, kgitDiff.stdoutText())

            val gitNames = runGit(repo, "diff", "--cached", "--name-only")
            val kgitNames = runKg(repo, "diff", "--cached", "--name-only")
            assertEquals(gitNames.stdoutText(), kgitNames.stdoutText(), kgitNames.stderr)

            val gitStatus = runGit(repo, "diff", "--cached", "--name-status")
            val kgitStatus = runKg(repo, "diff", "--cached", "--name-status")
            assertEquals(gitStatus.stdoutText(), kgitStatus.stdoutText(), kgitStatus.stderr)

            val gitStat = runGit(repo, "diff", "--cached", "--stat")
            val kgitStat = runKg(repo, "diff", "--cached", "--stat")
            assertEquals(gitStat.stdoutText(), kgitStat.stdoutText(), kgitStat.stderr)

            assertEquals(
                runGit(repo, "diff", "--cached", "HEAD", "--no-color").stdoutText(),
                runKg(repo, "diff", "--cached", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "diff", "--cached", "HEAD~0", "--name-status").stdoutText(),
                runKg(repo, "diff", "--cached", "HEAD~0", "--name-status").stdoutText()
            )

            assertEquals(
                runGit(repo, "diff", "--cached", "-U0", "--no-color").stdoutText(),
                runKg(repo, "diff", "--cached", "-U0").stdoutText()
            )
            assertEquals(
                runGit(repo, "diff", "--cached", "-U1", "--no-color").stdoutText(),
                runKg(repo, "diff", "--cached", "-U1").stdoutText()
            )

            git(repo, "config", "core.quotepath", "false")
            assertEquals(
                runGit(repo, "diff", "--cached", "--no-color").stdoutText(),
                runKg(repo, "diff", "--cached").stdoutText()
            )
            assertEquals(
                runGit(repo, "diff", "--cached", "--name-only").stdoutText(),
                runKg(repo, "diff", "--cached", "--name-only").stdoutText()
            )
        }
    }

    @Test
    fun cachedDiffWorksBeforeTheFirstCommit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            Files.write(repo.resolve("empty"), ByteArray(0))
            git(repo, "add", ".")

            assertEquals(
                runGit(repo, "diff", "--cached", "--no-color").stdoutText(),
                runKg(repo, "diff", "--cached").stdoutText()
            )
            assertEquals(
                runGit(repo, "diff", "--cached", "--stat").stdoutText(),
                runKg(repo, "diff", "--cached", "--stat").stdoutText()
            )
            assertEquals(
                runGit(repo, "diff", "--cached", "--name-status").stdoutText(),
                runKg(repo, "diff", "--cached", "--name-status").stdoutText()
            )
        }
    }

    @Test
    fun worktreeDiffAndRevisionComparisonsMatchGit() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")

            Files.writeString(repo.resolve("text.txt"), "one\n")
            Files.writeString(repo.resolve("delete.txt"), "delete\n")
            Files.writeString(repo.resolve("mode.sh"), "#!/bin/sh\n")
            Files.writeString(repo.resolve("type.txt"), "file content")
            Files.writeString(repo.resolve("tail.txt"), "tail")
            Files.createSymbolicLink(repo.resolve("link"), Path.of("one"))
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("text.txt"), "two\n")
            Files.delete(repo.resolve("delete.txt"))
            assertTrue(repo.resolve("mode.sh").toFile().setExecutable(true))
            Files.delete(repo.resolve("type.txt"))
            Files.createSymbolicLink(repo.resolve("type.txt"), Path.of("target"))
            Files.writeString(repo.resolve("tail.txt"), "tail changed")
            Files.delete(repo.resolve("link"))
            Files.createSymbolicLink(repo.resolve("link"), Path.of("two"))
            Files.writeString(repo.resolve("untracked.txt"), "untracked\n")

            assertDiffMatches(repo, "diff")
            assertDiffMatches(repo, "diff", "HEAD")

            Files.writeString(repo.resolve("intent.txt"), "intent\n")
            git(repo, "add", "-N", "intent.txt")
            git(repo, "add", "-N", "text.txt")
            assertDiffMatches(repo, "diff")
            assertDiffMatches(repo, "diff", "HEAD")
            assertEquals(
                runGit(repo, "diff", "--cached", "--no-color").stdoutText(),
                runKg(repo, "diff", "--cached").stdoutText()
            )

            val gitNames = runGit(repo, "diff", "--name-only")
            val kgitNames = runKg(repo, "diff", "--name-only")
            assertEquals(gitNames.stdoutText(), kgitNames.stdoutText(), kgitNames.stderr)

            val gitStatus = runGit(repo, "diff", "--name-status")
            val kgitStatus = runKg(repo, "diff", "--name-status")
            assertEquals(gitStatus.stdoutText(), kgitStatus.stdoutText(), kgitStatus.stderr)

            val gitStat = runGit(repo, "diff", "--stat")
            val kgitStat = runKg(repo, "diff", "--stat")
            assertEquals(gitStat.stdoutText(), kgitStat.stdoutText(), kgitStat.stderr)

            assertDiffMatches(repo, "diff", "-U1")
            assertDiffMatches(repo, "diff", "--unified=0")

            git(repo, "add", "-A")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")
            assertDiffMatches(repo, "diff", "HEAD^", "HEAD")
            assertDiffMatches(repo, "diff", "HEAD^..HEAD")
        }
    }

    @Test
    fun showMatchesGitHeadersAndDiff() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "one\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "root subject")
            val rootCommit = git(repo, "rev-parse", "HEAD").trim()

            Files.writeString(repo.resolve("a.txt"), "two\n")
            Files.writeString(repo.resolve("b.txt"), "b\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second subject\n\nbody line")

            assertEquals(
                runGit(repo, "show", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--no-color", rootCommit).stdoutText(),
                runKg(repo, "show", rootCommit).stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--stat", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--stat", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--name-only", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--name-only", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--name-status", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--name-status", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--format=%H %s", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--format=%H %s", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--format=%h%n%s%n", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--format=%h%n%s%n", "HEAD").stdoutText()
            )

            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "--allow-empty", "-m", "empty")
            assertEquals(
                runGit(repo, "show", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--stat", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--stat", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--format=%H", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--format=%H", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--format=%H%n", "--no-color", "HEAD").stdoutText(),
                runKg(repo, "show", "--format=%H%n", "HEAD").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--no-color", "HEAD", "HEAD~1").stdoutText(),
                runKg(repo, "show", "HEAD", "HEAD~1").stdoutText()
            )
            assertEquals(
                runGit(repo, "show", "--stat", "--no-color", "HEAD", "HEAD~1").stdoutText(),
                runKg(repo, "show", "--stat", "HEAD", "HEAD~1").stdoutText()
            )
        }
    }

    @Test
    fun revisionSuffixMatrixMatchesGit() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("file.txt"), "one\n")
            Files.writeString(repo.resolve("dir/inner.txt"), "inner\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "one")
            val first = git(repo, "rev-parse", "HEAD").trim()

            Files.writeString(repo.resolve("file.txt"), "two\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "two")
            val second = git(repo, "rev-parse", "HEAD").trim()
            git(repo, "-c", "tag.gpgSign=false", "tag", "-a", "v1", "-m", "tag v1")

            git(repo, "checkout", "-q", "-b", "side", first)
            Files.writeString(repo.resolve("side.txt"), "side\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
            git(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("other.txt"), "other\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main")
            git(
                repo,
                "-c", "commit.gpgsign=false",
                "merge", "-q", "--no-ff", "side", "-m", "merge side"
            )

            val validSpecs = listOf(
                "HEAD", "@", "main", "refs/heads/main", second,
                "HEAD^", "HEAD^0", "HEAD^1", "HEAD^2", "HEAD~1", "HEAD~2",
                "HEAD^{}", "HEAD^{commit}", "HEAD^{tree}", "HEAD^{object}", "HEAD:",
                "HEAD:file.txt", "HEAD:dir", "HEAD:dir/inner.txt",
                "HEAD^{tree}:dir/inner.txt",
                "v1", "v1^{}", "v1^{commit}", "v1^{tree}", "v1^{tag}", "v1^{object}",
                "v1^0", "v1^", "v1~1"
            )
            for (spec in validSpecs) {
                val gitResult = runGit(repo, "rev-parse", spec)
                val kgitResult = runKg(repo, "rev-parse", spec)
                assertEquals(gitResult.exitCode, kgitResult.exitCode, "rev-parse $spec: ${kgitResult.stderr}")
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), "rev-parse $spec")
            }

            for (spec in listOf("HEAD^3", "HEAD~99", "HEAD:nope", "deadbeef", "v1^{blob}")) {
                val gitResult = runGit(repo, "rev-parse", spec)
                val kgitResult = runKg(repo, "rev-parse", spec)
                assertEquals(gitResult.exitCode, kgitResult.exitCode, "rev-parse $spec")
                assertTrue(kgitResult.stderr.startsWith("fatal: "), kgitResult.stderr)
            }

            val missing = "1234567890123456789012345678901234567890"
            assertEquals(
                git(repo, "rev-parse", missing),
                runKg(repo, "rev-parse", missing).stdoutText()
            )
            val gitVerifyFull = runGit(repo, "rev-parse", "--verify", missing)
            val kgitVerifyFull = runKg(repo, "rev-parse", "--verify", missing)
            assertEquals(gitVerifyFull.exitCode, kgitVerifyFull.exitCode)
            assertEquals(gitVerifyFull.stdoutText(), kgitVerifyFull.stdoutText())

            val gitVerifyAbbrev = runGit(repo, "rev-parse", "--verify", missing.substring(0, 7))
            val kgitVerifyAbbrev = runKg(repo, "rev-parse", "--verify", missing.substring(0, 7))
            assertEquals(gitVerifyAbbrev.exitCode, kgitVerifyAbbrev.exitCode)

            for (length in listOf(1, 3, 4, 7, 10)) {
                assertEquals(
                    runGit(repo, "rev-parse", "--short=$length", "HEAD").stdoutText(),
                    runKg(repo, "rev-parse", "--short=$length", "HEAD").stdoutText(),
                    "--short=$length"
                )
            }

            for (shortArgs in listOf(
                listOf("--short", "HEAD", "HEAD~1"),
                listOf("--short", "HEAD~1..HEAD", "HEAD")
            )) {
                val gitResult = runGit(repo, "rev-parse", *shortArgs.toTypedArray())
                val kgitResult = runKg(repo, "rev-parse", *shortArgs.toTypedArray())
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    "rev-parse ${shortArgs.joinToString(" ")}"
                )
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    "rev-parse ${shortArgs.joinToString(" ")}"
                )
            }

            for (range in listOf("$first..HEAD", "HEAD~2..HEAD", "HEAD^..HEAD^2")) {
                val gitResult = runGit(repo, "rev-parse", range)
                val kgitResult = runKg(repo, "rev-parse", range)
                assertEquals(gitResult.exitCode, kgitResult.exitCode, "rev-parse $range")
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), "rev-parse $range")

                val gitShort = runGit(repo, "rev-parse", "--short", range)
                val kgitShort = runKg(repo, "rev-parse", "--short", range)
                assertEquals(gitShort.exitCode, kgitShort.exitCode, "rev-parse --short $range")
                // kGit validates the single-revision constraint before writing
                // anything to stdout, unlike Git's partial output.
                assertEquals("", kgitShort.stdoutText(), "rev-parse --short $range")

                val gitVerifyRange = runGit(repo, "rev-parse", "--verify", range)
                val kgitVerifyRange = runKg(repo, "rev-parse", "--verify", range)
                assertEquals(gitVerifyRange.exitCode, kgitVerifyRange.exitCode, "rev-parse --verify $range")
                assertEquals("", kgitVerifyRange.stdoutText(), "rev-parse --verify $range")
            }
        }
    }

    @Test
    fun logRangesFirstParentAndMultipleStartsMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "one\n")
            git(repo, "add", ".")
            commitAt(repo, "one", 1_700_000_000)

            Files.writeString(repo.resolve("a.txt"), "two\n")
            git(repo, "add", ".")
            commitAt(repo, "two", 1_700_000_100)
            git(repo, "branch", "side")

            Files.writeString(repo.resolve("b.txt"), "main\n")
            git(repo, "add", ".")
            commitAt(repo, "main", 1_700_000_200)

            git(repo, "checkout", "-q", "side")
            Files.writeString(repo.resolve("side.txt"), "side\n")
            git(repo, "add", ".")
            commitAt(repo, "side", 1_700_000_300)
            git(repo, "checkout", "-q", "main")
            runGit(
                repo,
                "-c", "commit.gpgsign=false",
                "merge", "-q", "--no-ff", "side", "-m", "merge",
                environment = mapOf(
                    "GIT_AUTHOR_NAME" to "Alice",
                    "GIT_AUTHOR_EMAIL" to "alice@example.com",
                    "GIT_AUTHOR_DATE" to "@1700000400 +0000",
                    "GIT_COMMITTER_NAME" to "Alice",
                    "GIT_COMMITTER_EMAIL" to "alice@example.com",
                    "GIT_COMMITTER_DATE" to "@1700000400 +0000"
                )
            ).also { check(it.exitCode == 0) { it.stderr } }
            git(repo, "-c", "tag.gpgSign=false", "tag", "-a", "v1", "-m", "v1", "HEAD~1")

            val commands = listOf(
                listOf("log"),
                listOf("log", "--oneline"),
                listOf("log", "--oneline", "--first-parent"),
                listOf("log", "--oneline", "HEAD~2..HEAD"),
                listOf("log", "--oneline", "^side", "HEAD"),
                listOf("log", "--oneline", "main", "side"),
                listOf("log", "--oneline", "--all"),
                listOf("log", "--oneline", "-n", "2"),
                listOf("log", "--oneline", "--max-count=3"),
                listOf("log", "--oneline", "HEAD^..HEAD^2")
            )
            for (command in commands) {
                val gitResult = runGit(repo, *command.toTypedArray())
                val kgitResult = runKg(repo, *command.toTypedArray())
                assertEquals(0, gitResult.exitCode, gitResult.stderr)
                assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), command.joinToString(" "))
            }

            git(
                repo,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "--allow-empty", "--allow-empty-message", "-m", ""
            )
            assertEquals(
                runGit(repo, "log").stdoutText(),
                runKg(repo, "log").stdoutText()
            )

            git(repo, "checkout", "-q", "--detach")
            Files.writeString(repo.resolve("detached.txt"), "detached\n")
            git(repo, "add", "detached.txt")
            commitAt(repo, "detached", 1_700_000_500)
            assertEquals(
                runGit(repo, "log", "--all", "--oneline").stdoutText(),
                runKg(repo, "log", "--all", "--oneline").stdoutText()
            )
        }
    }

    @Test
    fun diffFromSubdirectoryUsesRootRelativePathsAndInvocationRelativePathspecs() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("sub"))
            Files.writeString(repo.resolve("top.txt"), "top\n")
            Files.writeString(repo.resolve("sub/a.txt"), "a\n")
            Files.writeString(repo.resolve("sub/b.txt"), "b\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("top.txt"), "top changed\n")
            Files.writeString(repo.resolve("sub/a.txt"), "a changed\n")
            Files.writeString(repo.resolve("sub/b.txt"), "b changed\n")
            val subdir = repo.resolve("sub")

            assertEquals(
                runGit(subdir, "diff", "--no-color").stdoutText(),
                runKg(subdir, "diff").stdoutText()
            )
            assertEquals(
                runGit(subdir, "diff", "--no-color", "--", "a.txt").stdoutText(),
                runKg(subdir, "diff", "--", "a.txt").stdoutText()
            )
            assertEquals(
                runGit(subdir, "diff", "--no-color", "--stat").stdoutText(),
                runKg(subdir, "diff", "--stat").stdoutText()
            )
            assertEquals(
                runGit(subdir, "diff", "--no-color", "--name-only").stdoutText(),
                runKg(subdir, "diff", "--name-only").stdoutText()
            )
        }
    }

    private fun assertDiffMatches(repo: Path, vararg args: String) {
        val gitResult = runGit(repo, *args.toList().plus("--no-color").toTypedArray())
        val kgitArgs = args.toList().filter { it != "--no-color" }.toTypedArray()
        val kgitResult = runKg(repo, *kgitArgs)
        assertEquals(0, gitResult.exitCode, gitResult.stderr)
        assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
        assertContentEquals(gitResult.stdout, kgitResult.stdout, kgitResult.stdoutText())
    }

    private fun commitAt(repo: Path, message: String, epoch: Long) {
        runGit(
            repo,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "--allow-empty", "-m", message,
            environment = mapOf(
                "GIT_AUTHOR_NAME" to "Alice",
                "GIT_AUTHOR_EMAIL" to "alice@example.com",
                "GIT_AUTHOR_DATE" to "@$epoch +0000",
                "GIT_COMMITTER_NAME" to "Alice",
                "GIT_COMMITTER_EMAIL" to "alice@example.com",
                "GIT_COMMITTER_DATE" to "@$epoch +0000"
            )
        ).also { check(it.exitCode == 0) { it.stderr } }
    }

    private fun numberedText(changed: Boolean = false): String = buildString {
        for (line in 1..16) {
            val text = when {
                changed && line == 1 -> "ONE"
                changed && line == 16 -> "SIXTEEN"
                else -> "line $line"
            }
            append(text)
            append('\n')
        }
    }

    private fun assumePosix() {
        assumeTrue(System.getProperty("os.name").lowercase() !in setOf("windows"), "POSIX only")
    }

    private fun supportsSymlinks(directory: Path): Boolean = try {
        val probe = directory.resolve(".kgit-symlink-probe")
        Files.createSymbolicLink(probe, Path.of("probe-target"))
        Files.deleteIfExists(probe)
        true
    } catch (_: Exception) {
        false
    }
}
