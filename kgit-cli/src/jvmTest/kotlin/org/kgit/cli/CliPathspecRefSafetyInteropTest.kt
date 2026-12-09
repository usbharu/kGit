package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Regression coverage for pathspec and ref safety fixes that must agree with
 * the Git CLI.
 */
@MutationTest
class CliPathspecRefSafetyInteropTest {
    @Test
    fun emptyPathspecIsRejectedByDestructiveCommands() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve("keep.txt"), "base\n")
                Files.createDirectories(repo.resolve("dir"))
                Files.writeString(repo.resolve("dir/nested.txt"), "base\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            }

            for (args in listOf(
                arrayOf("rm", "-r", ""),
                arrayOf("add", "-A", ""),
                arrayOf("checkout", "--", "")
            )) {
                val expected = runGit(gitRepo, *args)
                val actual = runKg(kgitRepo, *args)
                val label = args.joinToString(" ") { "'$it'" }
                assertEquals(expected.exitCode, actual.exitCode, label)
                assertEquals(expected.stderr, actual.stderr, label)
                assertEquals(128, actual.exitCode, label)
            }

            assertEquals("", git(gitRepo, "status", "--porcelain"))
            assertEquals("", git(kgitRepo, "status", "--porcelain"))
            assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"))
            assertTrue(Files.exists(kgitRepo.resolve("keep.txt")))
            assertTrue(Files.exists(kgitRepo.resolve("dir/nested.txt")))
        }
    }

    @Test
    fun updateOnlyAddRequiresAPathInTheIndex() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("tracked.txt"), "base\n")
            git(repo, "add", "tracked.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            Files.writeString(repo.resolve("untracked.txt"), "new\n")

            val expected = runGit(repo, "add", "-u", "untracked.txt")
            val actual = runKg(repo, "add", "-u", "untracked.txt")
            assertEquals(128, expected.exitCode)
            assertEquals(expected.exitCode, actual.exitCode)
            assertEquals(git(repo, "ls-files"), runKg(repo, "ls-files").stdoutText())
            assertTrue(git(repo, "status", "--porcelain").contains("?? untracked.txt"))

            Files.writeString(repo.resolve("tracked.txt"), "changed\n")
            val tracked = runKg(repo, "add", "-u", "tracked.txt")
            assertEquals(0, tracked.exitCode, tracked.stderr)
            assertTrue(git(repo, "status", "--porcelain").contains("M  tracked.txt"))
        }
    }

    @Test
    fun trailingSlashPathspecNeverSelectsAFileWithThatName() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve("f"), "base\n")
                Files.createDirectories(repo.resolve("d"))
                Files.writeString(repo.resolve("d/child.txt"), "base\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
                Files.writeString(repo.resolve("f"), "changed\n")
            }

            val rmFile = arrayOf("rm", "f/")
            val expectedRm = runGit(gitRepo, *rmFile)
            val actualRm = runKg(kgitRepo, *rmFile)
            assertEquals(expectedRm.exitCode, actualRm.exitCode)
            assertEquals(expectedRm.stderr, actualRm.stderr)
            assertEquals("changed\n", Files.readString(kgitRepo.resolve("f")))

            val checkoutFile = arrayOf("checkout", "--", "f/")
            val expectedCheckout = runGit(gitRepo, *checkoutFile)
            val actualCheckout = runKg(kgitRepo, *checkoutFile)
            assertEquals(expectedCheckout.exitCode, actualCheckout.exitCode)
            assertEquals(expectedCheckout.stderr, actualCheckout.stderr)
            assertEquals("changed\n", Files.readString(kgitRepo.resolve("f")))

            val rmDir = arrayOf("rm", "-r", "d/")
            val expectedDir = runGit(gitRepo, *rmDir)
            val actualDir = runKg(kgitRepo, *rmDir)
            assertEquals(expectedDir.exitCode, actualDir.exitCode)
            assertEquals(expectedDir.stdoutText(), actualDir.stdoutText())
            assertEquals(expectedDir.stderr, actualDir.stderr)
            assertFalse(Files.exists(kgitRepo.resolve("d/child.txt")))
            assertEquals(git(gitRepo, "ls-files", "-s"), git(kgitRepo, "ls-files", "-s"))
        }
    }

    @Test
    fun directoryOnlyWildcardMatchesNothingLikeGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("d1"))
            Files.writeString(repo.resolve("d1/a.txt"), "a\n")
            Files.createDirectories(repo.resolve("d2"))
            Files.writeString(repo.resolve("d2/b.md"), "b\n")
            Files.writeString(repo.resolve("d-file"), "file\n")
            git(repo, "add", ".")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            val expected = runGit(repo, "ls-files", "--", "d*/")
            assertEquals(0, expected.exitCode, expected.stderr)
            val listed = runKg(repo, "ls-files", "--", "d*/")
            assertEquals(0, listed.exitCode, listed.stderr)
            assertEquals(expected.stdoutText(), listed.stdoutText())
            assertEquals("", listed.stdoutText())

            val literal = runKg(repo, "ls-files", "--", "d1/")
            assertEquals(0, literal.exitCode, literal.stderr)
            assertEquals("d1/a.txt\n", literal.stdoutText())
        }
    }

    @Test
    fun wildcardPathspecDoesNotSelectAncestorDirectories() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve("keep.txt"), "keep\n")
                Files.createDirectories(repo.resolve("d.txt"))
                Files.writeString(repo.resolve("d.txt/a.md"), "markdown\n")
                Files.createDirectories(repo.resolve("sub/deep"))
                Files.writeString(repo.resolve("sub/deep/a"), "deep\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            }

            val rm = arrayOf("rm", "*.txt")
            val expected = runGit(gitRepo, *rm)
            val actual = runKg(kgitRepo, *rm)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(expected.stderr, actual.stderr)
            assertEquals(git(gitRepo, "ls-files", "-s"), git(kgitRepo, "ls-files", "-s"))
            assertTrue(Files.exists(kgitRepo.resolve("d.txt/a.md")))

            // Git does not treat a wildcard that happens to match a directory
            // as a subtree selection.
            val expectedQuestion = runGit(gitRepo, "ls-files", "--", "sub/dee?")
            val actualQuestion = runKg(kgitRepo, "ls-files", "--", "sub/dee?")
            assertEquals(expectedQuestion.exitCode, actualQuestion.exitCode)
            assertEquals(expectedQuestion.stdoutText(), actualQuestion.stdoutText())
            assertEquals("", actualQuestion.stdoutText())
        }
    }

    @Test
    fun symbolicRefRefusesToDeleteHead() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                commitFile(repo)
            }

            val expected = runGit(gitRepo, "symbolic-ref", "-d", "HEAD")
            val actual = runKg(kgitRepo, "symbolic-ref", "-d", "HEAD")
            assertEquals(expected.exitCode, actual.exitCode)
            assertEquals(expected.stderr, actual.stderr)
            assertTrue(Files.isRegularFile(kgitRepo.resolve(".git/HEAD")))
            assertEquals("refs/heads/main\n", runKg(kgitRepo, "symbolic-ref", "HEAD").stdoutText())
        }
    }

    @Test
    fun updateRefRejectsMissingObjectsAndNonCommitsForBranches() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            val commit = git(repo, "rev-parse", "HEAD").trim()
            val blob = git(repo, "hash-object", "hello.txt").trim()
            val missing = "1111111111111111111111111111111111111111"

            val absent = runKg(repo, "update-ref", "refs/heads/missing", missing)
            assertEquals(128, absent.exitCode)
            assertEquals(1, runGit(repo, "show-ref", "--verify", "--quiet", "refs/heads/missing").exitCode)

            val blobBranch = runKg(repo, "update-ref", "refs/heads/blob", blob)
            assertEquals(128, blobBranch.exitCode)
            assertEquals(1, runGit(repo, "show-ref", "--verify", "--quiet", "refs/heads/blob").exitCode)

            val headBlob = runKg(repo, "update-ref", "--no-deref", "HEAD", blob)
            assertEquals(128, headBlob.exitCode)
            assertEquals("refs/heads/main\n", runKg(repo, "symbolic-ref", "HEAD").stdoutText())

            // Tags may point at any existing object.
            val tagBlob = runKg(repo, "update-ref", "refs/tags/blob-tag", blob)
            assertEquals(0, tagBlob.exitCode, tagBlob.stderr)
            assertEquals("blob\n", git(repo, "cat-file", "-t", "refs/tags/blob-tag"))

            // An annotated tag names the tag object, not the commit, so a
            // branch update must reject it unless the caller peels explicitly.
            git(repo, "tag", "-a", "-m", "annotated", "v1")
            val expectedTag = runGit(repo, "update-ref", "refs/heads/from-tag", "v1")
            val fromTag = runKg(repo, "update-ref", "refs/heads/from-tag", "v1")
            assertEquals(expectedTag.exitCode, fromTag.exitCode)
            assertEquals(128, fromTag.exitCode)
            assertEquals(
                1,
                runGit(repo, "show-ref", "--verify", "--quiet", "refs/heads/from-tag").exitCode
            )

            val fromPeeledTag = runKg(repo, "update-ref", "refs/heads/from-tag", "v1^{}")
            assertEquals(0, fromPeeledTag.exitCode, fromPeeledTag.stderr)
            assertEquals(
                git(repo, "rev-parse", "v1^{commit}"),
                git(repo, "rev-parse", "refs/heads/from-tag")
            )
            assertEquals("commit\n", git(repo, "cat-file", "-t", "refs/heads/from-tag"))
            assertEquals("refs/heads/main\n", runKg(repo, "symbolic-ref", "HEAD").stdoutText())
            assertEquals(commit, git(repo, "rev-parse", "HEAD").trim())
            assertEquals(0, runGit(repo, "fsck", "--no-dangling").exitCode)
        }
    }

    @Test
    fun updateRefRefusesToWriteMergeAndFetchPseudoRefs() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            Files.writeString(repo.resolve("second.txt"), "second\n")
            git(repo, "add", "second.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")
            val first = git(repo, "rev-parse", "HEAD~1").trim()

            for (name in listOf("MERGE_HEAD", "FETCH_HEAD")) {
                val expectedUpdate = runGit(repo, "update-ref", name, first)
                val actualUpdate = runKg(repo, "update-ref", name, first)
                assertEquals(128, expectedUpdate.exitCode)
                assertEquals(expectedUpdate.exitCode, actualUpdate.exitCode)
                assertFalse(Files.exists(repo.resolve(".git/$name")))

                // A stale file cannot be deleted through update-ref either.
                Files.writeString(repo.resolve(".git/$name"), "$first\n")
                val expectedDelete = runGit(repo, "update-ref", "-d", name)
                val actualDelete = runKg(repo, "update-ref", "-d", name)
                assertEquals(1, expectedDelete.exitCode)
                assertEquals(expectedDelete.exitCode, actualDelete.exitCode)
                assertTrue(Files.exists(repo.resolve(".git/$name")))
                Files.delete(repo.resolve(".git/$name"))
            }

            // Other pseudo-refs are ordinary per-worktree state and stay writable.
            for (name in listOf("ORIG_HEAD", "AUTO_MERGE")) {
                val update = runKg(repo, "update-ref", name, first)
                assertEquals(0, update.exitCode, update.stderr)
                assertEquals(first, git(repo, "rev-parse", name).trim())
                val delete = runKg(repo, "update-ref", "-d", name)
                assertEquals(0, delete.exitCode, delete.stderr)
                assertFalse(Files.exists(repo.resolve(".git/$name")))
            }
        }
    }

    @Test
    fun branchMoveRefusesToOverwriteTheCheckedOutBranch() {
        requireGit()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                commitFile(repo)
                git(repo, "branch", "feature")
                commitFile(repo, fileName = "second.txt", contents = "second\n", message = "two")
            }
            val gitMain = git(gitRepo, "rev-parse", "main").trim()
            val gitFeature = git(gitRepo, "rev-parse", "feature").trim()
            val kgitMain = git(kgitRepo, "rev-parse", "main").trim()
            val kgitFeature = git(kgitRepo, "rev-parse", "feature").trim()
            // Both repositories contain the same content, but their commit
            // ids need not match: this fixture uses wall-clock commit dates.
            assertEquals(
                git(gitRepo, "rev-parse", "main^{tree}"),
                git(kgitRepo, "rev-parse", "main^{tree}")
            )
            assertEquals(
                git(gitRepo, "rev-parse", "feature^{tree}"),
                git(kgitRepo, "rev-parse", "feature^{tree}")
            )

            for (flag in listOf("-m", "-M")) {
                val expected = runGit(gitRepo, "branch", flag, "feature", "main")
                val actual = runKg(kgitRepo, "branch", flag, "feature", "main")
                assertEquals(128, expected.exitCode)
                assertEquals(expected.exitCode, actual.exitCode, actual.stderr)

                assertEquals(kgitMain, git(kgitRepo, "rev-parse", "main").trim())
                assertEquals(kgitFeature, git(kgitRepo, "rev-parse", "feature").trim())
                assertEquals("main\n", git(kgitRepo, "branch", "--show-current"))
            }
        }
    }

    @Test
    fun renamingTheCurrentBranchUpdatesBothBranchAndHeadReflogs() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            val first = git(repo, "rev-parse", "HEAD").trim()
            val headLogBefore = Files.readAllLines(repo.resolve(".git/logs/HEAD"))

            val rename = runKg(repo, "branch", "-m", "main", "trunk")
            assertEquals(0, rename.exitCode, rename.stderr)
            assertEquals("trunk\n", git(repo, "branch", "--show-current"))

            val branchLog = Files.readAllLines(repo.resolve(".git/logs/refs/heads/trunk"))
            assertEquals(2, branchLog.size)
            assertTrue(
                branchLog[1].endsWith("\tBranch: renamed refs/heads/main to refs/heads/trunk"),
                branchLog[1]
            )

            val headLog = Files.readAllLines(repo.resolve(".git/logs/HEAD"))
            assertEquals(headLogBefore.size + 2, headLog.size)
            val removed = headLog[headLog.size - 2]
            assertTrue(
                removed.startsWith("$first ${"0".repeat(40)} "),
                removed
            )
            assertTrue(
                removed.endsWith(
                    "\tBranch: renamed refs/heads/main to refs/heads/trunk"
                ),
                removed
            )
            assertTrue(
                headLog[headLog.size - 1].startsWith("${"0".repeat(40)} $first "),
                headLog[headLog.size - 1]
            )
        }
    }

    @Test
    fun branchForceRenameReplacesTheDestinationReflogWithTheSourceReflog() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo)
            val first = git(repo, "rev-parse", "HEAD").trim()
            git(repo, "branch", "source")
            commitFile(repo, fileName = "second.txt", contents = "second\n", message = "two")
            val second = git(repo, "rev-parse", "HEAD").trim()
            git(repo, "branch", "dest")

            val sourceLog = Files.readAllLines(repo.resolve(".git/logs/refs/heads/source"))
            val destLog = Files.readAllLines(repo.resolve(".git/logs/refs/heads/dest"))
            assertEquals(1, sourceLog.size)
            assertEquals(1, destLog.size)
            assertTrue(sourceLog[0].contains(first))
            assertTrue(destLog[0].contains(second))

            val rename = runKg(repo, "branch", "-M", "source", "dest")
            assertEquals(0, rename.exitCode, rename.stderr)

            assertEquals(first, git(repo, "rev-parse", "dest").trim())
            assertEquals(1, runGit(repo, "show-ref", "--verify", "--quiet", "refs/heads/source").exitCode)
            assertFalse(Files.exists(repo.resolve(".git/logs/refs/heads/source")))

            val movedLog = Files.readAllLines(repo.resolve(".git/logs/refs/heads/dest"))
            assertEquals(2, movedLog.size)
            assertEquals(sourceLog[0], movedLog[0], "the source reflog must be moved")
            assertTrue(
                movedLog[1].endsWith("\tBranch: renamed refs/heads/source to refs/heads/dest"),
                movedLog[1]
            )
            assertTrue(
                movedLog.none { it.contains(second) },
                "the overwritten destination reflog must not survive the rename"
            )
        }
    }

    @Test
    fun posixBackslashFileNameIsTreatedAsALiteralPath() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            val name = "back\\slash.txt"
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.writeString(repo.resolve(name), "base\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            }

            assertEquals("", git(gitRepo, "status", "--porcelain"))
            assertEquals("", git(kgitRepo, "status", "--porcelain"))

            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(repo.resolve(name), "changed\n")
            }
            val expectedStatus = runGit(gitRepo, "status", "--porcelain")
            val actualStatus = runKg(kgitRepo, "status", "--porcelain")
            assertEquals(expectedStatus.stdoutText(), actualStatus.stdoutText())
            assertEquals(expectedStatus.stderr, actualStatus.stderr)

            val expectedCheckout = runGit(gitRepo, "checkout", "--", name)
            val actualCheckout = runKg(kgitRepo, "checkout", "--", name)
            assertEquals(expectedCheckout.exitCode, actualCheckout.exitCode, actualCheckout.stderr)
            assertEquals(expectedCheckout.stderr, actualCheckout.stderr)
            assertEquals("base\n", Files.readString(kgitRepo.resolve(name)))

            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(repo.resolve(name), "staged\n")
            }
            val expectedAdd = runGit(gitRepo, "add", "--", name)
            val actualAdd = runKg(kgitRepo, "add", "--", name)
            assertEquals(expectedAdd.exitCode, actualAdd.exitCode, actualAdd.stderr)
            assertEquals(expectedAdd.stderr, actualAdd.stderr)
            assertEquals(expectedAdd.stdoutText(), actualAdd.stdoutText())
            assertEquals(git(gitRepo, "ls-files", "-s"), git(kgitRepo, "ls-files", "-s"))
            assertEquals(git(gitRepo, "status", "--porcelain"), git(kgitRepo, "status", "--porcelain"))

            val expectedRm = runGit(gitRepo, "rm", "-f", "--", name)
            val actualRm = runKg(kgitRepo, "rm", "-f", "--", name)
            assertEquals(expectedRm.exitCode, actualRm.exitCode, actualRm.stderr)
            assertEquals(expectedRm.stdoutText(), actualRm.stdoutText())
            assertEquals(expectedRm.stderr, actualRm.stderr)
            assertFalse(Files.exists(gitRepo.resolve(name)))
            assertFalse(Files.exists(kgitRepo.resolve(name)))

            // Adding a not-yet-tracked backslash name exercises the directory
            // walk, not just index-side pathspec matching.
            val untracked = "new\\file.txt"
            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.writeString(repo.resolve(untracked), "new\n")
            }
            val expectedNew = runGit(gitRepo, "add", "--", untracked)
            val actualNew = runKg(kgitRepo, "add", "--", untracked)
            assertEquals(expectedNew.exitCode, actualNew.exitCode, actualNew.stderr)
            assertEquals(expectedNew.stderr, actualNew.stderr)
            assertEquals(git(gitRepo, "ls-files", "-s"), git(kgitRepo, "ls-files", "-s"))
            assertEquals(git(gitRepo, "status", "--porcelain"), git(kgitRepo, "status", "--porcelain"))
        }
    }


    @Test
    fun backslashLiteralAndDirectoryOnlyWildcardDoNotDeleteSiblings() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.createDirectories(repo.resolve("ab"))
                Files.createDirectories(repo.resolve("a"))
                Files.createDirectories(repo.resolve("d*"))
                Files.createDirectories(repo.resolve("d1"))
                Files.writeString(repo.resolve("ab/x.txt"), "x\n")
                Files.writeString(repo.resolve("a/y.txt"), "y\n")
                Files.writeString(repo.resolve("a\\b"), "backslash\n")
                Files.writeString(repo.resolve("d*/x.txt"), "star dir\n")
                Files.writeString(repo.resolve("d1/x.txt"), "d1\n")
                Files.writeString(repo.resolve("xz1"), "z\n")
                Files.writeString(repo.resolve("x\\z1"), "backslash z\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            }

            val expectedRm = runGit(gitRepo, "rm", "--", "a\\b")
            val actualRm = runKg(kgitRepo, "rm", "--", "a\\b")
            assertEquals(expectedRm.exitCode, actualRm.exitCode, actualRm.stderr)
            assertEquals(expectedRm.stdoutText(), actualRm.stdoutText())
            assertTrue(Files.exists(kgitRepo.resolve("ab/x.txt")))
            assertTrue(Files.exists(kgitRepo.resolve("a/y.txt")))
            assertEquals(
                git(gitRepo, "status", "--porcelain"),
                git(kgitRepo, "status", "--porcelain")
            )

            val expectedWildcard = runGit(gitRepo, "rm", "-r", "--", "a*/")
            val actualWildcard = runKg(kgitRepo, "rm", "-r", "--", "a*/")
            assertEquals(128, expectedWildcard.exitCode, expectedWildcard.stderr)
            assertEquals(expectedWildcard.exitCode, actualWildcard.exitCode, actualWildcard.stderr)
            assertTrue(Files.exists(kgitRepo.resolve("ab/x.txt")))
            assertTrue(Files.exists(kgitRepo.resolve("a/y.txt")))

            // Git removes the backslash before an ordinary character when the
            // pattern contains an active wildcard.
            val expectedBackslashWildcard = runGit(gitRepo, "rm", "-r", "--", "x\\z*")
            val actualBackslashWildcard = runKg(kgitRepo, "rm", "-r", "--", "x\\z*")
            assertEquals(
                expectedBackslashWildcard.exitCode,
                actualBackslashWildcard.exitCode,
                actualBackslashWildcard.stderr
            )
            assertEquals(
                expectedBackslashWildcard.stdoutText(),
                actualBackslashWildcard.stdoutText()
            )
            assertFalse(Files.exists(kgitRepo.resolve("xz1")))
            assertTrue(Files.exists(kgitRepo.resolve("x\\z1")))

            // A trailing slash is a literal directory prefix, so `d*/` selects
            // the directory literally named `d*`, not `d1`.
            val expectedDirectory = runGit(gitRepo, "rm", "-r", "--", "d*/")
            val actualDirectory = runKg(kgitRepo, "rm", "-r", "--", "d*/")
            assertEquals(expectedDirectory.exitCode, actualDirectory.exitCode, actualDirectory.stderr)
            assertEquals(expectedDirectory.stdoutText(), actualDirectory.stdoutText())
            assertFalse(Files.exists(kgitRepo.resolve("d*/x.txt")))
            assertTrue(Files.exists(kgitRepo.resolve("d1/x.txt")))
        }
    }


    @Test
    fun trailingSlashAndConsecutiveBackslashesMatchGit() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.createDirectories(repo.resolve("d*"))
                Files.createDirectories(repo.resolve("d\\*"))
                Files.writeString(repo.resolve("d*/file"), "star\n")
                Files.writeString(repo.resolve("d\\*/file"), "backslash star\n")
                Files.writeString(repo.resolve("a\\\\b"), "two\n")
                Files.writeString(repo.resolve("a\\b"), "one\n")
                Files.writeString(repo.resolve("ab"), "plain\n")
            }

            val expectedAdd = runGit(gitRepo, "add", "--", "d\\*/")
            val actualAdd = runKg(kgitRepo, "add", "--", "d\\*/")
            assertEquals(expectedAdd.exitCode, actualAdd.exitCode, actualAdd.stderr)
            assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"))

            val expectedRm = runGit(gitRepo, "rm", "--", "a\\\\b")
            val actualRm = runKg(kgitRepo, "rm", "--", "a\\\\b")
            assertEquals(expectedRm.exitCode, actualRm.exitCode, actualRm.stderr)
            assertEquals(expectedRm.stdoutText(), actualRm.stdoutText())
            assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"))
            assertEquals(
                git(gitRepo, "status", "--porcelain"),
                git(kgitRepo, "status", "--porcelain")
            )
        }
    }

    @Test
    fun escapedStarDirectoryPathspecRequiresTheLiteralName() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.createDirectories(repo.resolve("d*"))
                Files.writeString(repo.resolve("d*/file"), "star\n")
            }

            val expected = runGit(gitRepo, "add", "--", "d\\*/")
            val actual = runKg(kgitRepo, "add", "--", "d\\*/")
            assertEquals(128, expected.exitCode, expected.stderr)
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"))

            for (repo in listOf(gitRepo, kgitRepo)) {
                Files.createDirectories(repo.resolve("d\\*"))
                Files.writeString(repo.resolve("d\\*/file"), "backslash star\n")
            }
            val expectedWithMatch = runGit(gitRepo, "add", "--", "d\\*/")
            val actualWithMatch = runKg(kgitRepo, "add", "--", "d\\*/")
            assertEquals(expectedWithMatch.exitCode, actualWithMatch.exitCode, actualWithMatch.stderr)
            assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"))
            assertEquals("\"d\\\\*/file\"\n", git(kgitRepo, "ls-files"))
        }
    }

    @Test
    fun dotFromAMetacharacterDirectoryIsALiteralDirectoryPrefix() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                Files.createDirectories(repo.resolve("star*"))
                Files.createDirectories(repo.resolve("star1"))
                Files.writeString(repo.resolve("star*/file"), "star\n")
                Files.writeString(repo.resolve("star1/file"), "sibling\n")
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            }
            val expected = runGit(gitRepo.resolve("star*"), "ls-files", "--", ".")
            val actual = runKg(kgitRepo.resolve("star*"), "ls-files", "--", ".")
            assertEquals(expected.exitCode, actual.exitCode, actual.stderr)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals("file\n", actual.stdoutText())
        }
    }

    private fun assumePosix() {
        assumeTrue(
            !System.getProperty("os.name").lowercase().contains("win"),
            "POSIX file names are required"
        )
    }
}
