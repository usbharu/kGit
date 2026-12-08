package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage2InteropTest {
    @Test
    fun addMatchesGitForExecutablesAndSymlinks() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            assumeTrue(supportsSymlinks(repo), "symbolic links are not supported")

            Files.writeString(repo.resolve("hello.txt"), "hello\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
            Files.writeString(repo.resolve("run.sh"), "#!/bin/sh\nexit 0\n")
            assertTrue(repo.resolve("run.sh").toFile().setExecutable(true))
            Files.createSymbolicLink(repo.resolve("link.txt"), Path.of("hello.txt"))

            val add = runKg(repo, "add", ".")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals("", add.stdoutText())

            val kgitLs = runKg(repo, "ls-files", "-s")
            val gitLs = runGit(repo, "ls-files", "-s")
            assertEquals(0, kgitLs.exitCode, kgitLs.stderr)
            assertEquals(0, gitLs.exitCode, gitLs.stderr)
            assertEquals(gitLs.stdoutText(), kgitLs.stdoutText())

            val lines = kgitLs.stdoutText().lineSequence().filter { it.isNotEmpty() }.toList()
            assertTrue(lines.any { it.startsWith("100755 ") && it.endsWith("\trun.sh") })
            assertTrue(lines.any { it.startsWith("120000 ") && it.endsWith("\tlink.txt") })
            assertEquals("hello.txt", git(repo, "cat-file", "-p", ":link.txt"))

            val status = runGit(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals(
                listOf(
                    "A  dir/nested.txt",
                    "A  hello.txt",
                    "A  link.txt",
                    "A  run.sh"
                ),
                status.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            val diff = runGit(repo, "diff", "--cached", "--stat")
            assertEquals(0, diff.exitCode, diff.stderr)
            assertTrue(diff.stdoutText().contains("hello.txt"))
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun addStagesModificationsDeletionsAndModeChangesForGit() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("base.txt"), "base\n")
            Files.writeString(repo.resolve("keep.txt"), "keep\n")
            Files.writeString(repo.resolve("run.sh"), "#!/bin/sh\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("base.txt"), "changed\n")
            Files.delete(repo.resolve("keep.txt"))
            Files.writeString(repo.resolve("new.txt"), "new\n")
            assertTrue(repo.resolve("run.sh").toFile().setExecutable(true))

            val add = runKg(repo, "add", "-A")
            assertEquals(0, add.exitCode, add.stderr)

            val status = runGit(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals(
                listOf(
                    "A  new.txt",
                    "D  keep.txt",
                    "M  base.txt",
                    "M  run.sh"
                ),
                status.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            val diff = runGit(repo, "diff", "--cached")
            assertEquals(0, diff.exitCode, diff.stderr)
            assertTrue(diff.stdoutText().contains("+changed"))
            assertTrue(diff.stdoutText().contains("+new"))
            val summary = runGit(repo, "diff", "--cached", "--summary")
            assertTrue(summary.stdoutText().contains("mode change 100644 => 100755 run.sh"))

            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun gitignoreMatrixMatchesGitAndForceOverridesIt() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(
                repo.resolve(".gitignore"),
                """
                # comment
                *.log
                !keep.log
                /build/
                /root-only.txt
                doc/*.txt
                a/**/b
                a/**
                **/anywhere.txt
                """.trimIndent() + "\n"
            )
            Files.createDirectories(repo.resolve("sub"))
            Files.writeString(
                repo.resolve("sub/.gitignore"),
                "*.tmp\n!important.tmp\n/deep/anchored.txt\n"
            )

            val files = listOf(
                "a.log", "keep.log", "root-only.txt", "sub/root-only.txt",
                "sub/x.log", "sub/keep.log", "doc/one.txt", "doc/sub/two.txt",
                "a/b", "a/x/b", "a/x/y/b", "anywhere.txt",
                "sub/anywhere.txt", "sub/file.tmp", "sub/important.tmp",
                "sub/deep/anchored.txt", "sub/deep/other/anchored.txt",
                "keep.txt", "dir/file.txt"
            )
            for (name in files) {
                Files.createDirectories(repo.resolve(name).parent)
                Files.writeString(repo.resolve(name), "x\n")
            }
            Files.createDirectories(repo.resolve("build"))
            Files.writeString(repo.resolve("build/out.bin"), "x\n")

            git(repo, "add", ".")
            val expected = runGit(repo, "ls-files").stdoutText()
            Files.delete(repo.resolve(".git/index"))

            val add = runKg(repo, "add", ".")
            assertEquals(0, add.exitCode, add.stderr)
            val actual = runKg(repo, "ls-files").stdoutText()
            assertEquals(
                expected.lineSequence().filter { it.isNotEmpty() }.sorted().toList(),
                actual.lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            Files.writeString(repo.resolve("forced.log"), "forced\n")
            val refused = runKg(repo, "add", "forced.log")
            assertEquals(1, refused.exitCode)
            assertTrue(refused.stderr.contains("ignored"))
            assertTrue("forced.log" !in git(repo, "ls-files"))

            assertEquals(0, runKg(repo, "add", "-f", "forced.log").exitCode)
            assertTrue("forced.log" in git(repo, "ls-files"))

            val ignoredOthers = runKg(repo, "ls-files", "-o")
            assertEquals(0, ignoredOthers.exitCode)
            assertTrue("a.log" in ignoredOthers.stdoutText())
            val standardOthers = runKg(repo, "ls-files", "-o", "--exclude-standard")
            assertEquals(0, standardOthers.exitCode, standardOthers.stderr)
            assertEquals("", standardOthers.stdoutText())
        }
    }

    @Test
    fun indexRoundTripPreservesGitStateAndHandlesCacheTreeAndVersionThree() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/a.txt"), "a\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            Files.writeString(repo.resolve("dir/b.txt"), "b\n")
            assertEquals(0, runKg(repo, "add", "dir/b.txt").exitCode)
            assertEquals(
                git(repo, "ls-files", "-s"),
                runKg(repo, "ls-files", "-s").stdoutText()
            )
            assertEquals(
                listOf("A  dir/b.txt"),
                runGit(repo, "status", "--porcelain").stdoutText()
                    .lineSequence().filter { it.isNotEmpty() }.toList()
            )
            assertEquals(0, runGit(repo, "write-tree").exitCode)
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)

            git(repo, "update-index", "--index-version", "3")
            git(repo, "update-index", "--skip-worktree", "dir/a.txt")
            Files.writeString(repo.resolve("dir/c.txt"), "c\n")
            assertEquals(0, runKg(repo, "add", "dir/c.txt").exitCode)

            val listed = runGit(repo, "ls-files", "-t")
            assertEquals(0, listed.exitCode, listed.stderr)
            assertTrue(listed.stdoutText().contains("S dir/a.txt"), listed.stdoutText())
            assertEquals(
                git(repo, "ls-files", "-s"),
                runKg(repo, "ls-files", "-s").stdoutText()
            )
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun existingIndexLockIsNeverStolenAndIndexIsUnchanged() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(repo.resolve("a.txt"), "one\n")
            assertEquals(0, runKg(repo, "add", "a.txt").exitCode)
            val indexBefore = Files.readAllBytes(repo.resolve(".git/index"))

            Files.writeString(repo.resolve(".git/index.lock"), "another process\n")
            Files.writeString(repo.resolve("a.txt"), "two\n")

            val failure = runKg(repo, "add", "a.txt")
            assertEquals(128, failure.exitCode)
            assertTrue(failure.stderr.startsWith("fatal: "))
            assertTrue(failure.stderr.contains("index.lock"))
            assertEquals("another process\n", Files.readString(repo.resolve(".git/index.lock")))
            assertTrue(indexBefore.contentEquals(Files.readAllBytes(repo.resolve(".git/index"))))

            Files.delete(repo.resolve(".git/index.lock"))
            assertEquals(0, runKg(repo, "add", "a.txt").exitCode)
        }
    }

    @Test
    fun rmCachedDeleteSafetyAndRecursiveBehaviorMatchGitExpectations() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(repo.resolve("cached.txt"), "cached\n")
            Files.writeString(repo.resolve("deleted.txt"), "deleted\n")
            Files.writeString(repo.resolve("modified.txt"), "original\n")
            Files.createDirectories(repo.resolve("tree/sub"))
            Files.writeString(repo.resolve("tree/a.txt"), "a\n")
            Files.writeString(repo.resolve("tree/sub/b.txt"), "b\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(
                0,
                runGit(
                    repo, "-c", "user.name=Test", "-c", "user.email=test@example.com",
                    "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline"
                ).exitCode
            )

            assertEquals(0, runKg(repo, "rm", "--cached", "cached.txt").exitCode)
            assertTrue(Files.exists(repo.resolve("cached.txt")))
            assertTrue("cached.txt" !in git(repo, "ls-files"))

            assertEquals(0, runKg(repo, "rm", "deleted.txt").exitCode)
            assertTrue(!Files.exists(repo.resolve("deleted.txt")))
            assertTrue("deleted.txt" !in git(repo, "ls-files"))

            Files.writeString(repo.resolve("modified.txt"), "locally changed\n")
            val refused = runKg(repo, "rm", "modified.txt")
            assertEquals(1, refused.exitCode)
            assertTrue(refused.stderr.contains("local modifications"))
            assertTrue(Files.exists(repo.resolve("modified.txt")))
            assertTrue("modified.txt" in git(repo, "ls-files"))

            assertEquals(0, runKg(repo, "rm", "-f", "modified.txt").exitCode)
            assertTrue(!Files.exists(repo.resolve("modified.txt")))

            val nonRecursive = runKg(repo, "rm", "tree")
            assertEquals(128, nonRecursive.exitCode)
            assertTrue(Files.exists(repo.resolve("tree/a.txt")))

            assertEquals(0, runKg(repo, "rm", "-r", "tree").exitCode)
            assertTrue(!Files.exists(repo.resolve("tree")))
        }
    }

    @Test
    fun rmSafetyForStagedUnstagedAndDivergentContentMatchesGit() {
        requireGit()
        val scenarios = listOf("staged-only", "unstaged-only", "divergent")
        for (scenario in scenarios) {
            for (cached in listOf(false, true)) {
                withTempDir { root ->
                    val gitRepo = root.resolve("git-repo")
                    val kgitRepo = root.resolve("kgit-repo")
                    initRmRepository(gitRepo)
                    initRmRepository(kgitRepo)
                    for (repo in listOf(gitRepo, kgitRepo)) {
                        when (scenario) {
                            "staged-only" -> {
                                Files.writeString(repo.resolve("a.txt"), "staged\n")
                                git(repo, "add", "a.txt")
                            }
                            "unstaged-only" ->
                                Files.writeString(repo.resolve("a.txt"), "working\n")
                            "divergent" -> {
                                Files.writeString(repo.resolve("a.txt"), "index\n")
                                git(repo, "add", "a.txt")
                                Files.writeString(repo.resolve("a.txt"), "working\n")
                            }
                        }
                    }

                    val arguments = buildList {
                        add("rm")
                        if (cached) add("--cached")
                        add("a.txt")
                    }.toTypedArray()
                    val expected = runGit(gitRepo, *arguments)
                    val actual = runKg(kgitRepo, *arguments)
                    val label = "scenario=$scenario cached=$cached"

                    assertEquals(expected.exitCode, actual.exitCode, label)
                    assertEquals(expected.stdoutText(), actual.stdoutText(), label)
                    assertEquals(expected.stderr, actual.stderr, label)
                    assertEquals(
                        git(gitRepo, "ls-files", "-s"),
                        git(kgitRepo, "ls-files", "-s"),
                        label
                    )
                    assertEquals(
                        Files.exists(gitRepo.resolve("a.txt")),
                        Files.exists(kgitRepo.resolve("a.txt")),
                        label
                    )
                }
            }
        }
    }

    @Test
    fun rmPrintsRemovedPathsInIndexOrderLikeGit() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve("a.txt"), "a\n")
                Files.writeString(repo.resolve("b.txt"), "b\n")
                Files.writeString(repo.resolve("c.txt"), "c\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            }
            val expected = runGit(gitRepo, "rm", "c.txt", "a.txt")
            val actual = runKg(kgitRepo, "rm", "c.txt", "a.txt")
            assertEquals(expected.exitCode, actual.exitCode)
            assertEquals("rm 'a.txt'\nrm 'c.txt'\n", expected.stdoutText())
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(expected.stderr, actual.stderr)
            assertEquals(
                git(gitRepo, "ls-files"),
                git(kgitRepo, "ls-files")
            )
        }
    }

    @Test
    fun rmReportsAllOffendingPathsWithoutPartialChanges() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            initRmRepository(gitRepo)
            initRmRepository(kgitRepo)
            for (repo in listOf(gitRepo, kgitRepo)) {
                for (name in listOf("clean.txt", "local.txt", "staged.txt", "divergent.txt")) {
                    Files.writeString(repo.resolve(name), "one\n")
                }
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "more")
                Files.writeString(repo.resolve("staged.txt"), "staged\n")
                git(repo, "add", "staged.txt")
                Files.writeString(repo.resolve("local.txt"), "local\n")
                Files.writeString(repo.resolve("divergent.txt"), "index\n")
                git(repo, "add", "divergent.txt")
                Files.writeString(repo.resolve("divergent.txt"), "working\n")
            }

            val args = arrayOf(
                "rm", "clean.txt", "local.txt", "staged.txt", "divergent.txt"
            )
            val expected = runGit(gitRepo, *args)
            val actual = runKg(kgitRepo, *args)
            assertEquals(expected.exitCode, actual.exitCode)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(expected.stderr, actual.stderr)
            assertEquals(
                git(gitRepo, "ls-files", "-s"),
                git(kgitRepo, "ls-files", "-s")
            )
            assertEquals(
                Files.readString(gitRepo.resolve("local.txt")),
                Files.readString(kgitRepo.resolve("local.txt"))
            )
            assertTrue(Files.exists(kgitRepo.resolve("clean.txt")))
        }
    }

    @Test
    fun subdirectoryPathspecsResolveAgainstTheInvocationDirectory() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("sub/deep"))
            Files.writeString(repo.resolve("a.txt"), "root a\n")
            Files.writeString(repo.resolve("root.txt"), "root\n")
            Files.writeString(repo.resolve("sub/a.txt"), "sub a\n")
            Files.writeString(repo.resolve("sub/b.txt"), "sub b\n")
            Files.writeString(repo.resolve("sub/deep/c.txt"), "deep c\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            val sub = repo.resolve("sub")

            // ls-files defaults to the invocation directory and renders paths
            // relative to it, exactly like git.
            for (arguments in listOf(
                emptyArray(),
                arrayOf("."),
                arrayOf(".."),
                arrayOf("*.txt"),
                arrayOf("deep/*.txt")
            )) {
                val expected = runGit(sub, "ls-files", *arguments)
                val actual = runKg(sub, "ls-files", *arguments)
                assertEquals(0, expected.exitCode, expected.stderr)
                assertEquals(0, actual.exitCode, actual.stderr)
                assertEquals(
                    expected.stdoutText(),
                    actual.stdoutText(),
                    "ls-files ${arguments.joinToString(" ")}"
                )
            }

            // add . only stages the subdirectory, not the whole repository.
            Files.writeString(sub.resolve("only-sub.txt"), "sub\n")
            Files.writeString(repo.resolve("only-root.txt"), "root\n")
            val add = runKg(sub, "add", ".")
            assertEquals(0, add.exitCode, add.stderr)
            val status = git(repo, "status", "--porcelain").lineSequence()
                .filter { it.isNotEmpty() }.sorted().toList()
            assertEquals(listOf("?? only-root.txt", "A  sub/only-sub.txt"), status)

            // .. resolves to the parent while staying inside the worktree.
            val addParent = runKg(sub, "add", "../only-root.txt")
            assertEquals(0, addParent.exitCode, addParent.stderr)
            assertTrue("only-root.txt" in git(repo, "ls-files"))

            // rm resolves the path against sub/, not the repository root.
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "subdir")
            val rm = runKg(sub, "rm", "a.txt")
            assertEquals(0, rm.exitCode, rm.stderr)
            assertEquals("rm 'sub/a.txt'\n", rm.stdoutText())
            assertTrue(Files.exists(repo.resolve("a.txt")))
            assertTrue(!Files.exists(repo.resolve("sub/a.txt")))
            assertEquals(listOf("a.txt", "root.txt"), git(repo, "ls-files")
                .lineSequence().filter { it.isNotEmpty() && !it.startsWith("sub/") &&
                    it != "only-root.txt" }.sorted().toList())

            // Escaping the worktree is rejected.
            val outside = runKg(sub, "add", "../../outside.txt")
            assertEquals(128, outside.exitCode)
            assertTrue(outside.stderr.contains("outside"), outside.stderr)
        }
    }

    @Test
    fun pathspecWildcardsSelectTheSamePathsAsGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("sub/deep/deeper"))
            for (name in listOf(
                "top.txt", "a.log", "lit*.txt", "q?.txt", "br[x].txt",
                "sub/a.txt", "sub/x.log", "sub/deep/b.txt",
                "sub/deep/deeper/c.txt"
            )) {
                Files.createDirectories(repo.resolve(name).parent)
                Files.writeString(repo.resolve(name), "x\n")
            }
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            val patterns = listOf(
                "*.txt",
                "sub/*.txt",
                "sub/**/*.txt",
                "sub/dee*",
                "?ub/a.txt",
                "sub/[ab]*.txt",
                "lit\\*.txt",
                "q\\?.txt",
                "br\\[x\\].txt",
                "nope*"
            )
            for (pattern in patterns) {
                val expected = runGit(repo, "ls-files", "--", pattern)
                val actual = runKg(repo, "ls-files", "--", pattern)
                assertEquals(0, expected.exitCode, expected.stderr)
                assertEquals(0, actual.exitCode, actual.stderr)
                assertEquals(
                    expected.stdoutText(),
                    actual.stdoutText(),
                    "pattern=$pattern"
                )
            }

            // Quoted wildcard add selects the same files as git.
            Files.writeString(repo.resolve("new-one.txt"), "one\n")
            Files.writeString(repo.resolve("new-two.txt"), "two\n")
            Files.writeString(repo.resolve("ignored.log"), "log\n")
            val add = runKg(repo, "add", "--", "new-*.txt")
            assertEquals(0, add.exitCode, add.stderr)
            assertEquals(
                listOf("new-one.txt", "new-two.txt"),
                git(repo, "status", "--porcelain")
                    .lineSequence().filter { it.startsWith("A  ") }
                    .map { it.removePrefix("A  ") }.sorted().toList()
            )
        }
    }

    @Test
    fun wildcardPathspecsStageAndRemoveLiteralMetacharPathsAlongsideGlobSiblings() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            val files = listOf(
                "[ab]/file", "a/file", "b/file",
                "a*b", "axb", "aqb",
                "a?b", "a[b]", "ab"
            )
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                for (name in files) {
                    Files.createDirectories(repo.resolve(name).parent)
                    Files.writeString(repo.resolve(name), "$name\n")
                }
            }

            // A wildcard pathspec stages both its glob matches and a file whose
            // name is literally the (unescaped) pattern.
            val addPatterns = listOf("[ab]/file", "a*b", "a?b", "a[b]", "a\\*b")
            for (pattern in addPatterns) {
                val expected = runGit(gitRepo, "add", "--", pattern)
                val actual = runKg(kgitRepo, "add", "--", pattern)
                val label = "add $pattern"
                assertEquals(expected.exitCode, actual.exitCode, "$label: ${actual.stderr}")
                assertEquals(expected.stdoutText(), actual.stdoutText(), label)
                assertEquals(expected.stderr, actual.stderr, label)
                assertEquals(
                    git(gitRepo, "ls-files", "-s"),
                    git(kgitRepo, "ls-files", "-s"),
                    label
                )
            }

            for (repo in listOf(gitRepo, kgitRepo)) {
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            }

            // `rm` must remove the same literal and glob-matched paths. The
            // escaped pattern removes only the file named `a*b`.
            val rmPatterns = listOf("a\\*b", "a[b]", "a?b", "[ab]/file")
            for (pattern in rmPatterns) {
                val expected = runGit(gitRepo, "rm", "--", pattern)
                val actual = runKg(kgitRepo, "rm", "--", pattern)
                val label = "rm $pattern"
                assertEquals(expected.exitCode, actual.exitCode, "$label: ${actual.stderr}")
                assertEquals(expected.stdoutText(), actual.stdoutText(), label)
                assertEquals(expected.stderr, actual.stderr, label)
                assertEquals(
                    git(gitRepo, "ls-files", "-s"),
                    git(kgitRepo, "ls-files", "-s"),
                    label
                )
            }

            assertEquals(
                git(gitRepo, "status", "--porcelain"),
                git(kgitRepo, "status", "--porcelain")
            )
            for (name in files) {
                assertFalse(Files.exists(kgitRepo.resolve(name)), name)
            }
        }
    }

    @Test
    fun coreExcludesFileMatchesGitForRelativeAndAbsolutePaths() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve(".globalignore"), "*.dat\n")
            Files.writeString(repo.resolve("a.dat"), "ignored\n")
            Files.writeString(repo.resolve("keep.txt"), "kept\n")
            Files.createDirectories(repo.resolve("sub"))
            Files.writeString(repo.resolve("sub/b.dat"), "ignored\n")

            git(repo, "config", "core.excludesFile", ".globalignore")
            assertEquals(
                git(repo, "ls-files", "-o", "--exclude-standard"),
                runKg(repo, "ls-files", "-o", "--exclude-standard").stdoutText()
            )
            assertEquals(
                runGit(repo, "-c", "status.renames=false", "status", "--porcelain").stdoutText(),
                runKg(repo, "status", "--porcelain").stdoutText()
            )

            val absolute = root.resolve("absolute.ignore")
            Files.writeString(absolute, "*.log\n")
            Files.writeString(repo.resolve("debug.log"), "ignored\n")
            git(repo, "config", "core.excludesFile", absolute.toString())
            assertEquals(
                git(repo, "ls-files", "-o", "--exclude-standard"),
                runKg(repo, "ls-files", "-o", "--exclude-standard").stdoutText()
            )
        }
    }

    @Test
    fun addAllPreservesSkipWorktreeEntriesVerifiedWithGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/a.txt"), "a\n")
            Files.writeString(repo.resolve("dir/b.txt"), "b\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            git(repo, "update-index", "--index-version", "3")
            git(repo, "update-index", "--skip-worktree", "dir/a.txt")
            Files.delete(repo.resolve("dir/a.txt"))

            val add = runKg(repo, "add", "-A")
            assertEquals(0, add.exitCode, add.stderr)
            val listed = git(repo, "ls-files", "-t")
            assertTrue("S dir/a.txt" in listed, listed)
            assertEquals("", runGit(repo, "status", "--porcelain").stdoutText())
            assertEquals(0, runGit(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    private fun initRmRepository(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("a.txt"), "one\n")
        git(repo, "add", ".")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
    }

    private fun assumePosix() {
        assumeTrue(
            !System.getProperty("os.name").lowercase().contains("win"),
            "POSIX permissions are required"
        )
    }

    private fun supportsSymlinks(repo: Path): Boolean = try {
        Files.createDirectories(repo)
        val probe = repo.resolve(".symlink-probe")
        Files.createSymbolicLink(probe, Path.of("target"))
        Files.delete(probe)
        true
    } catch (_: Exception) {
        false
    }
}
