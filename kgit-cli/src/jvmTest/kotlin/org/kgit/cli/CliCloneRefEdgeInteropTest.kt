package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interoperability for clone destination handling, reflogs, and the small
 * `update-ref`/`show-ref`/`rev-parse`/`gc` details that scripts depend on.
 */
@MutationTest
class CliCloneRefEdgeInteropTest {
    private fun kgOk(directory: Path, vararg args: String): CliResult {
        val result = runKg(directory, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }

    private fun gitOk(directory: Path, vararg args: String): String {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    @Test
    fun cloneDefaultDirectoryFollowsGitNameGuessing() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("g1")
            initGitRepository(source)
            commitFile(source)
            val expectedHead = gitOk(source, "rev-parse", "HEAD").trim()

            // `../g1/.git` uses the parent component name, not ".git".
            val gitWork = Files.createDirectory(root.resolve("git-work"))
            val kgitWork = Files.createDirectory(root.resolve("kgit-work"))
            assertEquals(
                0,
                runGit(gitWork, "clone", "-q", source.resolve(".git").toString()).exitCode
            )
            assertEquals(
                0,
                runKg(kgitWork, "clone", "-q", source.resolve(".git").toString()).exitCode
            )
            assertTrue(Files.isDirectory(gitWork.resolve("g1")))
            assertTrue(Files.isDirectory(kgitWork.resolve("g1")))
            assertEquals(
                expectedHead,
                gitOk(kgitWork.resolve("g1"), "rev-parse", "HEAD").trim()
            )

            // A trailing slash is ignored for naming.
            val slashGit = Files.createDirectory(root.resolve("slash-git"))
            val slashKgit = Files.createDirectory(root.resolve("slash-kgit"))
            val sourceWithSlash = source.toString() + "/"
            assertEquals(0, runGit(slashGit, "clone", "-q", sourceWithSlash).exitCode)
            assertEquals(0, runKg(slashKgit, "clone", "-q", sourceWithSlash).exitCode)
            assertTrue(Files.isDirectory(slashGit.resolve("g1")))
            assertTrue(Files.isDirectory(slashKgit.resolve("g1")))

            // "." is used as the destination itself and hits the existing
            // directory check; ".git" cannot produce a name at all.
            val dot = runKg(source, "clone", ".")
            assertEquals(128, dot.exitCode)
            assertTrue(
                dot.stderr.contains("already exists") ||
                    dot.stderr.contains("destination"),
                dot.stderr
            )

            val dotGit = runKg(source, "clone", ".git")
            assertEquals(128, dotGit.exitCode)
            assertTrue(
                dotGit.stderr.contains("No directory name could be guessed."),
                dotGit.stderr
            )
            val gitDotGit = runGit(source, "clone", ".git")
            assertEquals(gitDotGit.exitCode, dotGit.exitCode)
            assertTrue(gitDotGit.stderr.contains("No directory name could be guessed."))
        }
    }

