package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.repo.JvmRepository

/**
 * Behavioural interoperability coverage for Wave 4 CLI compatibility fixes
 * (Lane B4-B).
 */
@MutationTest
class Wave4CliPart2InteropTest {
    private fun initRepo(root: Path, name: String = "repo"): Path {
        val repo = Files.createDirectories(root.resolve(name))
        initGitRepository(repo)
        Files.writeString(repo.resolve("base.txt"), "base\n")
        git(repo, "add", "base.txt")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        return repo
    }

    private fun initBare(root: Path, name: String = "remote.git"): Path {
        val bare = Files.createDirectories(root.resolve(name))
        git(bare, "init", "-q", "--bare", "-b", "main")
        return bare
    }

    @Test
    fun pushRejectsAllWithTagsAndHonorsDryRun() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            val remote = initBare(root)
            git(repo, "remote", "add", "origin", remote.toString())
            git(repo, "tag", "v1")
            git(repo, "branch", "feature")

            val gitRejected = runGit(repo, "push", "--all", "--tags", "origin")
            val kgitRejected = runKg(repo, "push", "--all", "--tags", "origin")
            assertEquals(128, gitRejected.exitCode)
            assertEquals(128, kgitRejected.exitCode)
            assertEquals(
                "fatal: options '--tags' and '--all/--branches' cannot be used together",
                kgitRejected.stderr.trim()
            )
            assertTrue(gitRejected.stderr.contains("cannot be used together"))

