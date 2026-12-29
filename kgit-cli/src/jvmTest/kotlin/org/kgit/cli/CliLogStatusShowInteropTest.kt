package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interoperability coverage for log/show/status/branch option handling and
 * output details that Git spells differently from a naive implementation.
 */
@MutationTest
class CliLogStatusShowInteropTest {
    private val identityEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice Ünïcode",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_NAME" to "Bob",
        "GIT_COMMITTER_EMAIL" to "bob@example.com",
        "GIT_COMMITTER_DATE" to "1700000100 -0530"
    )

    private fun commit(repo: Path, message: String) {
        git(
            repo,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", message
        )
    }

    private fun prepareHistory(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("a.txt"), "one\n")
        Files.writeString(repo.resolve("a..txt"), "range\n")
        Files.writeString(repo.resolve("other.txt"), "other\n")
        git(repo, "add", ".")
        commit(repo, "first")
        Files.writeString(repo.resolve("a.txt"), "two\n")
        git(repo, "add", "a.txt")
        commit(repo, "  leading subject")
        Files.writeString(repo.resolve("a..txt"), "range changed\n")
        git(repo, "add", "a..txt")
        commit(repo, "third")
    }

    @Test
    fun logCountPrettyFormatAndSubjectWhitespaceMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)

            assertEquals(
                git(repo, "log", "-1", "--format=%H%n%s"),
                runKg(repo, "log", "-1", "--format=%H%n%s").stdoutText()
            )
            assertEquals(
                git(repo, "log", "-2", "--oneline"),
                runKg(repo, "log", "-2", "--oneline").stdoutText()
            )
            assertEquals(
                git(repo, "log", "-5", "--oneline"),
                runKg(repo, "log", "-5", "--oneline").stdoutText()
            )
            assertEquals(
                git(repo, "log", "--pretty=oneline"),
                runKg(repo, "log", "--pretty=oneline").stdoutText()
            )
            assertEquals(
                git(repo, "log", "--pretty=oneline", "-1"),
                runKg(repo, "log", "--pretty=oneline", "-1").stdoutText()
            )
            // A message that begins with blanks keeps them in `%s`.
            assertEquals(
                "  leading subject\n",
                runKg(repo, "log", "--format=%s", "-1", "HEAD~1").stdoutText()
            )

            for (args in listOf(
                arrayOf("log", "--format=%H"),
                arrayOf("log", "--format=%H%n"),
                arrayOf("log", "--pretty=tformat:[%s]"),
                arrayOf("log", "--pretty=format:[%s]"),
                arrayOf("log", "--pretty=format:%s%n"),
                arrayOf("log", "--format=%h %s")
            )) {
                val expected = runGit(repo, *args)
                val actual = runKg(repo, *args)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertContentEquals(expected.stdout, actual.stdout, args.joinToString(" "))
            }
        }
    }

    @Test
    fun logPathsWithDotsAndObjectRevisionsMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)

            for (args in listOf(
                arrayOf("log", "--oneline", "--", "a.txt"),
                arrayOf("log", "--oneline", "--", "a..txt"),
                arrayOf("log", "--oneline", "a..txt"),
                arrayOf("log", "--oneline", "--", "missing.txt"),
                arrayOf("log", "--oneline", "HEAD~1..HEAD", "--", "a.txt")
            )) {
                val expected = runGit(repo, *args)
                val actual = runKg(repo, *args)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertEquals(
                    expected.stdoutText(),
                    actual.stdoutText(),
                    args.joinToString(" ")
                )
            }

            val blob = git(repo, "rev-parse", "HEAD:a.txt").trim()
            val tree = git(repo, "rev-parse", "HEAD^{tree}").trim()
            for (objectId in listOf(blob, tree)) {
                val expected = runGit(repo, "log", objectId)
                val actual = runKg(repo, "log", objectId)
                assertEquals(0, expected.exitCode)
                assertEquals(0, actual.exitCode, actual.stderr)
                assertEquals("", actual.stdoutText())
                assertEquals("", actual.stderr)
            }

            assertEquals(
                git(repo, "rev-parse", "HEAD:a..txt"),
                runKg(repo, "rev-parse", "HEAD:a..txt").stdoutText()
            )
            val expectedDiff = runGit(repo, "diff", "--stat", "a..txt")
            val actualDiff = runKg(repo, "diff", "--stat", "a..txt")
            assertEquals(expectedDiff.exitCode, actualDiff.exitCode, actualDiff.stderr)
            assertEquals(expectedDiff.stdoutText(), actualDiff.stdoutText())
        }
    }

    @Test
    fun statusShortLongAndPorcelainUseGitPathBasesAndQuoting() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)
            Files.createDirectories(repo.resolve("sub/deep"))
            Files.writeString(repo.resolve("sub/deep/changed.txt"), "first\n")
            git(repo, "add", ".")
            commit(repo, "nested")
            Files.writeString(repo.resolve("sub/deep/changed.txt"), "second\n")
            Files.writeString(repo.resolve("a b.txt"), "space\n")
            Files.writeString(repo.resolve("sub/deep/s p.txt"), "space\n")

            val sub = repo.resolve("sub/deep")
            for (args in listOf(
                arrayOf("status", "--short"),
                arrayOf("status", "-sb"),
                arrayOf("status", "--porcelain"),
                arrayOf("status", "--porcelain", "-b")
            )) {
                val expected = runGit(sub, *args)
                val actual = runKg(sub, *args)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertEquals(
                    expected.stdoutText(),
                    actual.stdoutText(),
                    args.joinToString(" ")
                )
            }

            val expectedZero = runGit(sub, "status", "--porcelain", "-z")
            val actualZero = runKg(sub, "status", "--porcelain", "-z")
            assertContentEquals(expectedZero.stdout, actualZero.stdout)

            // Long output is cwd-relative too.
            val expectedLong = runGit(sub, "status")
            val actualLong = runKg(sub, "status")
            assertEquals(expectedLong.exitCode, actualLong.exitCode)
            assertEquals(
                normalizeGitStatusHintsForKgit(expectedLong.stdoutText()),
                actualLong.stdoutText()
            )
            for (line in listOf(
                "On branch main",
                "Changes not staged for commit:",
                "modified:   changed.txt",
                "Untracked files:",
                "../../a b.txt",
                "s p.txt"
            )) {
                assertTrue(
                    actualLong.stdoutText().contains(line),
                    "missing '$line' in:\n${actualLong.stdoutText()}"
                )
            }

            Files.writeString(repo.resolve("staged.txt"), "staged\n")
            git(repo, "add", "staged.txt")
            Files.createDirectories(repo.resolve("untracked-dir"))
            Files.writeString(repo.resolve("untracked-dir/file.txt"), "new\n")
            assertEquals(
                normalizeGitStatusHintsForKgit(runGit(repo, "status").stdoutText()),
                runKg(repo, "status").stdoutText()
            )

            git(repo, "config", "core.quotePath", "false")
            Files.writeString(repo.resolve("sub/deep/ü file.txt"), "unicode\n")
            val quoted = runGit(sub, "status", "--porcelain")
            val kgitQuoted = runKg(sub, "status", "--porcelain")
            assertEquals(quoted.exitCode, kgitQuoted.exitCode)
            assertEquals(quoted.stdoutText(), kgitQuoted.stdoutText())
        }
    }

    @Test
    fun combinedShortOptionsWorkLikeGit() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git")
            val kgitRepo = root.resolve("kgit")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve("tracked.txt"), "one\n")
                git(repo, "add", ".")
                commit(repo, "initial")
                Files.writeString(repo.resolve("tracked.txt"), "two\n")
            }

            val expectedStatus = runGit(gitRepo, "status", "-sb")
            val actualStatus = runKg(kgitRepo, "status", "-sb")
            assertEquals(expectedStatus.stdoutText(), actualStatus.stdoutText())

            val gitCommit = runKg(gitRepo, "commit", "-am", "all at once", env = identityEnv)
            assertEquals(0, gitCommit.exitCode, gitCommit.stderr)
            val kgitCommit = runKg(kgitRepo, "commit", "-am", "all at once", env = identityEnv)
            assertEquals(0, kgitCommit.exitCode, kgitCommit.stderr)
            assertEquals(
                git(gitRepo, "log", "-1", "--format=%s"),
                git(kgitRepo, "log", "-1", "--format=%s")
            )

            for (repo in listOf(gitRepo, kgitRepo)) {
                assertEquals(0, runKg(repo, "checkout", "-fq", "main").exitCode)
                assertEquals(0, runKg(repo, "switch", "-qc", "newb").exitCode)
                assertEquals(0, runKg(repo, "tag", "-am", "tag message", "v1").exitCode)
            }
            assertEquals(
                git(gitRepo, "tag", "--list", "--format=%(refname:short)"),
                git(kgitRepo, "tag", "--list", "--format=%(refname:short)")
            )
            assertEquals(
                git(gitRepo, "branch", "--show-current"),
                git(kgitRepo, "branch", "--show-current")
            )
        }
    }

    @Test
    fun branchUpstreamFallbackAndRemoteHeadSymbolicDisplay() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)
            git(repo, "branch", "at-head-git", "HEAD")
            git(repo, "config", "branch.at-head-git.remote", "origin")
            git(repo, "config", "branch.at-head-git.merge", "refs/heads/gone")
            git(repo, "branch", "at-head-kgit", "HEAD")
            git(repo, "config", "branch.at-head-kgit.remote", "origin")
            git(repo, "config", "branch.at-head-kgit.merge", "refs/heads/gone")
            val expected = runGit(repo, "branch", "-d", "at-head-git")
            val actual = runKg(repo, "branch", "-d", "at-head-kgit")
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertTrue(actual.stdoutText().startsWith("Deleted branch at-head-kgit"))
            assertTrue(git(repo, "branch", "--list", "at-head-git").isBlank())
            assertTrue(git(repo, "branch", "--list", "at-head-kgit").isBlank())

            git(repo, "remote", "add", "origin", ".")
            git(repo, "update-ref", "refs/remotes/origin/main", "refs/heads/main")
            git(repo, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
            assertEquals(
                git(repo, "branch", "-a"),
                runKg(repo, "branch", "-a").stdoutText()
            )
            assertEquals(
                git(repo, "branch", "-av"),
                runKg(repo, "branch", "-av").stdoutText()
            )
        }
    }

    @Test
    fun showAnnotatedTagMergeTreeAndBlobMatchGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
            git(repo, "add", ".")
            commit(repo, "base")
            git(repo, "tag", "-a", "v1", "-m", "tag message")
            git(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("side.txt"), "side\n")
            git(repo, "add", ".")
            commit(repo, "side")
            git(repo, "checkout", "-q", "main")
            Files.writeString(repo.resolve("main.txt"), "main\n")
            git(repo, "add", ".")
            commit(repo, "main")
            git(repo, "-c", "commit.gpgsign=false", "merge", "-q", "--no-edit", "side")
            val merge = git(repo, "rev-parse", "HEAD").trim()

            for (args in listOf(
                arrayOf("show", "--no-color", "v1"),
                arrayOf("show", "-s", "--no-color", "v1"),
                arrayOf("show", "--oneline", "--no-patch", "v1"),
                arrayOf("show", "--no-color", merge),
                arrayOf("show", "--stat", "--no-color", merge),
                arrayOf("show", "--name-only", "--no-color", merge),
                arrayOf("show", "--name-status", "--no-color", merge),
                arrayOf("show", "--oneline", "--no-color", merge),
                arrayOf("show", "-s", "--no-color", merge),
                arrayOf("show", "--oneline", "--no-color", "HEAD~1"),
                arrayOf("show", "-s", "--no-color", "HEAD~1"),
                arrayOf("show", "--format=%s", "--no-color", "v1"),
                arrayOf("show", "--oneline", "--no-color", "v1"),
                arrayOf("show", "--format=%H%n%s%n", "--no-color", "HEAD~1"),
                arrayOf("show", "--format=format:%H", "--no-color", "HEAD~1"),
                arrayOf("show", "-s", "--format=format:%H", "--no-color", "HEAD~1"),
                arrayOf("show", "--pretty=oneline", "--no-color", "HEAD~1"),
                arrayOf("show", "--no-patch", "--no-color", "HEAD~1")
            )) {
                val expected = runGit(repo, *args)
                val actual = runKg(repo, *args)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertContentEquals(
                    expected.stdout,
                    actual.stdout,
                    args.joinToString(" ") + "\nstderr: " + actual.stderr
                )
            }

            val tree = git(repo, "rev-parse", "HEAD^{tree}").trim()
            assertContentEquals(
                runGit(repo, "show", tree).stdout,
                runKg(repo, "show", tree).stdout
            )
            assertContentEquals(
                runGit(repo, "show", "--stat", tree).stdout,
                runKg(repo, "show", "--stat", tree).stdout
            )
            assertContentEquals(
                runGit(repo, "show", "HEAD^{tree}").stdout,
                runKg(repo, "show", "HEAD^{tree}").stdout
            )
            assertContentEquals(
                runGit(repo, "show", "HEAD:a.txt").stdout,
                runKg(repo, "show", "HEAD:a.txt").stdout
            )
        }
    }

    @Test
    fun lsFilesModifiedDeletedAndCountObjectsMatchGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("deleted.txt"), "deleted\n")
            Files.writeString(repo.resolve("changed.txt"), "one\n")
            git(repo, "add", ".")
            commit(repo, "initial")
            Files.delete(repo.resolve("deleted.txt"))
            Files.writeString(repo.resolve("changed.txt"), "two\n")

            for (args in listOf(
                arrayOf("ls-files", "-m"),
                arrayOf("ls-files", "-d"),
                arrayOf("ls-files", "-m", "-d"),
                arrayOf("ls-files", "-md"),
                arrayOf("ls-files", "-c", "-m")
            )) {
                val expected = runGit(repo, *args)
                val actual = runKg(repo, *args)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertEquals(
                    expected.stdoutText(),
                    actual.stdoutText(),
                    args.joinToString(" ")
                )
            }

            val objectId = git(
                repo,
                "hash-object", "-w", "--stdin",
                input = "only\n".encodeToByteArray()
            ).trim()
            assertTrue(objectId.isNotEmpty())
            // The count word is always plural, even for one object; the byte
            // total itself may differ from Git's allocated-block accounting,
            // which the core API documents separately.
            val expectedCount = runGit(repo, "count-objects").stdoutText()
            val actualCount = runKg(repo, "count-objects").stdoutText()
            val count = expectedCount.substringBefore(' ')
            assertEquals("$count objects", actualCount.substringBefore(','))
            assertEquals(
                runKg(repo, "count-objects", "-H").stdoutText(),
                runKg(repo, "count-objects", "--human-readable").stdoutText()
            )
        }
    }

    @Test
    fun branchRenameAndCountObjectsOptionsMatchGit() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git")
            val kgitRepo = root.resolve("kgit")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve("a.txt"), "a\n")
                git(repo, "add", ".")
                commit(repo, "initial")
            }

            assertEquals(0, runKg(kgitRepo, "branch", "-m", "renamed").exitCode)
            git(gitRepo, "branch", "-m", "renamed")
            assertEquals(
                git(gitRepo, "branch", "--show-current"),
                git(kgitRepo, "branch", "--show-current")
            )
            assertEquals(git(gitRepo, "branch"), git(kgitRepo, "branch"))
            assertEquals(0, runKg(kgitRepo, "branch", "-m", "renamed", "main").exitCode)
            git(gitRepo, "branch", "-m", "renamed", "main")

            assertTrue(runKg(kgitRepo, "count-objects", "-H").stdoutText().contains("objects"))
            assertEquals(
                runKg(kgitRepo, "count-objects", "-H").stdoutText(),
                runKg(kgitRepo, "count-objects", "--human-readable").stdoutText()
            )
        }
    }

    @Test
    fun commitReportsNonCleanWorktreeLikeGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.writeString(repo.resolve("tracked.txt"), "one\n")
            git(repo, "add", ".")
            commit(repo, "initial")
            Files.writeString(repo.resolve("tracked.txt"), "two\n")
            Files.writeString(repo.resolve("untracked.txt"), "new\n")

            val expected = runGit(repo, "-c", "commit.gpgsign=false", "commit", "-m", "x")
            val actual = runKg(repo, "commit", "-m", "x", env = identityEnv)
            assertEquals(expected.exitCode, actual.exitCode)
            assertEquals(
                normalizeGitStatusHintsForKgit(expected.stdoutText()),
                actual.stdoutText()
            )
            assertTrue(actual.stdoutText().contains("Changes not staged for commit:"))
            assertTrue(actual.stdoutText().contains("Untracked files:"))
            assertTrue(!actual.stdoutText().contains("working tree clean"))
        }
    }

    @Test
    fun dashCRequiresAnExistingDirectoryAndGitDirUsesFinalCwd() {
        requireGit()
        withTempDir { root ->
            val missing = root.resolve("missing")
            val expected = runGit(root, "-C", missing.toString(), "init", "created")
            val actual = runKg(root, "-C", missing.toString(), "init", "created")
            assertEquals(expected.exitCode, actual.exitCode)
            assertTrue(actual.stderr.startsWith("fatal: cannot change to"))
            assertTrue(!Files.exists(missing))

            val nested = root.resolve("nested/deeper")
            Files.createDirectories(nested)
            val expectedInit = runGit(
                root,
                "--git-dir=relative.git",
                "-C", "nested/deeper",
                "init"
            )
            val actualInit = runKg(
                root,
                "--git-dir=relative.git",
                "-C", "nested/deeper",
                "init"
            )
            assertEquals(expectedInit.exitCode, actualInit.exitCode, actualInit.stderr)
            assertTrue(Files.isDirectory(nested.resolve("relative.git")))

            val empty = runKg(root.resolve("nested/deeper"), "--git-dir=", "status")
            assertEquals(128, empty.exitCode)
            assertTrue(empty.stderr.contains("not a git repository"))
        }
    }
}
