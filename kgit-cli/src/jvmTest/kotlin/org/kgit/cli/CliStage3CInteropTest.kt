package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Stage 3C interoperability: fast-forward and three-way merges, conflict state,
 * merge-aware commits and abort must leave repositories that the real Git CLI
 * can read and that match Git's observable results.
 */
@MutationTest
class CliStage3CInteropTest {
    private fun mergeEnv(epoch: Long): Map<String, String> = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@$epoch +0900",
        "GIT_COMMITTER_DATE" to "@$epoch +0900"
    )

    private fun commitEnv(epoch: Long): Map<String, String> = mergeEnv(epoch)

    private fun gitRun(
        repo: Path,
        slot: Long,
        vararg args: String,
        input: ByteArray? = null
    ): GitResult = runGit(
        repo,
        *args,
        input = input,
        environment = mergeEnv(slot)
    )

    private fun kg(repo: Path, slot: Long, vararg args: String): CliResult =
        runKg(repo, *args, env = mergeEnv(slot))

    private fun gitOk(repo: Path, slot: Long, vararg args: String): String {
        val result = gitRun(repo, slot, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun kgOk(repo: Path, slot: Long, vararg args: String): CliResult {
        val result = kg(repo, slot, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }

    private fun commitAll(repo: Path, slot: Long, message: String): String {
        gitOk(repo, slot, "add", "-A")
        gitOk(repo, slot, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, slot, "rev-parse", "HEAD").trim()
    }

    private fun buildRepo(repo: Path, block: (Path) -> Unit) {
        initGitRepository(repo)
        block(repo)
    }

    private fun copyRepo(from: Path, to: Path) {
        Files.walk(from).use { stream ->
            stream.forEach { source ->
                if (!Files.isDirectory(source) && !Files.isRegularFile(source)) return@forEach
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

    private fun withPair(block: (Path, Path) -> Unit) {
        withTempDir { root ->
            val repo = root.resolve("kgit")
            val reference = root.resolve("git")
            Files.createDirectories(repo)
            block(repo, reference)
        }
    }

    private fun preparePair(
        repo: Path,
        reference: Path,
        block: (Path) -> Unit
    ) {
        buildRepo(repo, block)
        copyRepo(repo, reference)
    }

    private fun assertRepoStateEqual(repo: Path, reference: Path, compareHead: Boolean = true) {
        if (compareHead) {
            assertEquals(
                gitOk(reference, 0, "rev-parse", "HEAD").trim(),
                gitOk(repo, 0, "rev-parse", "HEAD").trim(),
                "HEAD"
            )
        }
        assertEquals(
            gitOk(reference, 0, "rev-parse", "HEAD^{tree}").trim(),
            gitOk(repo, 0, "rev-parse", "HEAD^{tree}").trim(),
            "tree"
        )
        assertEquals(
            gitOk(reference, 0, "status", "--porcelain"),
            gitOk(repo, 0, "status", "--porcelain"),
            "porcelain status"
        )
        assertEquals(
            gitOk(reference, 0, "ls-files", "-u"),
            gitOk(repo, 0, "ls-files", "-u"),
            "unmerged index"
        )
        val expectedFiles = worktreeFiles(reference)
        val actualFiles = worktreeFiles(repo)
        assertEquals(expectedFiles.keys, actualFiles.keys, "worktree paths")
        for ((path, expected) in expectedFiles) {
            assertContentEquals(expected, actualFiles.getValue(path), path)
        }
    }

    private fun worktreeFiles(repo: Path): Map<String, ByteArray> {
        val result = sortedMapOf<String, ByteArray>()
        Files.walk(repo).use { stream ->
            stream.forEach { path ->
                val relative = repo.relativize(path)
                if (relative.toString().isEmpty() ||
                    (relative.nameCount > 0 && relative.getName(0).toString() == ".git")
                ) {
                    return@forEach
                }
                if (Files.isRegularFile(path)) {
                    result[relative.toString().replace('\\', '/')] = Files.readAllBytes(path)
                }
            }
        }
        return result
    }

    private fun assertFsckClean(repo: Path) {
        val fsck = runGit(repo, "fsck", "--strict", "--no-dangling")
        assertEquals(0, fsck.exitCode, fsck.stderr)
    }

    @Test
    fun fastForwardMergeMatchesGitHeadFilesStatusAndReflog() {
        withPair { repo, reference ->
            var sideTip = ""
            preparePair(repo, reference) { directory ->
                writeFile(directory, "a.txt", "a\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "c.txt", "c\n")
                sideTip = commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(reference, 1700001000, "merge", "side")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertTrue(actual.stdoutText().contains("Fast-forward"), actual.stdoutText())
            assertEquals(sideTip, gitOk(repo, 1700001000, "rev-parse", "HEAD").trim())
            assertRepoStateEqual(repo, reference)
            assertEquals(
                gitOk(reference, 1700001000, "reflog", "-1", "--format=%gs"),
                gitOk(repo, 1700001000, "reflog", "-1", "--format=%gs")
            )
            assertEquals(
                gitOk(reference, 1700001000, "rev-parse", "ORIG_HEAD").trim(),
                gitOk(repo, 1700001000, "rev-parse", "ORIG_HEAD").trim()
            )
            assertFsckClean(repo)
        }
    }

    @Test
    fun alreadyUpToDateMergeIsANoOp() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "a.txt", "a\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "c.txt", "c\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                gitOk(directory, 1700000300, "merge", "-q", "side")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()
            val reflogBefore = gitOk(repo, 0, "reflog", "--format=%H %gs")

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(reference, 1700001000, "merge", "side")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals("Already up to date.\n", actual.stdoutText())
            assertEquals("Already up to date.\n", expected.stdoutText())
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals(reflogBefore, gitOk(repo, 0, "reflog", "--format=%H %gs"))
        }
    }

    @Test
    fun divergedDifferentFilesCreateTheSameMergeCommitAsGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "base.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "side.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "main.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(
                reference,
                1700001000,
                "-c", "merge.conflictstyle=merge",
                "merge", "side"
            )
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference)
            assertEquals(
                gitOk(reference, 1700001000, "log", "-1", "--format=%P").trim(),
                gitOk(repo, 1700001000, "log", "-1", "--format=%P").trim()
            )
            assertEquals(
                gitOk(reference, 1700001000, "log", "-1", "--format=%B").trim(),
                gitOk(repo, 1700001000, "log", "-1", "--format=%B").trim()
            )
            assertEquals(
                gitOk(reference, 1700001000, "log", "--merges", "--format=%s"),
                gitOk(repo, 1700001000, "log", "--merges", "--format=%s")
            )
            assertTrue(
                gitOk(repo, 1700001000, "reflog", "-1", "--format=%gs")
                    .contains("merge side: Merge made by the 'ort' strategy.")
            )
            assertFsckClean(repo)
        }
    }

    @Test
    fun nonOverlappingSameFileChangesMergeCleanlyLikeGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", "a\nb\nc\nd\ne\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "a\nB\nc\nd\ne\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "a\nb\nc\nd\nE\n")
                commitAll(directory, 1700000200, "main")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(reference, 1700001000, "merge", "side")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertTrue(actual.stdoutText().contains("Auto-merging f.txt"), actual.stdoutText())
            assertRepoStateEqual(repo, reference)
            assertEquals("a\nB\nc\nd\nE\n", Files.readString(repo.resolve("f.txt")))
            assertFsckClean(repo)
        }
    }

    @Test
    fun sameLineConflictMatchesGitThenACommitConcludesTheMerge() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", "a\nb\nc\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "a\nSIDE\nc\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "a\nMAIN\nc\n")
                commitAll(directory, 1700000200, "main")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(
                reference,
                1700001000,
                "-c", "merge.conflictstyle=merge",
                "merge", "side"
            )
            assertEquals(1, actual.exitCode, actual.stderr)
            assertEquals(1, expected.exitCode, expected.stderr)
            assertTrue(
                actual.stdoutText().contains("CONFLICT (content): Merge conflict in f.txt"),
                actual.stdoutText()
            )
            assertTrue(
                actual.stdoutText().contains(
                    "Automatic merge failed; fix conflicts and then commit the result."
                ),
                actual.stdoutText()
            )
            assertRepoStateEqual(repo, reference, compareHead = false)
            assertEquals(
                Files.readString(reference.resolve("f.txt")),
                Files.readString(repo.resolve("f.txt"))
            )
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals(
                gitOk(reference, 0, "rev-parse", "MERGE_HEAD").trim(),
                gitOk(repo, 0, "rev-parse", "MERGE_HEAD").trim()
            )
            assertEquals(
                gitOk(reference, 0, "rev-parse", "ORIG_HEAD").trim(),
                gitOk(repo, 0, "rev-parse", "ORIG_HEAD").trim()
            )
            assertEquals(
                "Merge branch 'side'\n\n# Conflicts:\n#\tf.txt\n",
                Files.readString(repo.resolve(".git/MERGE_MSG"))
            )
            assertTrue(
                Files.readString(reference.resolve(".git/MERGE_MSG"))
                    .startsWith("Merge branch 'side'\n\n# Conflicts:\n#\tf.txt\n")
            )
            assertTrue(
                kgOk(repo, 0, "status").stdoutText().contains("You have unmerged paths.")
            )
            val realGitStatus = gitOk(repo, 0, "status")
            assertTrue(
                realGitStatus.contains("You have unmerged paths."),
                realGitStatus
            )
            assertTrue(
                realGitStatus.contains("git merge --abort"),
                realGitStatus
            )

            writeFile(repo, "f.txt", "a\nRESOLVED\nc\n")
            writeFile(reference, "f.txt", "a\nRESOLVED\nc\n")
            kgOk(repo, 1700001100, "add", "f.txt")
            gitOk(reference, 1700001100, "add", "f.txt")
            val kgitCommit = kgOk(repo, 1700001100, "commit")
            val gitCommit = gitRun(
                reference,
                1700001100,
                "-c", "commit.gpgsign=false",
                "commit", "--no-edit"
            )
            assertEquals(0, gitCommit.exitCode, gitCommit.stderr)
            assertTrue(kgitCommit.stdoutText().contains("Merge branch 'side'"), kgitCommit.stdoutText())
            // MERGE_MSG carries Git's conflict comments on disk; the commit
            // accessor strips them like Git's strip cleanup, so the recorded
            // commit message matches. Tree, parents and state must agree.
            assertRepoStateEqual(repo, reference, compareHead = false)
            assertEquals(
                gitOk(reference, 0, "rev-parse", "HEAD^{tree}").trim(),
                gitOk(repo, 0, "rev-parse", "HEAD^{tree}").trim()
            )
            assertEquals(
                gitOk(reference, 1700001100, "log", "-1", "--format=%P").trim(),
                gitOk(repo, 1700001100, "log", "-1", "--format=%P").trim()
            )
            assertEquals(
                "Merge branch 'side'\n\n# Conflicts:\n#\tf.txt",
                gitOk(repo, 1700001100, "log", "-1", "--format=%B").trim()
            )
            assertEquals(
                2,
                gitOk(repo, 1700001100, "log", "-1", "--format=%P").trim()
                    .split(' ').size
            )
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MSG")))
            assertEquals(
                "commit (merge): Merge branch 'side'",
                gitOk(repo, 1700001100, "reflog", "-1", "--format=%gs").trim()
            )
            assertFsckClean(repo)
        }
    }

    @Test
    fun addAddAndModifyDeleteConflictsMatchGitStagesAndStatus() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "deleted-by-them.txt", "base\n")
                writeFile(directory, "deleted-by-us.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "addadd.txt", "side\n")
                gitOk(directory, 1700000100, "rm", "-q", "deleted-by-them.txt")
                writeFile(directory, "deleted-by-us.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "addadd.txt", "main\n")
                writeFile(directory, "deleted-by-them.txt", "main\n")
                gitOk(directory, 1700000200, "rm", "-q", "deleted-by-us.txt")
                commitAll(directory, 1700000200, "main")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(
                reference,
                1700001000,
                "-c", "merge.conflictstyle=merge",
                "merge", "side"
            )
            assertEquals(1, actual.exitCode, actual.stderr)
            assertEquals(1, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference, compareHead = false)
            assertEquals(
                Files.readString(reference.resolve("addadd.txt")),
                Files.readString(repo.resolve("addadd.txt"))
            )
            assertTrue(Files.readString(repo.resolve("addadd.txt")).contains("<<<<<<< HEAD"))
            assertEquals(
                "main\n",
                Files.readString(repo.resolve("deleted-by-them.txt"))
            )
            assertEquals(
                "side\n",
                Files.readString(repo.resolve("deleted-by-us.txt"))
            )
            assertEquals(
                gitOk(reference, 0, "ls-files", "-u"),
                gitOk(repo, 0, "ls-files", "-u")
            )
            val status = kgOk(repo, 0, "status").stdoutText()
            assertTrue(status.contains("both added:      addadd.txt"), status)
            assertTrue(status.contains("deleted by them: deleted-by-them.txt"), status)
            assertTrue(status.contains("deleted by us:   deleted-by-us.txt"), status)
            assertEquals(
                "Merge branch 'side'\n\n# Conflicts:\n" +
                    "#\taddadd.txt\n" +
                    "#\tdeleted-by-them.txt\n" +
                    "#\tdeleted-by-us.txt\n",
                Files.readString(repo.resolve(".git/MERGE_MSG"))
            )
            kgOk(repo, 1700001100, "merge", "--abort")
        }
    }

    @Test
    fun binaryConflictKeepsOursWithoutMarkers() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                Files.write(directory.resolve("b.bin"), byteArrayOf('b'.code.toByte(), 0, '0'.code.toByte()))
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                Files.write(directory.resolve("b.bin"), byteArrayOf('b'.code.toByte(), 0, '1'.code.toByte()))
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                Files.write(directory.resolve("b.bin"), byteArrayOf('b'.code.toByte(), 0, '2'.code.toByte()))
                commitAll(directory, 1700000200, "main")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(
                reference,
                1700001000,
                "-c", "merge.conflictstyle=merge",
                "merge", "side"
            )
            assertEquals(1, actual.exitCode, actual.stderr)
            assertEquals(1, expected.exitCode, expected.stderr)
            assertTrue(
                actual.stdoutText().contains("warning: Cannot merge binary files: b.bin"),
                actual.stdoutText()
            )
            assertTrue(
                actual.stdoutText().contains("CONFLICT (content): Merge conflict in b.bin"),
                actual.stdoutText()
            )
            assertRepoStateEqual(repo, reference, compareHead = false)
            val bytes = Files.readAllBytes(repo.resolve("b.bin"))
            assertContentEquals(byteArrayOf('b'.code.toByte(), 0, '2'.code.toByte()), bytes)
            assertFalse(bytes.decodeToString().contains("<<<<<<<"))
            assertEquals(
                gitOk(reference, 0, "ls-files", "-u"),
                gitOk(repo, 0, "ls-files", "-u")
            )
            kgOk(repo, 1700001100, "merge", "--abort")
        }
    }

    @Test
    fun noFfFfOnlyAndUnrelatedHistoryPoliciesMatchTheDocumentedExitCodes() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "a.txt", "a\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "side.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
            }

            val actual = kg(repo, 1700001000, "merge", "--no-ff", "side")
            val expected = gitRun(reference, 1700001000, "merge", "--no-ff", "side")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertTrue(
                actual.stdoutText().contains("Merge made by the 'ort' strategy."),
                actual.stdoutText()
            )
            assertEquals(
                gitOk(reference, 1700001000, "log", "-1", "--format=%P").trim()
                    .split(' ').size,
                2
            )
            assertRepoStateEqual(repo, reference)
            assertFsckClean(repo)
        }

        withPair { repo, _ ->
            buildRepo(repo) { directory ->
                writeFile(directory, "f.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()
            val refused = kg(repo, 1700001000, "merge", "--ff-only", "side")
            assertEquals(128, refused.exitCode, refused.stderr)
            assertTrue(refused.stderr.contains("fast-forward"), refused.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())

            gitOk(repo, 1700001100, "checkout", "-q", "--orphan", "orphan")
            gitOk(repo, 1700001100, "rm", "-rfq", ".")
            writeFile(repo, "x.txt", "x\n")
            commitAll(repo, 1700001200, "orphan")
            gitOk(repo, 1700001300, "checkout", "-q", "main")
            val unrelated = kg(repo, 1700001400, "merge", "orphan")
            assertEquals(128, unrelated.exitCode, unrelated.stderr)
            assertTrue(
                unrelated.stderr.contains("refusing to merge unrelated histories"),
                unrelated.stderr
            )
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
        }
    }

    @Test
    fun mergeAbortRestoresThePreMergeRepositoryAndGitStatus() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", "a\nb\nc\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "a\nSIDE\nc\n")
                writeFile(directory, "side.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "a\nMAIN\nc\n")
                writeFile(directory, "main.txt", "main\n")
                commitAll(directory, 1700000200, "main")
                writeFile(directory, "untracked.txt", "keep\n")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()
            val indexBefore = gitOk(repo, 0, "ls-files", "-s")
            assertEquals(1, kg(repo, 1700001000, "merge", "side").exitCode)
            assertEquals(1, gitRun(reference, 1700001000, "merge", "side").exitCode)

            val actual = kg(repo, 1700001100, "merge", "--abort")
            val expected = gitRun(reference, 1700001100, "merge", "--abort")
            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals(indexBefore, gitOk(repo, 0, "ls-files", "-s"))
            assertRepoStateEqual(repo, reference)
            assertEquals("a\nMAIN\nc\n", Files.readString(repo.resolve("f.txt")))
            assertEquals("main\n", Files.readString(repo.resolve("main.txt")))
            assertEquals("keep\n", Files.readString(repo.resolve("untracked.txt")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_MSG")))
            assertEquals(
                "reset: moving to HEAD",
                gitOk(repo, 1700001100, "reflog", "-1", "--format=%gs").trim()
            )
        }
    }

    @Test
    fun commitRefusesUnmergedFilesAndStatusReportsTheInProgressMerge() {
        withTempDir { root ->
            val repo = root.resolve("repo")
            buildRepo(repo) { directory ->
                writeFile(directory, "f.txt", "a\nb\nc\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "a\nSIDE\nc\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "a\nMAIN\nc\n")
                commitAll(directory, 1700000200, "main")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()
            assertEquals(1, kg(repo, 1700001000, "merge", "side").exitCode)

            val refused = kg(repo, 1700001100, "commit")
            assertEquals(128, refused.exitCode, refused.stderr)
            assertTrue(refused.stderr.contains("unmerged files"), refused.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertTrue(Files.exists(repo.resolve(".git/MERGE_HEAD")))

            writeFile(repo, "f.txt", "a\nRESOLVED\nc\n")
            kgOk(repo, 1700001200, "add", "f.txt")
            val status = kgOk(repo, 1700001200, "status").stdoutText()
            assertTrue(
                status.contains("All conflicts fixed but you are still merging."),
                status
            )
            val committed = kgOk(repo, 1700001200, "commit")
            assertTrue(committed.stdoutText().contains("Merge branch 'side'"))
            assertEquals(
                2,
                gitOk(repo, 1700001200, "log", "-1", "--format=%P").trim()
                    .split(' ').size
            )
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
        }
    }

    @Test
    fun fileDirectoryConflictIsReportedWithoutCorruptingPaths() {
        withTempDir { root ->
            val repo = root.resolve("repo")
            buildRepo(repo) { directory ->
                writeFile(directory, "a", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                gitOk(directory, 1700000100, "rm", "-q", "a")
                writeFile(directory, "a/b", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "a", "main\n")
                commitAll(directory, 1700000200, "main")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()

            val failure = kg(repo, 1700001000, "merge", "side")

            assertEquals(128, failure.exitCode, failure.stderr)
            assertTrue(failure.stderr.contains("file/directory conflict"), failure.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals("main\n", Files.readString(repo.resolve("a")))
            assertFalse(Files.exists(repo.resolve("a/b")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertEquals("", gitOk(repo, 0, "status", "--porcelain"))
        }
    }

    @Test
    fun dirtyStateIsRefusedAndUntrackedFilesAreNeverLost() {
        withTempDir { root ->
            val repo = root.resolve("repo")
            buildRepo(repo) { directory ->
                writeFile(directory, "f.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "side\n")
                writeFile(directory, "new.txt", "new\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()
            writeFile(repo, "f.txt", "dirty\n")

            val dirty = kg(repo, 1700001000, "merge", "side")
            assertEquals(2, dirty.exitCode, dirty.stderr)
            assertTrue(dirty.stderr.contains("local changes"), dirty.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals("dirty\n", Files.readString(repo.resolve("f.txt")))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))

            writeFile(repo, "f.txt", "staged\n")
            kgOk(repo, 1700001100, "add", "f.txt")
            val staged = kg(repo, 1700001200, "merge", "side")
            assertEquals(2, staged.exitCode, staged.stderr)
            assertTrue(staged.stderr.contains("local changes"), staged.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())

            kgOk(repo, 1700001300, "reset", "--hard", "HEAD~1")
            writeFile(repo, "keep.txt", "keep\n")
            val clean = kg(repo, 1700001400, "merge", "side")
            assertEquals(0, clean.exitCode, clean.stderr)
            assertEquals("keep\n", Files.readString(repo.resolve("keep.txt")))
            assertEquals("side\n", Files.readString(repo.resolve("f.txt")))
        }

        withTempDir { root ->
            val repo = root.resolve("repo")
            buildRepo(repo) { directory ->
                writeFile(directory, "f.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "new.txt", "committed\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "main.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }
            writeFile(repo, "new.txt", "untracked\n")
            val collision = kg(repo, 1700001000, "merge", "side")
            assertEquals(128, collision.exitCode, collision.stderr)
            assertTrue(collision.stderr.contains("untracked"), collision.stderr)
            assertEquals("untracked\n", Files.readString(repo.resolve("new.txt")))
        }
    }

    @Test
    fun renameRenameRefusesInsteadOfCreatingASilentCleanMerge() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", numberedLines(20))
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                gitOk(directory, 1700000100, "mv", "f.txt", "side.txt")
                writeFile(directory, "side.txt", numberedLines(20, 10 to "SIDE"))
                commitAll(directory, 1700000100, "side rename")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                gitOk(directory, 1700000200, "mv", "f.txt", "main.txt")
                writeFile(directory, "main.txt", numberedLines(20, 10 to "MAIN"))
                commitAll(directory, 1700000200, "main rename")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()

            val actual = kg(repo, 1700001000, "merge", "side")

            assertEquals(128, actual.exitCode, actual.stderr)
            assertTrue(actual.stderr.contains("rename/rename"), actual.stderr)
            assertTrue(actual.stderr.contains("refuses"), actual.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals("", gitOk(repo, 0, "status", "--porcelain"))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertFalse(Files.exists(repo.resolve("side.txt")))
            assertTrue(Files.exists(repo.resolve("main.txt")))

            // Real Git reports the same shape as a rename/rename conflict; it
            // must never produce a clean merge containing both destinations.
            val expected = gitRun(reference, 1700001000, "merge", "side")
            assertEquals(1, expected.exitCode, expected.stderr)
            assertTrue(
                expected.stdoutText().contains("rename/rename"),
                expected.stdoutText()
            )
        }
    }

    @Test
    fun renamePlusModifyMergesAtTheDestinationLikeGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", numberedLines(20))
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                gitOk(directory, 1700000100, "mv", "f.txt", "side.txt")
                commitAll(directory, 1700000100, "side rename")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", numberedLines(20, 10 to "modified"))
                commitAll(directory, 1700000200, "main modify")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(reference, 1700001000, "merge", "side")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference)
            assertFalse(Files.exists(repo.resolve("f.txt")))
            assertTrue(Files.readString(repo.resolve("side.txt")).contains("modified"))
            assertEquals(
                gitOk(reference, 1700001000, "log", "-1", "--format=%B"),
                gitOk(repo, 1700001000, "log", "-1", "--format=%B")
            )
            assertFsckClean(repo)
        }
    }

    @Test
    fun similarityDetectedRenamePlusModifyMergesLikeGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", numberedLines(30))
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                gitOk(directory, 1700000100, "mv", "f.txt", "side.txt")
                writeFile(
                    directory,
                    "side.txt",
                    numberedLines(30, 15 to "SIDE-15", 16 to "SIDE-16")
                )
                commitAll(directory, 1700000100, "side rename and edit")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", numberedLines(30, 2 to "MAIN-2"))
                commitAll(directory, 1700000200, "main edit")
            }

            val actual = kg(repo, 1700001000, "merge", "side")
            val expected = gitRun(reference, 1700001000, "merge", "side")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference)
            val side = Files.readString(repo.resolve("side.txt"))
            assertTrue(side.contains("MAIN-2"), side)
            assertTrue(side.contains("SIDE-15"), side)
            assertTrue(side.contains("SIDE-16"), side)
        }
    }

    @Test
    fun renameDeleteIsRefusedWithoutLeavingMergeState() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", numberedLines(20))
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                gitOk(directory, 1700000100, "mv", "f.txt", "side.txt")
                commitAll(directory, 1700000100, "side rename")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                gitOk(directory, 1700000200, "rm", "-q", "f.txt")
                commitAll(directory, 1700000200, "main delete")
            }
            val headBefore = gitOk(repo, 0, "rev-parse", "HEAD").trim()

            val actual = kg(repo, 1700001000, "merge", "side")

            assertEquals(128, actual.exitCode, actual.stderr)
            assertTrue(actual.stderr.contains("rename/delete"), actual.stderr)
            assertEquals(headBefore, gitOk(repo, 0, "rev-parse", "HEAD").trim())
            assertEquals("", gitOk(repo, 0, "status", "--porcelain"))
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))

            val expected = gitRun(reference, 1700001000, "merge", "side")
            assertEquals(1, expected.exitCode, expected.stderr)
        }
    }

    @Test
    fun annotatedTagMergeIncludesTheTagMessageLikeGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(
                    directory,
                    1700000100,
                    "tag", "-a", "ann", "-m",
                    "Tag subject\n\nTag body line 1\nTag body line 2\n\n\n"
                )
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "main.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }

            val actual = kg(repo, 1700001000, "merge", "ann")
            val expected = gitRun(reference, 1700001000, "merge", "ann")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference)
            val message = gitOk(repo, 0, "log", "-1", "--format=%B")
            assertEquals(gitOk(reference, 0, "log", "-1", "--format=%B"), message)
            assertTrue(
                message.startsWith("Merge tag 'ann'\n\nTag subject\n\nTag body line 1\n"),
                message
            )
        }
    }

    @Test
    fun remoteTrackingBranchMergeUsesTheRemoteMessageLikeGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "side\n")
                val side = commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000100, "update-ref", "refs/remotes/origin/topic", side)
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "main.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }

            val actual = kg(repo, 1700001000, "merge", "origin/topic")
            val expected = gitRun(reference, 1700001000, "merge", "origin/topic")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference)
            assertEquals(
                "Merge remote-tracking branch 'origin/topic'",
                gitOk(repo, 0, "log", "-1", "--format=%s").trim()
            )
        }
    }

    @Test
    fun mergeAbortWithoutOrigHeadCleansTheMergeStateLikeGit() {
        withPair { repo, reference ->
            preparePair(repo, reference) { directory ->
                writeFile(directory, "f.txt", "base\n")
                commitAll(directory, 1700000000, "base")
                gitOk(directory, 1700000100, "checkout", "-q", "-b", "side")
                writeFile(directory, "f.txt", "side\n")
                commitAll(directory, 1700000100, "side")
                gitOk(directory, 1700000200, "checkout", "-q", "main")
                writeFile(directory, "f.txt", "main\n")
                commitAll(directory, 1700000200, "main")
            }
            assertEquals(1, kg(repo, 1700001000, "merge", "side").exitCode)
            assertEquals(1, gitRun(reference, 1700001000, "merge", "side").exitCode)
            Files.delete(repo.resolve(".git/ORIG_HEAD"))
            Files.delete(reference.resolve(".git/ORIG_HEAD"))

            val actual = kg(repo, 1700001100, "merge", "--abort")
            val expected = gitRun(reference, 1700001100, "merge", "--abort")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(0, expected.exitCode, expected.stderr)
            assertRepoStateEqual(repo, reference)
            assertFalse(Files.exists(repo.resolve(".git/MERGE_HEAD")))
            assertEquals(
                gitOk(repo, 0, "rev-parse", "HEAD").trim(),
                Files.readString(repo.resolve(".git/ORIG_HEAD")).trim()
            )
        }
    }

    private fun numberedLines(count: Int, vararg replacements: Pair<Int, String>): String {
        val replaced = replacements.toMap()
        return (1..count).joinToString("\n") { replaced[it] ?: it.toString() } + "\n"
    }

    private fun writeFile(directory: Path, name: String, contents: String): String {
        val path = directory.resolve(name)
        Files.createDirectories(path.parent)
        Files.writeString(path, contents)
        return contents
    }
}