            val gitDryRun = runGit(repo, "push", "-n", "origin", "main")
            val kgitDryRun = runKg(repo, "push", "-n", "origin", "main")
            assertEquals(0, gitDryRun.exitCode, gitDryRun.stderr)
            assertEquals(0, kgitDryRun.exitCode, kgitDryRun.stderr)
            assertEquals(gitDryRun.stdoutText().isEmpty(), kgitDryRun.stdoutText().isEmpty())
            // A dry-run reports what would happen but must not touch the remote.
            assertTrue(kgitDryRun.stderr.contains("main -> main"), kgitDryRun.stderr)
            assertEquals(
                1,
                runGit(remote, "show-ref", "--verify", "--quiet", "refs/heads/main").exitCode
            )
            assertEquals(
                "", git(remote, "for-each-ref", "--format=%(refname)").trim()
            )
            // The long spelling behaves the same way.
            val kgitLongDryRun = runKg(repo, "push", "--dry-run", "origin", "main")
            assertEquals(0, kgitLongDryRun.exitCode, kgitLongDryRun.stderr)
            assertEquals(
                "", git(remote, "for-each-ref", "--format=%(refname)").trim()
            )
        }
    }
    @Test
    fun addReportsSparseSkipWorktreePathsAndExitsOne() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("base.txt"), "modified\n")
            git(repo, "update-index", "--skip-worktree", "base.txt")

            val gitResult = runGit(repo, "add", "base.txt")
            val kgitResult = runKg(repo, "add", "base.txt")
            assertEquals(1, gitResult.exitCode)
            assertEquals(1, kgitResult.exitCode, kgitResult.stderr)
            assertEquals(gitResult.stderr, kgitResult.stderr)
            assertEquals("", kgitResult.stdoutText())
            assertTrue(kgitResult.stderr.contains("base.txt"))

            // The skipped entry is left untouched in the index.
            assertEquals("base\n", git(repo, "show", ":base.txt"))
            assertEquals("S base.txt\n", git(repo, "ls-files", "-v"))
        }
    }

    @Test
    fun worktreePruneRejectsExtraPositionalArguments() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            for (args in listOf(
                arrayOf("worktree", "prune", "extra"),
                arrayOf("worktree", "prune", "--", "extra"),
                arrayOf("worktree", "prune", "-n", "extra")
            )) {
                val gitResult = runGit(repo, *args)
                val kgitResult = runKg(repo, *args)
                assertEquals(129, gitResult.exitCode, args.joinToString(" "))
                assertEquals(129, kgitResult.exitCode, args.joinToString(" "))
                assertTrue(
                    kgitResult.stderr.contains("usage: kgit worktree"),
                    kgitResult.stderr
                )
            }
            // A bare terminator is still accepted.
            val bare = runKg(repo, "worktree", "prune", "--")
            assertEquals(0, bare.exitCode, bare.stderr)
            assertEquals("", bare.stderr)
        }
    }

    @Test
    fun addWithoutPathspecWritesHintToStderr() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            val gitResult = runGit(repo, "add")
            val kgitResult = runKg(repo, "add")
            assertEquals(0, gitResult.exitCode)
            assertEquals(0, kgitResult.exitCode)
            assertEquals("", kgitResult.stdoutText())
            assertTrue(
                kgitResult.stderr.startsWith("Nothing specified, nothing added.\n"),
                kgitResult.stderr
            )
            assertTrue(kgitResult.stderr.contains("'kgit add .'"), kgitResult.stderr)
            assertTrue(
                kgitResult.stderr.contains("advice.addEmptyPathspec"),
                kgitResult.stderr
            )
            assertFalse(kgitResult.stderr.contains("'git add .'"), kgitResult.stderr)

            // The advice can be disabled, mirroring Git's config toggle.
            val disabled = runKg(repo, "-c", "advice.addEmptyPathspec=false", "add")
            assertEquals(0, disabled.exitCode)
            assertEquals("Nothing specified, nothing added.\n", disabled.stderr)
        }
    }

    @Test
    fun logAndRevListRejectAmbiguousRevisionAndPath() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("same"), "same\n")
            git(repo, "add", "same")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "add same")
            git(repo, "branch", "same")

            for (command in listOf("log", "rev-list")) {
                val gitResult = runGit(repo, command, "same")
                val kgitResult = runKg(repo, command, "same")
                assertEquals(128, gitResult.exitCode, command)
                assertEquals(128, kgitResult.exitCode, command)
                assertEquals(gitResult.stderr, kgitResult.stderr, command)

                // With an explicit `--` separator the argument is a path.
                val gitPath = runGit(repo, command, "HEAD", "--", "same")
                val kgitPath = runKg(repo, command, "HEAD", "--", "same")
                assertEquals(gitPath.exitCode, kgitPath.exitCode, command)
                assertEquals(gitPath.stdoutText(), kgitPath.stdoutText(), command)
            }
        }
    }

    @Test
    fun revParseValidatesSingleRevisionBeforeWritingStdout() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("base.txt"), "second\n")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-am", "second")

            val shortRange = runKg(repo, "rev-parse", "--short", "main..HEAD")
            assertEquals(128, shortRange.exitCode)
            assertEquals("", shortRange.stdoutText())
            assertEquals("fatal: Needed a single revision\n", shortRange.stderr)

            val verifyRange = runKg(repo, "rev-parse", "--verify", "main..HEAD")
            assertEquals(128, verifyRange.exitCode)
            assertEquals("", verifyRange.stdoutText())
            assertEquals("fatal: Needed a single revision\n", verifyRange.stderr)

            val multiple = runKg(repo, "rev-parse", "--short", "main", "HEAD")
            assertEquals(128, multiple.exitCode)
            assertEquals("", multiple.stdoutText())

            // A range combined with another revision is not a single-revision
            // request; the output matches git.
            val mixedArgs = arrayOf("rev-parse", "--short", "main..HEAD", "HEAD")
            val gitMixed = runGit(repo, *mixedArgs)
            val kgitMixed = runKg(repo, *mixedArgs)
            assertEquals(gitMixed.exitCode, kgitMixed.exitCode)
            assertEquals(gitMixed.exitCode, 0)
            assertEquals(gitMixed.stdoutText(), kgitMixed.stdoutText())
        }
    }

    @Test
    fun cloneDetachedSourceUsesCallerDefaultBranchConfig() {
        requireGit()
        withTempDir { root ->
            val source = initRepo(root, "source")
            git(source, "branch", "alpha")
            git(source, "branch", "zeta")
            git(source, "checkout", "-q", "--detach", "main")
            // A setting in the source's local config must not be consulted.
            git(source, "config", "init.defaultBranch", "zeta")

            // Command-line config from the caller wins over source local config.
            val cliClone = root.resolve("cli-clone")
            val gitCliClone = root.resolve("git-cli-clone")
            val gitCliResult = runGit(
                root, "-c", "init.defaultBranch=zeta",
                "clone", "-q", source.toString(), gitCliClone.toString()
            )
            val kgitCliResult = runKg(
                root, "-c", "init.defaultBranch=zeta",
                "clone", "-q", source.toString(), cliClone.toString()
            )
            assertEquals(0, gitCliResult.exitCode, gitCliResult.stderr)
            assertEquals(0, kgitCliResult.exitCode, kgitCliResult.stderr)
            assertEquals(
                git(gitCliClone, "branch", "--show-current"),
                git(cliClone, "branch", "--show-current")
            )
            assertEquals("zeta\n", git(cliClone, "branch", "--show-current"))

            // Global config provided by the caller is also honored.
            val globalConfig = root.resolve("global.conf")
            Files.writeString(globalConfig, "[init]\n\tdefaultBranch = alpha\n")
            val env = mapOf("GIT_CONFIG_GLOBAL" to globalConfig.toString())
            val globalClone = root.resolve("global-clone")
            val gitGlobalClone = root.resolve("git-global-clone")
            val gitGlobalResult = runGit(
                root, "clone", "-q", source.toString(), gitGlobalClone.toString(),
                environment = env
            )
            val kgitGlobalResult = runKg(
                root, "clone", "-q", source.toString(), globalClone.toString(),
                env = env
            )
            assertEquals(0, gitGlobalResult.exitCode, gitGlobalResult.stderr)
            assertEquals(0, kgitGlobalResult.exitCode, kgitGlobalResult.stderr)
            assertEquals("alpha\n", git(globalClone, "branch", "--show-current"))

            // Without a caller setting, source local config is still ignored and
            // the matching branch is chosen by Git's normal fallback order.
            val fallbackClone = root.resolve("fallback-clone")
            val gitFallbackClone = root.resolve("git-fallback-clone")
            runGit(root, "clone", "-q", source.toString(), gitFallbackClone.toString())
            runKg(root, "clone", "-q", source.toString(), fallbackClone.toString())
            assertEquals(
                git(gitFallbackClone, "branch", "--show-current"),
                git(fallbackClone, "branch", "--show-current")
            )
            assertEquals("alpha\n", git(fallbackClone, "branch", "--show-current"))
        }
    }

    @Test
    fun clonePrintsDoneOnSuccessUnlessQuiet() {
        requireGit()
        withTempDir { root ->
            val source = initRepo(root, "source")

            val gitResult = runGit(root, "clone", source.toString(), "git-dest")
            assertEquals(0, gitResult.exitCode, gitResult.stderr)

            val kgitResult = runKg(root, "clone", source.toString(), "kgit-dest")
            assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
            assertEquals("", kgitResult.stdoutText())
            assertEquals(
                "Cloning into 'kgit-dest'...\ndone.\n",
                kgitResult.stderr
            )
            assertEquals(
                gitResult.stderr.trim().lines().size,
                kgitResult.stderr.trim().lines().size
            )
            assertTrue(gitResult.stderr.endsWith("done.\n"), gitResult.stderr)

            val quietResult = runKg(root, "clone", "-q", source.toString(), "quiet-dest")
            assertEquals(0, quietResult.exitCode, quietResult.stderr)
            assertEquals("", quietResult.stderr)
        }
    }

    @Test
    fun gcWritesProgressToStderrAndReportsPruneValue() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)

            val result = runKg(repo, "gc")
            assertEquals(0, result.exitCode, result.stderr)
            assertEquals("", result.stdoutText())
            assertTrue(result.stderr.contains("Packed "), result.stderr)
            assertTrue(result.stderr.contains("Removed "), result.stderr)

            val quiet = runKg(repo, "gc", "-q")
            assertEquals(0, quiet.exitCode, quiet.stderr)
            assertEquals("", quiet.stdoutText())
            assertEquals("", quiet.stderr)

            val prune = runKg(repo, "gc", "--prune=2.weeks.ago")
            assertEquals(128, prune.exitCode)
            assertEquals("", prune.stdoutText())
            assertTrue(
                prune.stderr.startsWith("fatal: gc --prune=2.weeks.ago is not supported"),
                prune.stderr
            )
            val now = runKg(repo, "gc", "--prune=now")
            assertEquals(128, now.exitCode)
            assertTrue(
                now.stderr.startsWith("fatal: gc --prune=now is not supported"),
                now.stderr
            )
        }
    }

    @Test
    fun commitSummaryMatchesGitForCountsAndFileModes() {
        requireGit()
        withTempDir { root ->
            val gitRepo = initRepo(root, "git-repo")
            val kgitRepo = initRepo(root, "kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(repo.resolve("old.txt"), "one\ntwo\nthree\n")
                Files.writeString(repo.resolve("del.txt"), "gone\n")
                Files.writeString(repo.resolve("chmod.sh"), "echo hi\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "setup")
                Files.move(repo.resolve("old.txt"), repo.resolve("new.txt"))
                Files.writeString(
                    repo.resolve("new.txt"),
                    "one\ntwo\nthree\nfour\n"
                )
                Files.writeString(repo.resolve("added.txt"), "new\n")
                Files.delete(repo.resolve("del.txt"))
                git(repo, "add", "-A")
                git(repo, "update-index", "--chmod=+x", "chmod.sh")
            }
            val gitCommit = runGit(gitRepo, "commit", "-m", "change")
            val kgitCommit = runKg(kgitRepo, "commit", "-m", "change")
            assertEquals(0, gitCommit.exitCode, gitCommit.stderr)
            assertEquals(0, kgitCommit.exitCode, kgitCommit.stderr)
            assertEquals(
                gitCommit.stdoutText().lines().drop(1),
                kgitCommit.stdoutText().lines().drop(1)
            )
            assertTrue(
                kgitCommit.stdoutText().contains("rename old.txt => new.txt"),
                kgitCommit.stdoutText()
            )
            assertTrue(
                kgitCommit.stdoutText().contains("create mode 100644 added.txt"),
                kgitCommit.stdoutText()
            )
            assertTrue(
                kgitCommit.stdoutText().contains("delete mode 100644 del.txt"),
                kgitCommit.stdoutText()
            )
            assertTrue(
                kgitCommit.stdoutText().contains("mode change 100644 => 100755 chmod.sh"),
                kgitCommit.stdoutText()
            )
        }
    }

    @Test
    fun addIntentToAddRegistersPlaceholderEntries() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("new.txt"), "n1\nn2\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/other.txt"), "o\n")

            val add = runKg(repo, "add", "-N", "new.txt", "dir/other.txt")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals("", add.stdoutText())
            assertEquals("", add.stderr)

            val stage = git(repo, "ls-files", "-s")
            assertTrue(
                stage.contains("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391 0\tnew.txt"),
                stage
            )
            assertTrue(
                stage.contains("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391 0\tdir/other.txt"),
                stage
            )

            // Git reads the index as intent-to-add: unstaged new files only.
            assertEquals(
                " A dir/other.txt\n A new.txt\n",
                git(repo, "status", "--porcelain=v1")
            )
            assertEquals("", git(repo, "diff", "--cached", "--name-only"))
            assertTrue(
                runKg(repo, "diff", "--name-only").stdoutText().contains("new.txt")
            )
            // A commit does not silently include intent-to-add entries.
            val commit = runKg(repo, "commit", "-m", "nothing staged")
            assertEquals(1, commit.exitCode, commit.stderr)

            // A later normal add clears the flag and stages the content.
            val normal = runKg(repo, "add", "new.txt")
            assertEquals(0, normal.exitCode, normal.stderr)
            assertEquals("A  new.txt\n", git(repo, "status", "--porcelain=v1", "new.txt"))
            assertTrue(!git(repo, "ls-files", "-s", "new.txt").contains("e69de29"))

            // Pathspec typos and ignored paths are reported like git.
            val missing = runKg(repo, "add", "-N", "missing.txt")
            assertEquals(128, missing.exitCode)
            assertTrue(
                missing.stderr.contains("pathspec 'missing.txt' did not match any files"),
                missing.stderr
            )
            Files.writeString(repo.resolve(".gitignore"), "ignored.log\n")
            Files.writeString(repo.resolve("ignored.log"), "x\n")
            val ignored = runKg(repo, "add", "-N", "ignored.log")
            assertEquals(1, ignored.exitCode)
            assertTrue(ignored.stderr.contains("ignored.log"), ignored.stderr)
        }
    }

    @Test
    fun branchRemotesListsOnlyRemoteTrackingBranches() {
        requireGit()
        withTempDir { root ->
            val source = initRepo(root, "source")
            git(source, "branch", "topic")
            git(root, "clone", "-q", source.toString(), "clone")
            val clone = root.resolve("clone")
            git(source, "branch", "later")
            // Add a second remote ref manually so both namespaces exist.
            git(clone, "update-ref", "refs/remotes/origin/later", git(source, "rev-parse", "topic").trim())
            for (args in listOf(
                arrayOf("branch", "-r"),
                arrayOf("branch", "--remotes")
            )) {
                val gitResult = runGit(clone, *args)
                val kgitResult = runKg(clone, *args)
                assertEquals(0, gitResult.exitCode, gitResult.stderr)
                assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText())
                assertFalse(kgitResult.stdoutText().contains("* main"))
                assertTrue(kgitResult.stdoutText().contains("origin/main"))
                assertTrue(kgitResult.stdoutText().contains("origin/later"))
            }
        }
    }

    @Test
    fun mergeNoEditUsesDefaultMergeMessage() {
        requireGit()
        withTempDir { root ->
            fun prepare(name: String): Path {
                val repo = initRepo(root, name)
                git(repo, "checkout", "-q", "-b", "feature")
                Files.writeString(repo.resolve("feature.txt"), "feature\n")
                git(repo, "add", "feature.txt")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "feature work")
                git(repo, "checkout", "-q", "main")
                Files.writeString(repo.resolve("main.txt"), "main\n")
                git(repo, "add", "main.txt")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main work")
                return repo
            }
            val gitRepo = prepare("git-merge")
            val kgitRepo = prepare("kgit-merge")
            val gitResult = runGit(gitRepo, "merge", "--no-edit", "feature")
            val kgitResult = runKg(kgitRepo, "merge", "--no-edit", "feature")
            assertEquals(0, gitResult.exitCode, gitResult.stderr)
            assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
            assertEquals(
                git(gitRepo, "log", "-1", "--format=%s"),
                git(kgitRepo, "log", "-1", "--format=%s")
            )
            assertEquals("Merge branch 'feature'\n", git(kgitRepo, "log", "-1", "--format=%s"))
            assertEquals("", git(kgitRepo, "status", "--porcelain"))
        }
    }

    @Test
    fun commitResetAuthorReplacesAuthorIdentityAndTimestamp() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("base.txt"), "old author\n")
            git(repo, "add", "base.txt")
            runGit(
                repo,
                "-c", "user.name=Old Author",
                "-c", "user.email=old@example.com",
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "old commit",
                environment = mapOf(
                    "GIT_AUTHOR_DATE" to "2020-01-01T00:00:00Z",
                    "GIT_COMMITTER_DATE" to "2020-01-01T00:00:00Z"
                )
            )
            Files.writeString(repo.resolve("base.txt"), "amended\n")
            git(repo, "add", "base.txt")

            val before = System.currentTimeMillis() / 1000L
            val amend = runKg(repo, "commit", "--amend", "--reset-author", "-m", "reset")
            val after = System.currentTimeMillis() / 1000L
            assertEquals(0, amend.exitCode, amend.stderr)
            assertEquals(
                "Alice Ünïcode <alice@example.com>",
                git(repo, "log", "-1", "--format=%an <%ae>").trim()
            )
            val authorDate = git(repo, "log", "-1", "--format=%at").trim().toLong()
            assertTrue(
                authorDate in before..after,
                "author timestamp $authorDate was outside the commit window $before..$after"
            )
            assertEquals(
                "reset",
                git(repo, "log", "-1", "--format=%s").trim()
            )

            // Git rejects --reset-author without --amend and with --author.
            val noAmend = runKg(repo, "commit", "--reset-author", "-m", "x")
            assertEquals(128, noAmend.exitCode)
            assertEquals(
                "fatal: --reset-author can be used only with -C, -c or --amend.\n",
                noAmend.stderr
            )
            Files.writeString(repo.resolve("base.txt"), "again\n")
            git(repo, "add", "base.txt")
            val conflict = runKg(
                repo, "commit", "--amend", "--reset-author",
                "--author=Other <other@example.com>", "-m", "y"
            )
            assertEquals(128, conflict.exitCode)
            assertEquals(
                "fatal: options '--reset-author' and '--author' cannot be used together\n",
                conflict.stderr
            )
        }
    }

    @Test
    fun revParseReportsIsShallowRepository() {
        requireGit()
        withTempDir { root ->
            val source = initRepo(root, "source")
            commitFile(source, "base.txt", "two\n", "second")
            val normalGit = runGit(source, "rev-parse", "--is-shallow-repository")
            val normalKg = runKg(source, "rev-parse", "--is-shallow-repository")
            assertEquals(0, normalKg.exitCode, normalKg.stderr)
            assertEquals(normalGit.stdoutText(), normalKg.stdoutText())
            assertEquals("false\n", normalKg.stdoutText())

            val shallow = root.resolve("shallow")
            git(root, "clone", "-q", "--depth=1", source.toUri().toString(), shallow.toString())
            val shallowGit = runGit(shallow, "rev-parse", "--is-shallow-repository")
            val shallowKg = runKg(shallow, "rev-parse", "--is-shallow-repository")
            assertEquals(0, shallowKg.exitCode, shallowKg.stderr)
            assertEquals(shallowGit.stdoutText(), shallowKg.stdoutText())
            assertEquals("true\n", shallowKg.stdoutText())
        }
    }

    @Test
    fun logAndRevListSupportAuthorDateOrderAndRevisionSets() {
        requireGit()
        withTempDir { root ->
            val repo = Files.createDirectories(root.resolve("repo"))
            initGitRepository(repo)
            Files.writeString(repo.resolve("base.txt"), "base\n")
            git(repo, "add", "base.txt")
            val initialDate = mapOf(
                "GIT_AUTHOR_DATE" to "2020-01-01T00:00:00Z",
                "GIT_COMMITTER_DATE" to "2020-01-01T00:00:00Z"
            )
            runGit(
                repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial",
                environment = initialDate
            )
            val initial = git(repo, "rev-parse", "HEAD").trim()

            Files.writeString(repo.resolve("main.txt"), "main\n")
            git(repo, "add", "main.txt")
            runGit(
                repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main newer author",
                environment = mapOf(
                    "GIT_AUTHOR_DATE" to "2030-01-03T00:00:00Z",
                    "GIT_COMMITTER_DATE" to "2030-01-01T00:00:00Z"
                )
            )
            git(repo, "checkout", "-q", "-b", "side", initial)
            Files.writeString(repo.resolve("side.txt"), "side\n")
            git(repo, "add", "side.txt")
            runGit(
                repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side older author",
                environment = mapOf(
                    "GIT_AUTHOR_DATE" to "2030-01-02T00:00:00Z",
                    "GIT_COMMITTER_DATE" to "2030-01-03T00:00:00Z"
                )
            )
            git(repo, "checkout", "-q", "main")
            runGit(
                repo, "-c", "commit.gpgsign=false", "merge", "-q", "--no-ff",
                "side", "-m", "merge side",
                environment = mapOf(
                    "GIT_AUTHOR_DATE" to "2030-02-01T00:00:00Z",
                    "GIT_COMMITTER_DATE" to "2030-02-01T00:00:00Z"
                )
            )

            val authorOrderArgs = arrayOf("log", "--author-date-order", "--format=%s")
            val gitAuthorOrder = runGit(repo, *authorOrderArgs)
            val kgitAuthorOrder = runKg(repo, *authorOrderArgs)
            assertEquals(0, gitAuthorOrder.exitCode, gitAuthorOrder.stderr)
            assertEquals(0, kgitAuthorOrder.exitCode, kgitAuthorOrder.stderr)
            assertEquals(gitAuthorOrder.stdoutText(), kgitAuthorOrder.stdoutText())
            assertEquals(
                "merge side\nmain newer author\nside older author\ninitial\n",
                kgitAuthorOrder.stdoutText()
            )
            // Commit-time order differs, proving the author-date sort is wired.
            val defaultOrderArgs = arrayOf("log", "--format=%s")
            val gitDefault = runGit(repo, *defaultOrderArgs)
            val kgitDefault = runKg(repo, *defaultOrderArgs)
            assertEquals(gitDefault.stdoutText(), kgitDefault.stdoutText())
            assertTrue(kgitDefault.stdoutText() != kgitAuthorOrder.stdoutText())

            for (args in listOf(
                authorOrderArgs,
                defaultOrderArgs,
                arrayOf("rev-list", "--author-date-order", "HEAD")
            )) {
                val gitResult = runGit(repo, *args)
                val kgitResult = runKg(repo, *args)
                assertEquals(0, gitResult.exitCode, gitResult.stderr)
                assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), args.joinToString(" "))
            }
            for (args in listOf(
                arrayOf("log", "--format=%s", "HEAD^!"),
                arrayOf("log", "--format=%s", "HEAD^@"),
                arrayOf("rev-list", "HEAD^!"),
                arrayOf("rev-list", "HEAD^@"),
                arrayOf("rev-list", "HEAD^1^@")
            )) {
                val gitResult = runGit(repo, *args)
                val kgitResult = runKg(repo, *args)
                assertEquals(0, gitResult.exitCode, gitResult.stderr)
                assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), args.joinToString(" "))
            }
            assertEquals(
                "merge side\n",
                runKg(repo, "log", "--format=%s", "HEAD^!").stdoutText()
            )
        }
    }

    @Test
    fun diffHonorsCoreAbbrevAndObjectReader() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            git(repo, "config", "core.abbrev", "10")
            Files.writeString(repo.resolve("base.txt"), "changed\n")
            git(repo, "add", "base.txt")
            val gitResult = runGit(repo, "diff", "--cached")
            val kgitResult = runKg(repo, "diff", "--cached")
            assertEquals(0, gitResult.exitCode, gitResult.stderr)
            assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
            assertEquals(gitResult.stdoutText(), kgitResult.stdoutText())
            val indexLine = kgitResult.stdoutText().lines().first { it.startsWith("index ") }
            assertTrue(
                Regex("^index [0-9a-f]{10}\\.\\.[0-9a-f]{10} 100644$").matches(indexLine),
                indexLine
            )
        }
    }

    @Test
    fun shortOptionFormsAndDoubleDashTerminatorsMatchGit() {
        requireGit()
        withTempDir { root ->
            // merge -mmsg
            fun prepareMerge(name: String): Path {
                val repo = initRepo(root, name)
                git(repo, "checkout", "-q", "-b", "feature")
                Files.writeString(repo.resolve("feature.txt"), "feature\n")
                git(repo, "add", "feature.txt")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "feature work")
                git(repo, "checkout", "-q", "main")
                Files.writeString(repo.resolve("main.txt"), "main\n")
                git(repo, "add", "main.txt")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main work")
                return repo
            }
            val gitMergeRepo = prepareMerge("git-mmsg")
            val kgitMergeRepo = prepareMerge("kgit-mmsg")
            val gitMerge = runGit(gitMergeRepo, "merge", "-mattached message", "feature")
            val kgitMerge = runKg(kgitMergeRepo, "merge", "-mattached message", "feature")
            assertEquals(0, gitMerge.exitCode, gitMerge.stderr)
            assertEquals(0, kgitMerge.exitCode, kgitMerge.stderr)
            assertEquals(
                "attached message\n",
                git(kgitMergeRepo, "log", "-1", "--format=%s")
            )

            // update-ref -mreason
            val refRepo = initRepo(root, "ref-repo")
            val head = git(refRepo, "rev-parse", "HEAD").trim()
            val updateRef = runKg(
                refRepo, "update-ref", "-mreflog reason",
                "refs/heads/new-ref", head
            )
            assertEquals(0, updateRef.exitCode, updateRef.stderr)
            assertTrue(
                Files.readString(refRepo.resolve(".git/logs/refs/heads/new-ref"))
                    .endsWith("\treflog reason\n")
            )

            // clone -bmain
            val source = initRepo(root, "clone-source")
            git(source, "branch", "main-backup")
            git(source, "checkout", "-q", "-b", "topic")
            Files.writeString(source.resolve("topic.txt"), "topic\n")
            git(source, "add", "topic.txt")
            git(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "topic")
            val gitClone = runGit(root, "clone", "-q", "-bmain", source.toString(), "git-bmain")
            val kgitClone = runKg(root, "clone", "-q", "-bmain", source.toString(), "kgit-bmain")
            assertEquals(0, gitClone.exitCode, gitClone.stderr)
            assertEquals(0, kgitClone.exitCode, kgitClone.stderr)
            assertEquals("main\n", git(root.resolve("kgit-bmain"), "branch", "--show-current"))

            // Combined short options for fetch and push.
            val remote = initBare(root, "combined-remote.git")
            val repo = initRepo(root, "combined-repo")
            git(repo, "remote", "add", "origin", remote.toString())
            git(repo, "push", "-q", "origin", "main")
            Files.writeString(repo.resolve("base.txt"), "updated\n")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-am", "updated")
            val push = runKg(repo, "push", "-qf", "origin", "main")
            assertEquals(0, push.exitCode, push.stderr)
            assertEquals("", push.stdoutText())
            assertEquals("", push.stderr)
            assertEquals(
                git(repo, "rev-parse", "HEAD").trim(),
                git(remote, "rev-parse", "refs/heads/main").trim()
            )

            val other = root.resolve("other-clone")
            git(root, "clone", "-q", remote.toString(), other.toString())
            Files.writeString(other.resolve("base.txt"), "remote update\n")
            git(
                other,
                "-c", "user.name=kGit Test",
                "-c", "user.email=kgit-test@example.com",
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-am", "remote update"
            )
            git(other, "push", "-q", "origin", "main")
            val remoteHead = git(remote, "rev-parse", "refs/heads/main").trim()
            val fetch = runKg(repo, "fetch", "-qf", "origin")
            assertEquals(0, fetch.exitCode, fetch.stderr)
            assertEquals("", fetch.stderr)
            assertEquals(
                remoteHead,
                git(repo, "rev-parse", "refs/remotes/origin/main").trim()
            )

            // worktree terminator handling and --reason=<text>.
            val wtRepo = initRepo(root, "wt-repo")
            val add = runKg(wtRepo, "worktree", "add", "--", "wt-one")
            assertEquals(0, add.exitCode, add.stderr)
            assertTrue(Files.isDirectory(wtRepo.resolve("wt-one")))
            val move = runKg(wtRepo, "worktree", "move", "--", "wt-one", "wt-two")
            assertEquals(0, move.exitCode, move.stderr)
            assertTrue(Files.isDirectory(wtRepo.resolve("wt-two")))
            val metadataPath = java.nio.file.Paths.get(
                Files.readString(wtRepo.resolve("wt-two/.git"))
                    .removePrefix("gitdir: ").trim()
            )
            val lock = runKg(
                wtRepo, "worktree", "lock", "--reason=locked reason", "--", "wt-two"
            )
            assertEquals(0, lock.exitCode, lock.stderr)
            assertEquals(
                "locked reason\n",
                Files.readString(metadataPath.resolve("locked"))
            )
            val unlock = runKg(wtRepo, "worktree", "unlock", "--", "wt-two")
            assertEquals(0, unlock.exitCode, unlock.stderr)
            assertFalse(Files.exists(metadataPath.resolve("locked")))
            val remove = runKg(wtRepo, "worktree", "remove", "--", "wt-two")
            assertEquals(0, remove.exitCode, remove.stderr)
            assertFalse(Files.exists(wtRepo.resolve("wt-two")))

            // reflog show -- HEAD
            val reflogRepo = initRepo(root, "reflog-repo")
            val gitReflog = runGit(reflogRepo, "reflog", "show", "--", "HEAD")
            val kgitReflog = runKg(reflogRepo, "reflog", "show", "--", "HEAD")
            assertEquals(0, gitReflog.exitCode, gitReflog.stderr)
            assertEquals(0, kgitReflog.exitCode, kgitReflog.stderr)
            assertEquals(gitReflog.stdoutText(), kgitReflog.stdoutText())

            // log / rev-list -n -1 means unlimited.
            val countRepo = initRepo(root, "count-repo")
            commitFile(countRepo, "base.txt", "second\n", "second")
            for (args in listOf(
                arrayOf("log", "-n", "-1", "--format=%s"),
                arrayOf("log", "--max-count", "-1", "--format=%s"),
                arrayOf("rev-list", "-n", "-1", "HEAD"),
                arrayOf("rev-list", "--max-count", "-1", "HEAD")
            )) {
                val gitResult = runGit(countRepo, *args)
                val kgitResult = runKg(countRepo, *args)
                assertEquals(0, gitResult.exitCode, gitResult.stderr)
                assertEquals(0, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), args.joinToString(" "))
            }
        }
    }

    @Test
    fun usageAndExitCodesMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            val cases = listOf(
                arrayOf("cat-file"),
                arrayOf("cat-file", "-p"),
                arrayOf("symbolic-ref"),
                arrayOf("symbolic-ref", "HEAD", "one", "two"),
                arrayOf("verify-pack"),
                arrayOf("clone")
            )
            for (args in cases) {
                val gitResult = runGit(repo, *args)
                val kgitResult = runKg(repo, *args)
                assertEquals(129, gitResult.exitCode, args.joinToString(" "))
                assertEquals(129, kgitResult.exitCode, args.joinToString(" ") + ": " + kgitResult.stderr)
            }
            val cloneTooMany = runKg(repo, "clone", "a", "b", "c")
            assertEquals(129, cloneTooMany.exitCode, cloneTooMany.stderr)
            assertEquals(129, runGit(repo, "clone", "a", "b", "c").exitCode)

            // rev-parse with no arguments succeeds silently.
            val revParse = runKg(repo, "rev-parse")
            assertEquals(0, revParse.exitCode, revParse.stderr)
            assertEquals("", revParse.stdoutText())
            assertEquals("", revParse.stderr)

            // write-tree ignores extra positional arguments like Git.
            val gitTree = runGit(repo, "write-tree", "extra")
            val kgitTree = runKg(repo, "write-tree", "extra")
            assertEquals(0, gitTree.exitCode, gitTree.stderr)
            assertEquals(0, kgitTree.exitCode, kgitTree.stderr)
            assertEquals(gitTree.stdoutText(), kgitTree.stdoutText())

            // commit without a message exits 1.
            Files.writeString(repo.resolve("base.txt"), "staged\n")
            git(repo, "add", "base.txt")
            val commit = runKg(repo, "commit")
            assertEquals(1, commit.exitCode, commit.stderr)
        }
    }

    @Test
    fun nonUtf8PathsStayByteExactInPorcelainV2V1RenameAndGraphDiff() {
        requireGit()
        withTempDir { root ->
            val repo = Files.createDirectories(root.resolve("repo"))
            initGitRepository(repo)
            val core = JvmRepository.open(repo)
            val oldPath = "old".encodeToByteArray() + byteArrayOf(0xFF.toByte()) + ".txt".toByteArray()
            val newPath = "new".encodeToByteArray() + byteArrayOf(0xFE.toByte()) + ".txt".toByteArray()
            val firstBlob = core.objectDatabase.insert(ObjectType.BLOB, "one\n".encodeToByteArray())
            val secondBlob = core.objectDatabase.insert(ObjectType.BLOB, "two\n".encodeToByteArray())

            fun setIndex(entries: List<Pair<ByteArray, org.kgit.core.ObjectId>>) {
                core.indexFile.update { current ->
                    val builder = DirCacheBuilder(maxOf(current.version, 3), current.extensions)
                    builder.clear()
                    for ((path, blob) in entries) {
                        builder.add(DirCacheEntry(path, blob, FileMode.REGULAR_FILE))
                    }
                    builder.build()
                }
            }
            fun commitFromIndex(message: String, parent: String?): String {
                val tree = git(repo, "write-tree").trim()
                val commitArgs = mutableListOf("commit-tree", tree, "-m", message)
                if (parent != null) commitArgs.addAll(listOf("-p", parent))
                val id = git(repo, *commitArgs.toTypedArray()).trim()
                git(repo, "update-ref", "refs/heads/main", id)
                return id
            }

            // Commit the raw old path, materialize it, then stage a raw rename.
            setIndex(listOf(oldPath to firstBlob))
            val first = commitFromIndex("raw path one", null)
            setIndex(listOf(newPath to firstBlob))
            git(repo, "config", "core.quotePath", "false")

            val v2Args = arrayOf("status", "--porcelain=v2", "--untracked-files=no")
            val gitV2 = runGit(repo, *v2Args)
            val kgitV2 = runKg(repo, *v2Args)
            assertEquals(0, gitV2.exitCode, gitV2.stderr)
            assertEquals(0, kgitV2.exitCode, kgitV2.stderr)
            assertContentEquals(gitV2.stdout, kgitV2.stdout, "porcelain v2 raw path")
            assertTrue(kgitV2.stdout.contains(0xFE.toByte()))
            assertTrue(kgitV2.stdout.contains(0xFF.toByte()))

            val v1Args = arrayOf("status", "--porcelain", "--untracked-files=no")
            val gitV1 = runGit(repo, *v1Args)
            val kgitV1 = runKg(repo, *v1Args)
            assertEquals(0, gitV1.exitCode, gitV1.stderr)
            assertEquals(0, kgitV1.exitCode, kgitV1.stderr)
            assertContentEquals(gitV1.stdout, kgitV1.stdout, "porcelain v1 rename")
            assertTrue(kgitV1.stdout.contains(0xFF.toByte()))
            assertTrue(kgitV1.stdout.contains(0xFE.toByte()))

            // The default long format must keep raw rename bytes too, not just
            // porcelain output.
            fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean =
                haystack.size >= needle.size && (0..haystack.size - needle.size).any { start ->
                    needle.indices.all { haystack[start + it] == needle[it] }
                }
            val longArgs = arrayOf("status", "--long", "--untracked-files=no")
            val gitLong = runGit(repo, *longArgs)
            val kgitLong = runKg(repo, *longArgs)
            assertEquals(0, gitLong.exitCode, gitLong.stderr)
            assertEquals(0, kgitLong.exitCode, kgitLong.stderr)
            val renameLine = "\trenamed:    ".encodeToByteArray() + oldPath +
                " -> ".encodeToByteArray() + newPath
            assertTrue(containsBytes(gitLong.stdout, renameLine))
            assertTrue(
                containsBytes(kgitLong.stdout, renameLine),
                "long status did not emit the raw rename paths"
            )
            assertFalse(
                containsBytes(kgitLong.stdout, "\uFFFD".encodeToByteArray()),
                "long status decoded non-UTF-8 paths into replacement characters"
            )

            // Second commit changes the raw path blob; log --graph -p must keep
            // the raw path bytes in the indented diff output.
            setIndex(listOf(newPath to secondBlob))
            commitFromIndex("raw path two", git(repo, "rev-parse", "HEAD").trim())
            val logArgs = arrayOf("log", "--graph", "-p", "--format=%s")
            val kgitLog = runKg(repo, *logArgs)
            assertEquals(0, kgitLog.exitCode, kgitLog.stderr)
            // The indented diff must keep the original path bytes instead of
            // decoding them to U+FFFD replacement characters.
            assertTrue(kgitLog.stdout.contains(0xFE.toByte()), "new path byte missing")
            assertTrue(kgitLog.stdout.contains(0xFF.toByte()), "old path byte missing")
            val replacement = "\uFFFD".encodeToByteArray()
            assertFalse(
                containsBytes(kgitLog.stdout, replacement),
                "graph diff decoded non-UTF-8 paths into replacement characters"
            )
            assertTrue(containsBytes(kgitLog.stdout, "raw path two".encodeToByteArray()))
        }
    }

    @Test
    fun userHintsRecommendKgitCommandsNotGit() {
        requireGit()
        withTempDir { root ->
            val repo = initRepo(root)
            Files.writeString(repo.resolve("staged.txt"), "staged\n")
            git(repo, "add", "staged.txt")
            Files.writeString(repo.resolve("base.txt"), "changed\n")
            Files.writeString(repo.resolve("untracked.txt"), "new\n")

            val status = runKg(repo, "status")
            assertEquals(0, status.exitCode, status.stderr)
            val text = status.stdoutText()
            assertTrue(text.contains("kgit reset HEAD -- <file>..."), text)
            assertTrue(text.contains("kgit checkout -- <file>..."), text)
            assertTrue(text.contains("kgit add <file>..."), text)
            assertFalse(text.contains("git restore"), text)
            assertFalse(text.contains("use \"git "), text)
            assertFalse(text.contains("\"git config set"), text)

            Files.writeString(repo.resolve(".gitignore"), "ignored.log\n")
            Files.writeString(repo.resolve("ignored.log"), "x\n")
            val ignored = runKg(repo, "add", "ignored.log")
            assertEquals(1, ignored.exitCode)
            assertTrue(
                ignored.stderr.contains(
                    "\"kgit config set advice.addIgnoredFile false\""
                ),
                ignored.stderr
            )
            assertFalse(
                ignored.stderr.contains("\"git config set"),
                ignored.stderr
            )
        }
    }

}
