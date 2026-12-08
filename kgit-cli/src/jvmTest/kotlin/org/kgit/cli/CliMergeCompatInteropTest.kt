package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Regression coverage for merge/reset/checkout compatibility with Git 2.56:
 * flagged local changes, in-progress merge state, `checkout HEAD`, `merge.ff`
 * and the default merge message's ` into <branch>` suffix.
 */
@MutationTest
class CliMergeCompatInteropTest {
    private val mergeEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700001000 +0000",
        "GIT_COMMITTER_DATE" to "@1700001000 +0000"
    )

    private fun gitIn(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = mergeEnv)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = gitIn(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun kg(repo: Path, vararg args: String): CliResult =
        runKg(repo, *args, env = mergeEnv)

    private fun write(repo: Path, name: String, contents: String) {
        Files.createDirectories(repo.resolve(name).parent ?: repo)
        Files.writeString(repo.resolve(name), contents)
    }

    private fun commit(repo: Path, message: String): String {
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }

    private fun initRepo(repo: Path) {
        Files.createDirectories(repo)
        gitOk(repo, "init", "-q", "-b", "main")
        gitOk(repo, "config", "user.name", "Alice")
        gitOk(repo, "config", "user.email", "alice@example.com")
        gitOk(repo, "config", "commit.gpgsign", "false")
    }

    private fun copyRepo(from: Path, to: Path) {
        Files.walk(from).use { stream ->
            stream.forEach { source ->
                val relative = from.relativize(source)
                val target = to.resolve(relative)
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun withPair(build: (Path) -> Unit, block: (Path, Path) -> Unit) {
        withTempDir { root ->
            val repo = root.resolve("kgit")
            val reference = root.resolve("git")
            build(repo)
            copyRepo(repo, reference)
            block(repo, reference)
        }
    }

    /** base -> main changes f and adds m; side changes f to the same shape. */
    private fun divergedSamePath(repo: Path) {
        initRepo(repo)
        write(repo, "f.txt", "base\n")
        commit(repo, "base")
        gitOk(repo, "checkout", "-q", "-b", "side")
        write(repo, "f.txt", "side\n")
        commit(repo, "side")
        gitOk(repo, "checkout", "-q", "main")
        write(repo, "f.txt", "main\n")
        commit(repo, "main")
    }

    @Test
    fun mergeRefusesSkipWorktreeAndAssumeUnchangedLocalChanges() {
        requireGit()
        for (flag in listOf("--skip-worktree", "--assume-unchanged")) {
            withPair({ divergedSamePath(it) }) { repo, reference ->
                for (directory in listOf(repo, reference)) {
                    gitOk(directory, "update-index", "--index-version", "3")
                    gitOk(directory, "update-index", flag, "f.txt")
                    write(directory, "f.txt", "local\n")
                }
                val headBefore = gitOk(repo, "rev-parse", "HEAD").trim()
                val indexBefore = gitOk(repo, "ls-files", "-s")

                val gitMerge = gitIn(reference, "merge", "side")
                val kgitMerge = kg(repo, "merge", "side")

                assertEquals(2, gitMerge.exitCode, gitMerge.stderr)
                assertEquals(2, kgitMerge.exitCode, kgitMerge.stderr)
                assertTrue(
                    "Your local changes to the following files would be overwritten by merge:" in
                        kgitMerge.stderr,
                    kgitMerge.stderr
                )
                assertTrue("\tf.txt" in kgitMerge.stderr, kgitMerge.stderr)
                assertEquals(headBefore, gitOk(repo, "rev-parse", "HEAD").trim())
                assertEquals(indexBefore, gitOk(repo, "ls-files", "-s"))
                assertEquals("local\n", Files.readString(repo.resolve("f.txt")))
                assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
                // Git records ORIG_HEAD before refusing a merge because of
                // local changes, even though it leaves HEAD and the work tree
                // untouched.
                assertEquals(
                    headBefore,
                    Files.readString(repo.resolve(".git/ORIG_HEAD")).trim()
                )
                assertEquals("", gitOk(repo, "status", "--porcelain"))
            }
        }
    }

    @Test
    fun resetHardRefusesFlaggedLocalChangesWithoutMovingHeadOrIndex() {
        requireGit()
        for (flag in listOf("--skip-worktree", "--assume-unchanged")) {
            withPair(
                { repo ->
                    initRepo(repo)
                    write(repo, "f.txt", "one\n")
                    write(repo, "a.txt", "a\n")
                    commit(repo, "base")
                    gitOk(repo, "checkout", "-q", "-b", "other")
                    write(repo, "f.txt", "two\n")
                    commit(repo, "other")
                    gitOk(repo, "checkout", "-q", "main")
                    gitOk(repo, "branch", "third")
                }
            ) { repo, reference ->
                for (directory in listOf(repo, reference)) {
                    gitOk(directory, "update-index", "--index-version", "3")
                    gitOk(directory, "update-index", flag, "f.txt")
                    write(directory, "f.txt", "local\n")
                }
                val headBefore = gitOk(repo, "rev-parse", "HEAD").trim()
                val indexBefore = gitOk(repo, "ls-files", "-s")

                val gitReset = gitIn(reference, "reset", "--hard", "other")
                val kgitReset = kg(repo, "reset", "--hard", "other")

                assertEquals(128, gitReset.exitCode, gitReset.stderr)
                assertEquals(128, kgitReset.exitCode, kgitReset.stderr)
                assertTrue("Entry 'f.txt' not uptodate. Cannot merge." in kgitReset.stderr, kgitReset.stderr)
                assertTrue(
                    "fatal: Could not reset index file to revision 'other'." in kgitReset.stderr,
                    kgitReset.stderr
                )
                assertEquals(headBefore, gitOk(repo, "rev-parse", "HEAD").trim())
                assertEquals(indexBefore, gitOk(repo, "ls-files", "-s"))
                assertEquals("local\n", Files.readString(repo.resolve("f.txt")))
                assertTrue(Files.exists(repo.resolve("a.txt")))
            }
        }
    }

    @Test
    fun checkoutClearsMergeStateAndSwitchRefusesWhileMerging() {
        requireGit()
        withPair(
            { repo ->
                initRepo(repo)
                write(repo, "a.txt", "a\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "s.txt", "s\n")
                commit(repo, "side")
                gitOk(repo, "checkout", "-q", "main")
                write(repo, "m.txt", "m\n")
                commit(repo, "main")
                gitOk(repo, "branch", "third")
                gitOk(repo, "merge", "--no-commit", "side")
            }
        ) { repo, reference ->
            assertTrue(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            val headBefore = gitOk(repo, "rev-parse", "HEAD").trim()

            val refused = kg(repo, "switch", "third")
            val forced = kg(repo, "switch", "-f", "third")

            assertEquals(128, refused.exitCode, refused.stderr)
            assertEquals(128, forced.exitCode, forced.stderr)
            assertTrue("cannot switch branch while merging" in refused.stderr, refused.stderr)
            assertEquals(headBefore, gitOk(repo, "rev-parse", "HEAD").trim())
            assertTrue(Files.exists(repo.resolve(".git/MERGE_HEAD")))

            val gitCheckout = gitIn(reference, "checkout", "third")
            val kgitCheckout = kg(repo, "checkout", "third")
            assertEquals(0, gitCheckout.exitCode, gitCheckout.stderr)
            assertEquals(0, kgitCheckout.exitCode, kgitCheckout.stderr)
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
            // Checkout keeps a staged addition from the unfinished merge, just
            // like Git; the important part is that MERGE_HEAD is gone and the
            // follow-up commit has a single parent.
            assertEquals(
                gitOk(reference, "status", "--porcelain"),
                gitOk(repo, "status", "--porcelain")
            )
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MSG")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MODE")))
            assertFalse(Files.exists(repo.resolve(".git/AUTO_MERGE")))

            gitOk(repo, "add", "-A")
            assertEquals(0, kg(repo, "commit", "-m", "after").exitCode)
            assertEquals(2, gitOk(repo, "rev-list", "--parents", "-n", "1", "HEAD").trim().split(' ').size)
        }
    }

    @Test
    fun checkoutForceClearsAConflictedMergeState() {
        requireGit()
        withPair(
            { repo ->
                initRepo(repo)
                write(repo, "f.txt", "base\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "f.txt", "side\n")
                commit(repo, "side")
                gitOk(repo, "checkout", "-q", "main")
                write(repo, "f.txt", "main\n")
                commit(repo, "main")
                gitOk(repo, "branch", "third")
                assertEquals(1, gitIn(repo, "merge", "side").exitCode)
            }
        ) { repo, reference ->
            assertTrue(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            val headBefore = gitOk(repo, "rev-parse", "HEAD").trim()

            val refused = kg(repo, "checkout", "third")
            assertEquals(1, refused.exitCode, refused.stderr)
            assertTrue("resolve your current index first" in refused.stderr, refused.stderr)
            assertEquals(headBefore, gitOk(repo, "rev-parse", "HEAD").trim())
            assertTrue(Files.exists(repo.resolve(".git/MERGE_HEAD")))

            val gitCheckout = gitIn(reference, "checkout", "-f", "third")
            val kgitCheckout = kg(repo, "checkout", "-f", "third")

            assertEquals(0, gitCheckout.exitCode, gitCheckout.stderr)
            assertEquals(0, kgitCheckout.exitCode, kgitCheckout.stderr)
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
            assertEquals("", gitOk(repo, "status", "--porcelain"))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MSG")))
            assertFalse(Files.exists(repo.resolve(".git/AUTO_MERGE")))
        }
    }

    @Test
    fun checkoutOfHeadOrAtStaysOnTheCurrentBranch() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, "a.txt", "a\n")
            val head = commit(repo, "base")
            gitOk(repo, "checkout", "-q", "-b", "topic")

            val plain = kg(repo, "checkout", "HEAD")
            val at = kg(repo, "checkout", "@")

            assertEquals(0, plain.exitCode, plain.stderr)
            assertEquals(0, at.exitCode, at.stderr)
            assertEquals("refs/heads/topic", gitOk(repo, "symbolic-ref", "HEAD").trim())
            assertEquals(head, gitOk(repo, "rev-parse", "HEAD").trim())

            val expression = kg(repo, "checkout", "HEAD^{commit}")
            assertEquals(0, expression.exitCode, expression.stderr)
            assertTrue(gitIn(repo, "symbolic-ref", "-q", "HEAD").exitCode != 0)
            assertEquals(head, gitOk(repo, "rev-parse", "HEAD").trim())
        }
    }

    @Test
    fun mergeFfConfigAndExplicitFlagsMatchGit() {
        requireGit()

        // merge.ff=only refuses a diverged target.
        withPair({ divergedSamePath(it) }) { repo, reference ->
            for (directory in listOf(repo, reference)) {
                gitOk(directory, "config", "merge.ff", "only")
            }
            val headBefore = gitOk(repo, "rev-parse", "HEAD").trim()
            val gitMerge = gitIn(reference, "merge", "side")
            val kgitMerge = kg(repo, "merge", "side")

            assertEquals(128, gitMerge.exitCode, gitMerge.stderr)
            assertEquals(128, kgitMerge.exitCode, kgitMerge.stderr)
            assertTrue("Not possible to fast-forward" in kgitMerge.stderr, kgitMerge.stderr)
            assertEquals(headBefore, gitOk(repo, "rev-parse", "HEAD").trim())
        }

        // merge.ff=false creates a merge commit where Git would fast-forward.
        withPair(
            { repo ->
                initRepo(repo)
                write(repo, "a.txt", "a\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "s.txt", "s\n")
                commit(repo, "side")
                gitOk(repo, "checkout", "-q", "main")
                gitOk(repo, "config", "merge.ff", "false")
            }
        ) { repo, reference ->
            val gitMerge = gitIn(reference, "merge", "side")
            val kgitMerge = kg(repo, "merge", "side")

            assertEquals(0, gitMerge.exitCode, gitMerge.stderr)
            assertEquals(0, kgitMerge.exitCode, kgitMerge.stderr)
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
            assertEquals(3, gitOk(repo, "rev-list", "--parents", "-n", "1", "HEAD").trim().split(' ').size)
        }

        // --ff overrides merge.ff=false.
        withPair(
            { repo ->
                initRepo(repo)
                write(repo, "a.txt", "a\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "s.txt", "s\n")
                commit(repo, "side")
                gitOk(repo, "checkout", "-q", "main")
                gitOk(repo, "config", "merge.ff", "false")
            }
        ) { repo, reference ->
            val gitMerge = gitIn(reference, "merge", "--ff", "side")
            val kgitMerge = kg(repo, "merge", "--ff", "side")

            assertEquals(0, gitMerge.exitCode, gitMerge.stderr)
            assertEquals(0, kgitMerge.exitCode, kgitMerge.stderr)
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
            assertEquals(2, gitOk(repo, "rev-list", "--parents", "-n", "1", "HEAD").trim().split(' ').size)
        }

        // --ff-only overrides merge.ff=false and still fast-forwards.
        withPair(
            { repo ->
                initRepo(repo)
                write(repo, "a.txt", "a\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "s.txt", "s\n")
                commit(repo, "side")
                gitOk(repo, "checkout", "-q", "main")
                gitOk(repo, "config", "merge.ff", "false")
            }
        ) { repo, reference ->
            val gitMerge = gitIn(reference, "merge", "--ff-only", "side")
            val kgitMerge = kg(repo, "merge", "--ff-only", "side")

            assertEquals(0, gitMerge.exitCode, gitMerge.stderr)
            assertEquals(0, kgitMerge.exitCode, kgitMerge.stderr)
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
            assertEquals(2, gitOk(repo, "rev-list", "--parents", "-n", "1", "HEAD").trim().split(' ').size)
        }
    }

    @Test
    fun defaultMergeMessageNamesTheDestinationForTagsAndRemoteBranches() {
        requireGit()

        fun build(repo: Path) {
            initRepo(repo)
            write(repo, "f.txt", "base\n")
            write(repo, "g.txt", "g\n")
            commit(repo, "base")
            gitOk(repo, "checkout", "-q", "-b", "side")
            write(repo, "g.txt", "side\n")
            val side = commit(repo, "side")
            gitOk(repo, "tag", "-a", "v1", "-m", "tag body", "side")
            gitOk(repo, "update-ref", "refs/remotes/origin/side", side)
            gitOk(repo, "checkout", "-q", "main")
            write(repo, "f.txt", "main\n")
            commit(repo, "main")
            gitOk(repo, "checkout", "-q", "-b", "topic")
        }

        withPair({ build(it) }) { repo, reference ->
            assertEquals(0, gitIn(reference, "merge", "v1").exitCode)
            val merged = kg(repo, "merge", "v1")
            assertEquals(0, merged.exitCode, merged.stderr)
            assertEquals(
                "Merge tag 'v1' into topic",
                gitOk(repo, "log", "-1", "--format=%s").trim()
            )
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
        }

        withPair({ build(it) }) { repo, reference ->
            assertEquals(0, gitIn(reference, "merge", "origin/side").exitCode)
            val merged = kg(repo, "merge", "origin/side")
            assertEquals(0, merged.exitCode, merged.stderr)
            assertEquals(
                "Merge remote-tracking branch 'origin/side' into topic",
                gitOk(repo, "log", "-1", "--format=%s").trim()
            )
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
        }
    }

    @Test
    fun defaultMergeMessageIncludesTheDestinationOnANonDefaultBranch() {
        requireGit()
        withPair(
            { repo ->
                initRepo(repo)
                write(repo, "f.txt", "base\n")
                write(repo, "g.txt", "g\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "g.txt", "side\n")
                commit(repo, "side")
                gitOk(repo, "checkout", "-q", "main")
                write(repo, "f.txt", "main\n")
                commit(repo, "main")
                gitOk(repo, "checkout", "-q", "-b", "topic")
            }
        ) { repo, reference ->
            val gitMerge = gitIn(reference, "merge", "side")
            val kgitMerge = kg(repo, "merge", "side")

            assertEquals(0, gitMerge.exitCode, gitMerge.stderr)
            assertEquals(0, kgitMerge.exitCode, kgitMerge.stderr)
            assertEquals(
                "Merge branch 'side' into topic",
                gitOk(repo, "log", "-1", "--format=%s").trim()
            )
            assertEquals(
                gitOk(reference, "rev-parse", "HEAD").trim(),
                gitOk(repo, "rev-parse", "HEAD").trim()
            )
        }
    }
}