    @Test
    fun cloneWritesThroughSymlinkAndKeepsDestinationPermissions() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source)

            val real = Files.createDirectory(root.resolve("real"))
            val link = Files.createSymbolicLink(root.resolve("link"), Path.of("real"))
            val result = runKg(root, "clone", "-q", source.toString(), "link")
            assertEquals(0, result.exitCode, result.stderr)
            assertTrue(Files.isSymbolicLink(link), "the destination symlink must remain")
            assertTrue(Files.isRegularFile(real.resolve("hello.txt")))
            assertEquals("", gitOk(real, "status", "--porcelain"))

            val posix = runCatching { Files.getPosixFilePermissions(root) }.isSuccess
            assumeTrue(posix, "POSIX permissions are not available")

            // A pre-existing empty destination keeps its original mode.
            val existing = Files.createDirectory(root.resolve("existing"))
            Files.setPosixFilePermissions(
                existing,
                PosixFilePermissions.fromString("rwx------")
            )
            assertEquals(
                0,
                runKg(root, "clone", "-q", source.toString(), "existing").exitCode
            )
            assertEquals(
                PosixFilePermissions.fromString("rwx------"),
                Files.getPosixFilePermissions(existing)
            )

            // A fresh destination follows the umask rather than inheriting
            // Files.createTempDirectory's private 0700 mode.
            val probe = Files.createDirectory(root.resolve("probe"))
            val expectedMode = Files.getPosixFilePermissions(probe)
            assertEquals(
                0,
                runKg(root, "clone", "-q", source.toString(), "fresh").exitCode
            )
            assertEquals(expectedMode, Files.getPosixFilePermissions(root.resolve("fresh")))
        }
    }

    @Test
    fun cloneReflogHasCurrentTimeIdentityAndOriginHead() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source)
            val destination = root.resolve("cloned")
            val env = mapOf(
                "GIT_COMMITTER_NAME" to "Clone User",
                "GIT_COMMITTER_EMAIL" to "clone@example.com"
            )
            val before = System.currentTimeMillis() / 1000L
            val result = runKg(
                root,
                "clone", "-q", source.toString(), destination.toString(),
                env = env
            )
            assertEquals(0, result.exitCode, result.stderr)
            val after = System.currentTimeMillis() / 1000L

            val headLog = Files.readString(destination.resolve(".git/logs/HEAD"))
            val originLog = Files.readString(
                destination.resolve(".git/logs/refs/remotes/origin/HEAD")
            )
            val line = headLog.trimEnd('\n')
            val match = Regex(
                "^0{40} [0-9a-f]{40} Clone User <clone@example\\.com> (\\d+) [+-]\\d{4}" +
                    "\\tclone: from .+$"
            ).matchEntire(line)
            assertTrue(match != null, "unexpected reflog line: $line")
            val timestamp = match.groupValues[1].toLong()
            assertTrue(
                timestamp in before..after,
                "reflog timestamp $timestamp not in $before..$after"
            )
            assertEquals(line, originLog.trimEnd('\n'))

            val gitReflog = runGit(destination, "reflog", "show", "HEAD")
            assertEquals(0, gitReflog.exitCode, gitReflog.stderr)
            assertTrue(gitReflog.stdoutText().contains("clone: from"), gitReflog.stderr)
        }
    }

    @Test
    fun updateRefWritesAndDeletesReflogsLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            Files.writeString(repo.resolve("second.txt"), "second\n")
            gitOk(repo, "add", "second.txt")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")
            val first = gitOk(repo, "rev-parse", "HEAD~1").trim()
            val second = gitOk(repo, "rev-parse", "HEAD").trim()

            // A same-value update is a no-op, but an explicit expected-old
            // value is still verified.
            assertEquals(
                0,
                runKg(repo, "update-ref", "refs/heads/main", second, second).exitCode
            )
            assertEquals(
                128,
                runKg(repo, "update-ref", "refs/heads/main", second, first).exitCode
            )

            assertEquals(
                0,
                runKg(
                    repo,
                    "update-ref", "-m", "kgit test reason",
                    "refs/heads/topic", first
                ).exitCode
            )
            val topicLog = repo.resolve(".git/logs/refs/heads/topic")
            val firstLines = Files.readAllLines(topicLog)
            assertEquals(1, firstLines.size)
            assertTrue(
                firstLines[0].startsWith("${"0".repeat(40)} $first "),
                firstLines[0]
            )
            assertTrue(firstLines[0].endsWith("\tkgit test reason"), firstLines[0])
            assertTrue(
                gitOk(repo, "reflog", "show", "refs/heads/topic")
                    .contains("kgit test reason")
            )

            assertEquals(
                0,
                runKg(
                    repo,
                    "update-ref", "-m", "move it",
                    "refs/heads/topic", second
                ).exitCode
            )
            val secondLines = Files.readAllLines(topicLog)
            assertEquals(2, secondLines.size)
            assertTrue(secondLines[1].startsWith("$first $second "), secondLines[1])
            assertTrue(secondLines[1].endsWith("\tmove it"), secondLines[1])

            assertEquals(
                0,
                runKg(repo, "update-ref", "-d", "refs/heads/topic").exitCode
            )
            assertFalse(Files.exists(topicLog), "deleting a ref must delete its reflog")

            // false suppresses new entries.
            gitOk(repo, "config", "core.logAllRefUpdates", "false")
            assertEquals(
                0,
                runKg(repo, "update-ref", "refs/heads/nolog", first).exitCode
            )
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/heads/nolog")))

            // always extends logging beyond the standard ref namespaces.
            gitOk(repo, "config", "core.logAllRefUpdates", "always")
            assertEquals(
                0,
                runKg(repo, "update-ref", "-m", "always", "refs/foo/bar", second).exitCode
            )
            val customLog = repo.resolve(".git/logs/refs/foo/bar")
            assertTrue(Files.isRegularFile(customLog))
            assertTrue(Files.readString(customLog).endsWith("\talways\n"))
        }
    }

    @Test
    fun gcOutputNamesTheRealPackPathAndEmptyRepositoryMessageMatchesGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)

            val result = kgOk(repo, "gc")
            val stdout = result.stderr
            assertEquals("", result.stdoutText())
            assertTrue(
                Regex(
                    "^Packed \\d+ objects into \\.git/objects/pack/" +
                        "pack-[0-9a-f]+\\.pack \\(\\d+ bytes\\)\\.\\n" +
                        "Removed \\d+ loose objects\\.$"
                ).matches(stdout.trimEnd('\n')),
                stdout
            )
            assertTrue(Files.isDirectory(repo.resolve(".git/objects/pack")))

            val empty = root.resolve("empty")
            assertEquals(0, runKg(root, "init", "-q", empty.toString()).exitCode)
            val emptyGc = kgOk(empty, "gc")
            assertEquals("Nothing new to pack.\n", emptyGc.stderr)
            assertEquals("", emptyGc.stdoutText())
        }
    }

    @Test
    fun statusUntrackedModesAndRevParseEdgeCasesMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/a.txt"), "a\n")
            Files.writeString(repo.resolve("dir/b.txt"), "b\n")

            val expected = runGit(repo, "status", "--porcelain", "-u").stdoutText()
            assertEquals(
                expected,
                kgOk(repo, "status", "--porcelain", "-u").stdoutText()
            )
            assertEquals(
                expected,
                kgOk(repo, "status", "--porcelain", "--untracked-files").stdoutText()
            )
            assertTrue(expected.contains("?? dir/a.txt"), expected)

            for (length in listOf(0, 1, 3, 4, 40, 41, 100)) {
                val gitShort = runGit(repo, "rev-parse", "--short=$length", "HEAD")
                val kgitShort = runKg(repo, "rev-parse", "--short=$length", "HEAD")
                assertEquals(gitShort.exitCode, kgitShort.exitCode, "--short=$length")
                assertEquals(gitShort.stdoutText(), kgitShort.stdoutText(), "--short=$length")
            }

            val missing = runKg(
                repo,
                "rev-parse", "--verify", "--quiet", "refs/heads/missing"
            )
            assertEquals(1, missing.exitCode)
            assertContentEquals(ByteArray(0), missing.stdout)
            assertEquals("", missing.stderr)

            val gitMissing = runGit(
                repo,
                "rev-parse", "--verify", "--quiet", "refs/heads/missing"
            )
            assertEquals(gitMissing.exitCode, missing.exitCode)
            assertContentEquals(gitMissing.stdout, missing.stdout)
            assertEquals(gitMissing.stderr, missing.stderr)

            val head = runKg(repo, "rev-parse", "--verify", "--quiet", "HEAD")
            assertEquals(0, head.exitCode, head.stderr)
            assertEquals(gitOk(repo, "rev-parse", "HEAD"), head.stdoutText())
        }
    }

    @Test
    fun showRefPatternsDereferenceExistsAndHashLengthMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            gitOk(repo, "branch", "dev")
            gitOk(repo, "tag", "v1")
            gitOk(repo, "-c", "tag.gpgSign=false", "tag", "-a", "v2", "-m", "annotated")

            val cases = listOf(
                listOf("show-ref", "refs/*"),
                listOf("show-ref", "refs/heads/*"),
                listOf("show-ref", "main"),
                listOf("show-ref", "heads/main"),
                listOf("show-ref", "--branches"),
                listOf("show-ref", "--hash=0", "refs/heads/main"),
                listOf("show-ref", "--hash=7", "refs/heads/main"),
                listOf("show-ref", "-d"),
                listOf("show-ref", "--hash=7", "-d", "refs/tags/v2"),
                listOf("show-ref", "--heads", "--tags")
            )
            for (arguments in cases) {
                val gitResult = runGit(repo, *arguments.toTypedArray())
                val kgitResult = runKg(repo, *arguments.toTypedArray())
                assertEquals(gitResult.exitCode, kgitResult.exitCode, arguments.toString())
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    arguments.toString()
                )
            }

            assertEquals(0, runKg(repo, "show-ref", "--exists", "refs/heads/main").exitCode)
            val missing = runKg(repo, "show-ref", "--exists", "refs/heads/missing")
            assertEquals(2, missing.exitCode)
            assertEquals("error: reference does not exist\n", missing.stderr)
            assertEquals(
                128,
                runKg(repo, "show-ref", "--exists", "refs/heads/main", "refs/heads/dev")
                    .exitCode
            )
        }
    }

    @Test
    fun worktreeCommandsRejectAnInvocationFromInsideTheGitDirectory() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            val dotGit = repo.resolve(".git")

            val commands = listOf(
                listOf("status", "--porcelain"),
                listOf("reset", "--hard"),
                listOf("checkout", "main"),
                listOf("switch", "main"),
                listOf("add", "."),
                listOf("rm", "hello.txt"),
                listOf("commit", "-m", "x"),
                listOf("merge", "main"),
                listOf("diff")
            )
            for (command in commands) {
                val gitResult = runGit(dotGit, *command.toTypedArray())
                val kgitResult = runKg(dotGit, *command.toTypedArray())
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    "kgit ${command.joinToString(" ")}: ${kgitResult.stderr}"
                )
                assertEquals(128, kgitResult.exitCode, command.joinToString(" "))
                assertTrue(
                    kgitResult.stderr.contains("this operation must be run in a work tree"),
                    "kgit ${command.joinToString(" ")}: ${kgitResult.stderr}"
                )
            }

            val topLevel = runKg(dotGit, "rev-parse", "--show-toplevel")
            assertEquals(128, topLevel.exitCode)
            assertTrue(topLevel.stderr.contains("must be run in a work tree"))
            assertEquals(128, runGit(dotGit, "rev-parse", "--show-toplevel").exitCode)

            // Index-only commands still work from inside the Git directory.
            assertEquals(0, runKg(dotGit, "diff", "--cached").exitCode)
            assertEquals(0, runKg(dotGit, "log", "-1", "--oneline").exitCode)

            val missingC = runKg(repo, "-C", "does-not-exist", "status")
            assertEquals(128, missingC.exitCode)
            assertTrue(missingC.stderr.contains("cannot change to"), missingC.stderr)
            assertEquals(128, runGit(repo, "-C", "does-not-exist", "status").exitCode)
        }
    }
}
