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
 * Interoperability coverage for commit amendment/quiet mode, pathspec reset
 * and conflict-stage path checkout. Every repository is verified with the real
 * Git CLI after kGit has written to it.
 */
@MutationTest
class CliCommitResetCheckoutCompatInteropTest {
    private val identityEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Environment Author",
        "GIT_AUTHOR_EMAIL" to "environment@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_NAME" to "Environment Committer",
        "GIT_COMMITTER_EMAIL" to "committer@example.com",
        "GIT_COMMITTER_DATE" to "@1700000100 +0900"
    )

    private fun kg(repo: Path, vararg args: String): CliResult =
        runKg(repo, *args, env = identityEnv)

    private fun kgOk(repo: Path, vararg args: String): CliResult {
        val result = kg(repo, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }

    private fun git(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = identityEnv)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = git(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun initRepo(repo: Path) {
        initGitRepository(repo)
    }

    private fun commitFile(repo: Path, path: String, contents: String, message: String): String {
        Files.writeString(repo.resolve(path), contents)
        gitOk(repo, "add", path)
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }

    private fun head(repo: Path): String = gitOk(repo, "rev-parse", "HEAD").trim()

    /** Creates a conflict in `f` between `main` and `side`. */
    private fun createConflict(repo: Path) {
        initRepo(repo)
        commitFile(repo, "f", "base\n", "base")
        gitOk(repo, "checkout", "-q", "-b", "side")
        commitFile(repo, "f", "side\n", "side")
        gitOk(repo, "checkout", "-q", "main")
        commitFile(repo, "f", "main\n", "main")
        val merge = git(repo, "merge", "side")
        assertNotEquals(0, merge.exitCode, "expected a merge conflict")
        assertEquals("UU f\n", gitOk(repo, "status", "--porcelain"))
    }

    private fun resetConflict(repo: Path) {
        gitOk(repo, "reset", "-q", "--hard")
        val merge = git(repo, "merge", "side")
        assertNotEquals(0, merge.exitCode, "expected a merge conflict")
        assertEquals("UU f\n", gitOk(repo, "status", "--porcelain"))
    }

    private fun stagedEntries(repo: Path, path: String): List<String> =
        gitOk(repo, "ls-files", "-s", "--", path).trim()
            .lineSequence().filter { it.isNotEmpty() }.toList()

    private fun stagedStages(repo: Path, path: String): List<String> =
        stagedEntries(repo, path).map {
            it.substringBefore('\t').trim().substringAfterLast(' ')
        }

    private fun indexBytes(repo: Path): ByteArray =
        Files.readAllBytes(repo.resolve(".git/index"))

    @Test
    fun amendReplacesHeadKeepsItsParentAndPreservesTheOriginalAuthor() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            val parent = commitFile(repo, "a.txt", "one\n", "first")
            val oldHead = commitFile(repo, "a.txt", "two\n", "second")
            val originalAuthor = gitOk(repo, "log", "-1", "--format=%an <%ae>").trim()
            Files.writeString(repo.resolve("b.txt"), "new\n")
            gitOk(repo, "add", "b.txt")

            val result = kgOk(repo, "commit", "--amend", "-m", "amended")

            assertTrue(result.stdoutText().contains("[main "), result.stdoutText())
            assertTrue(result.stdoutText().contains("amended"), result.stdoutText())
            val amended = head(repo)
            assertNotEquals(oldHead, amended)
            assertEquals(parent, gitOk(repo, "rev-parse", "HEAD~1").trim())
            assertEquals("amended", gitOk(repo, "log", "-1", "--format=%s").trim())
            assertEquals(originalAuthor, gitOk(repo, "log", "-1", "--format=%an <%ae>").trim())
            assertEquals("", gitOk(repo, "status", "--porcelain"))
            assertEquals(
                "commit (amend): amended",
                gitOk(repo, "reflog", "-1", "--format=%gs").trim()
            )
            assertEquals(oldHead, gitOk(repo, "rev-parse", "HEAD@{1}").trim())
            assertEquals(0, git(repo, "fsck", "--no-progress").exitCode)
        }
    }

    @Test
    fun amendNoEditReusesTheHeadMessageAndQuietSuppressesSuccessOutput() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            commitFile(repo, "a.txt", "one\n", "first subject")
            val oldHead = head(repo)
            Files.writeString(repo.resolve("a.txt"), "two\n")
            gitOk(repo, "add", "a.txt")

            val amended = kgOk(repo, "commit", "--amend", "--no-edit", "-q")

            assertEquals("", amended.stdoutText())
            assertNotEquals(oldHead, head(repo))
            assertEquals("first subject", gitOk(repo, "log", "-1", "--format=%s").trim())

            val clean = kg(repo, "commit", "-q", "-m", "nothing")
            assertEquals(1, clean.exitCode)
            assertTrue(clean.stdoutText().contains("nothing to commit"), clean.stdoutText())
        }
    }

    @Test
    fun commitRejectsMessageAndFileOptionsTogetherButAllowsRepeatedMessages() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            val oldHead = commitFile(repo, "a.txt", "one\n", "first")
            Files.writeString(repo.resolve("a.txt"), "two\n")
            gitOk(repo, "add", "a.txt")
            Files.writeString(repo.resolve("message.txt"), "from file\n")

            val rejected = kg(repo, "commit", "-m", "inline", "-F", "message.txt")

            assertEquals(128, rejected.exitCode)
            assertTrue(
                rejected.stderr.contains("options '-m' and '-F' cannot be used together"),
                rejected.stderr
            )
            assertEquals(oldHead, head(repo))
            Files.delete(repo.resolve("message.txt"))
            assertEquals("M  a.txt\n", gitOk(repo, "status", "--porcelain"))

            kgOk(repo, "commit", "-m", "first paragraph", "-m", "second paragraph")
            assertEquals(
                "first paragraph\n\nsecond paragraph",
                gitOk(repo, "log", "-1", "--format=%B").trim()
            )
        }
    }

    @Test
    fun amendRefusesAnEmptyResultAndAllowEmptyOverridesIt() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            commitFile(repo, "a.txt", "one\n", "first")
            gitOk(repo, "commit", "--allow-empty", "-q", "-m", "empty")
            val emptyHead = head(repo)
            val emptyTree = gitOk(repo, "rev-parse", "HEAD^{tree}").trim()

            val gitRejected = git(repo, "commit", "--amend", "-m", "amended")
            assertEquals(1, gitRejected.exitCode, gitRejected.stderr)
            assertTrue(
                gitRejected.stderr.contains("would make"),
                gitRejected.stderr
            )
            assertEquals(emptyHead, head(repo))

            val rejected = kg(repo, "commit", "--amend", "-m", "amended")
            assertEquals(1, rejected.exitCode, rejected.stderr)
            assertTrue(rejected.stderr.contains("would make"), rejected.stderr)
            assertTrue(rejected.stderr.contains("--allow-empty"), rejected.stderr)
            assertEquals(emptyHead, head(repo))
            assertEquals(emptyTree, gitOk(repo, "rev-parse", "HEAD^{tree}").trim())

            val accepted = kgOk(repo, "commit", "--amend", "--allow-empty", "-m", "amended")
            assertTrue(accepted.stdoutText().contains("amended"), accepted.stdoutText())
            assertNotEquals(emptyHead, head(repo))
            assertEquals("amended", gitOk(repo, "log", "-1", "--format=%s").trim())
            assertEquals(emptyTree, gitOk(repo, "rev-parse", "HEAD^{tree}").trim())
            assertEquals(0, git(repo, "fsck", "--no-progress").exitCode)
        }
    }

    @Test
    fun amendWithAnExplicitAuthorKeepsTheOriginalAuthorTimestamp() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            Files.writeString(repo.resolve("a.txt"), "one\n")
            gitOk(repo, "add", "a.txt")
            val commit = runGit(
                repo,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "first",
                environment = identityEnv + mapOf(
                    "GIT_AUTHOR_DATE" to "@1500000000 +0000",
                    "GIT_COMMITTER_DATE" to "@1500000000 +0000"
                )
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            Files.writeString(repo.resolve("a.txt"), "two\n")
            gitOk(repo, "add", "a.txt")

            kgOk(repo, "commit", "--amend", "--author=Bob <>", "-m", "amended", "-q")

            assertEquals(
                "Bob||1500000000",
                gitOk(repo, "log", "-1", "--format=%an|%ae|%at").trim()
            )
        }
    }

    @Test
    fun checkoutStageOptionsUpdateOnlyTheWorktreeAndKeepTheConflict() {
        requireGit()
        withTempDir { repo ->
            createConflict(repo)

            for (option in listOf("--ours", "-2", "--theirs", "-3")) {
                resetConflict(repo)
                val stage = if (option == "--ours" || option == "-2") 2 else 3
                val expected = gitOk(repo, "cat-file", "blob", ":$stage:f")
                val entriesBefore = stagedEntries(repo, "f")
                // `--ours` and `--theirs` are also accepted without `--`,
                // exactly like Git; exercise both spellings.
                val result = if (option == "--theirs" || option == "-3") {
                    kgOk(repo, "checkout", option, "f")
                } else {
                    kgOk(repo, "checkout", option, "--", "f")
                }

                // The worktree gets the chosen stage, but the index keeps all
                // three unmerged entries so status still reports the conflict.
                assertEquals("", result.stdoutText(), option)
                assertEquals(expected, Files.readString(repo.resolve("f")), option)
                assertEquals(entriesBefore, stagedEntries(repo, "f"), option)
                assertEquals(
                    listOf("1", "2", "3"),
                    stagedStages(repo, "f"),
                    option
                )
                assertEquals("UU f\n", kgOk(repo, "status", "--porcelain").stdoutText(), option)
                assertEquals("UU f\n", gitOk(repo, "status", "--porcelain"), option)

                // Verify the same state against Git performing the operation.
                resetConflict(repo)
                gitOk(repo, "checkout", option, "f")
                assertEquals(expected, Files.readString(repo.resolve("f")), option)
                assertEquals(entriesBefore, stagedEntries(repo, "f"), option)
                assertEquals("UU f\n", gitOk(repo, "status", "--porcelain"), option)

                // Only `add` marks the conflict resolved.
                gitOk(repo, "add", "f")
                assertEquals(listOf("0"), stagedStages(repo, "f"), option)
            }
        }
    }

    @Test
    fun checkoutTheirsFailsWhenTheConflictHasNoTheirsStage() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            commitFile(repo, "f", "base\n", "base")
            gitOk(repo, "checkout", "-q", "-b", "side")
            Files.delete(repo.resolve("f"))
            gitOk(repo, "add", "-u")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "delete f")
            gitOk(repo, "checkout", "-q", "main")
            commitFile(repo, "f", "main\n", "change f")
            val merge = git(repo, "merge", "side")
            assertNotEquals(0, merge.exitCode, "expected a delete/modify conflict")
            assertEquals("UD f\n", gitOk(repo, "status", "--porcelain"))
            val before = indexBytes(repo)

            val result = kg(repo, "checkout", "--theirs", "f")

            assertEquals(1, result.exitCode)
            assertEquals("", result.stdoutText())
            assertEquals(
                "error: path 'f' does not have their version\n",
                result.stderr
            )
            assertContentEquals(before, indexBytes(repo))
            assertEquals("main\n", Files.readString(repo.resolve("f")))

            val gitResult = runGit(repo, "checkout", "--theirs", "f")
            assertEquals(1, gitResult.exitCode)
            assertEquals(gitResult.stderr, result.stderr)
            assertContentEquals(before, indexBytes(repo))
        }
    }

    @Test
    fun checkoutHeadDuringConflictIsRejectedWithoutClearingMergeState() {
        requireGit()
        withTempDir { repo ->
            createConflict(repo)
            val before = indexBytes(repo)
            val mergeHead = Files.readAllBytes(repo.resolve(".git/MERGE_HEAD"))

            val result = kg(repo, "checkout", "HEAD")

            assertEquals(1, result.exitCode)
            assertEquals("f: needs merge\n", result.stdoutText())
            assertEquals(
                "error: you need to resolve your current index first\n",
                result.stderr
            )
            assertContentEquals(before, indexBytes(repo))
            assertContentEquals(mergeHead, Files.readAllBytes(repo.resolve(".git/MERGE_HEAD")))
            assertEquals("UU f\n", gitOk(repo, "status", "--porcelain"))

            val gitResult = runGit(repo, "checkout", "HEAD")
            assertEquals(1, gitResult.exitCode)
            assertEquals(gitResult.stdoutText(), result.stdoutText())
            assertEquals(gitResult.stderr, result.stderr)

            // `switch` hits the same guard when the merge marker is absent but
            // the index is still unmerged.
            Files.delete(repo.resolve(".git/MERGE_HEAD"))
            val switchResult = kg(repo, "switch", "main")
            assertEquals(1, switchResult.exitCode)
            assertEquals("f: needs merge\n", switchResult.stdoutText())
            assertEquals(
                "error: you need to resolve your current index first\n",
                switchResult.stderr
            )
            assertContentEquals(before, indexBytes(repo))

            val gitSwitch = runGit(repo, "switch", "main")
            assertEquals(1, gitSwitch.exitCode)
            assertEquals(gitSwitch.stdoutText(), switchResult.stdoutText())
            assertEquals(gitSwitch.stderr, switchResult.stderr)
        }
    }

    @Test
    fun forcedCheckoutHeadDiscardsAConflictLikeGit() {
        requireGit()
        withTempDir { repo ->
            createConflict(repo)

            kgOk(repo, "checkout", "-f", "HEAD")

            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertEquals("", gitOk(repo, "status", "--porcelain"))
            assertEquals("main\n", Files.readString(repo.resolve("f")))
            assertTrue(stagedStages(repo, "f").all { it == "0" })
        }
    }

    @Test
    fun pathspecResetRestoresOnlyTheIndexAndLeavesTheWorktreeAlone() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            commitFile(repo, "a.txt", "base\n", "base")
            Files.writeString(repo.resolve("b.txt"), "other\n")
            gitOk(repo, "add", "b.txt")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")
            val oldHead = head(repo)
            val originalA = gitOk(repo, "rev-parse", "HEAD:a.txt").trim()

            Files.writeString(repo.resolve("a.txt"), "staged\n")
            gitOk(repo, "add", "a.txt")
            Files.writeString(repo.resolve("b.txt"), "worktree\n")

            val result = kgOk(repo, "reset", "--", "a.txt")

            assertTrue(
                result.stdoutText().contains("Unstaged changes after reset:"),
                result.stdoutText()
            )
            assertTrue(result.stdoutText().contains("M\ta.txt"), result.stdoutText())
            assertTrue(result.stdoutText().contains("M\tb.txt"), result.stdoutText())
            assertEquals(oldHead, head(repo))
            assertEquals("staged\n", Files.readString(repo.resolve("a.txt")))
            assertEquals(originalA, gitOk(repo, "rev-parse", ":a.txt").trim())
            assertEquals("", gitOk(repo, "diff", "--cached", "--name-only"))
            assertEquals(" M a.txt\n M b.txt\n", gitOk(repo, "status", "--porcelain"))

            Files.writeString(repo.resolve("new.txt"), "new\n")
            gitOk(repo, "add", "new.txt")
            kgOk(repo, "reset", "HEAD", "--", "new.txt")
            assertEquals("new\n", Files.readString(repo.resolve("new.txt")))
            val afterNew = gitOk(repo, "status", "--porcelain").lineSequence().toList()
            assertTrue(afterNew.contains("?? new.txt"), afterNew.toString())

            val unmatched = kgOk(repo, "reset", "--", "does-not-exist")
            assertTrue(
                unmatched.stdoutText().contains("Unstaged changes after reset:"),
                unmatched.stdoutText()
            )
            assertEquals(oldHead, head(repo))
        }
    }

    @Test
    fun pathspecResetReplacesFileAndDirectoryEntriesLikeGit() {
        requireGit()
        withTempDir { root ->
            fun setupNestedHead(repo: Path) {
                initRepo(repo)
                Files.createDirectories(repo.resolve("a"))
                Files.writeString(repo.resolve("a/b"), "nested\n")
                gitOk(repo, "add", "a/b")
                gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "nested")
                // Stage a file `a` where HEAD has `a/b`.
                Files.delete(repo.resolve("a/b"))
                Files.delete(repo.resolve("a"))
                Files.writeString(repo.resolve("a"), "file\n")
                gitOk(repo, "add", "-A")
                assertEquals("A  a\nD  a/b\n", gitOk(repo, "status", "--porcelain"))
            }

            fun setupFileHead(repo: Path) {
                initRepo(repo)
                Files.writeString(repo.resolve("a"), "file\n")
                gitOk(repo, "add", "a")
                gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "file")
                // Stage `a/b` where HEAD has a file `a`.
                Files.delete(repo.resolve("a"))
                Files.createDirectories(repo.resolve("a"))
                Files.writeString(repo.resolve("a/b"), "nested\n")
                gitOk(repo, "add", "-A")
            }

            val kgNested = root.resolve("kg-nested")
            val gitNested = root.resolve("git-nested")
            setupNestedHead(kgNested)
            setupNestedHead(gitNested)
            kgOk(kgNested, "reset", "-q", "HEAD", "--", "a/b")
            gitOk(gitNested, "reset", "-q", "HEAD", "--", "a/b")
            assertEquals(
                gitOk(gitNested, "ls-files", "-s"),
                gitOk(kgNested, "ls-files", "-s")
            )
            assertEquals(
                gitOk(gitNested, "status", "--porcelain"),
                gitOk(kgNested, "status", "--porcelain")
            )
            assertEquals("file\n", Files.readString(kgNested.resolve("a")))

            val kgFile = root.resolve("kg-file")
            val gitFile = root.resolve("git-file")
            setupFileHead(kgFile)
            setupFileHead(gitFile)
            kgOk(kgFile, "reset", "-q", "HEAD", "--", "a")
            gitOk(gitFile, "reset", "-q", "HEAD", "--", "a")
            assertEquals(
                gitOk(gitFile, "ls-files", "-s"),
                gitOk(kgFile, "ls-files", "-s")
            )
            assertEquals(
                gitOk(gitFile, "status", "--porcelain"),
                gitOk(kgFile, "status", "--porcelain")
            )
            // Reset only edits the index; the staged directory stays on disk.
            assertTrue(Files.isRegularFile(kgFile.resolve("a/b")))
        }
    }

    @Test
    fun resetSoftAndHardWithPathsFailWithoutChangingAnything() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            val oldHead = commitFile(repo, "a.txt", "base\n", "base")
            Files.writeString(repo.resolve("a.txt"), "staged\n")
            gitOk(repo, "add", "a.txt")

            for ((mode, expected) in listOf(
                "--soft" to "fatal: Cannot do soft reset with paths.",
                "--hard" to "fatal: Cannot do hard reset with paths."
            )) {
                val result = kg(repo, "reset", mode, "--", "a.txt")
                assertEquals(128, result.exitCode)
                assertTrue(result.stderr.contains(expected), result.stderr)
                assertEquals(oldHead, head(repo))
                assertEquals("staged\n", Files.readString(repo.resolve("a.txt")))
                assertEquals("M  a.txt\n", gitOk(repo, "status", "--porcelain"))
            }
        }
    }

    @Test
    fun commitAllStagesResolvedConflictsBeforeCheckingTheIndex() {
        requireGit()
        withTempDir { repo ->
            createConflict(repo)
            Files.writeString(repo.resolve("f"), "resolved\n")

            val result = kgOk(repo, "commit", "-a", "-m", "resolved merge")

            assertTrue(result.stdoutText().contains("resolved merge"), result.stdoutText())
            val parents = gitOk(repo, "rev-list", "--parents", "-n", "1", "HEAD")
                .trim().split(' ')
            assertEquals(3, parents.size, parents.toString())
            assertEquals("resolved merge", gitOk(repo, "log", "-1", "--format=%s").trim())
            assertEquals("", gitOk(repo, "status", "--porcelain"))
            assertEquals("resolved\n", Files.readString(repo.resolve("f")))
            assertFalse(Files.exists(repo.resolve(".git").resolve("MERGE_HEAD")))
        }
    }

    @Test
    fun commitAcceptsAnAuthorWithAnEmptyEmail() {
        requireGit()
        withTempDir { repo ->
            initRepo(repo)
            commitFile(repo, "a.txt", "one\n", "first")
            Files.writeString(repo.resolve("a.txt"), "two\n")
            gitOk(repo, "add", "a.txt")

            kgOk(repo, "commit", "--author=Bob <>", "-m", "empty email")

            assertEquals("Bob|", gitOk(repo, "log", "-1", "--format=%an|%ae").trim())
        }
    }
}
