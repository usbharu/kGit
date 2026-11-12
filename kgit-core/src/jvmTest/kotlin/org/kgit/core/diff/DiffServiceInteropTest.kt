package org.kgit.core.diff

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.repo.JvmRepository
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.StatusService
import org.kgit.core.worktree.UntrackedFilesMode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Compares diff output and worktree flags with the real Git CLI. */
class DiffServiceInteropTest {
    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String)

    @Test
    fun commitToWorktreeMatchesGitForConflictShapes() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            write(root, "f.txt", "a\nb\nc\n")
            write(root, "del.txt", "del\n")
            write(root, "md.txt", "base\n")
            write(root, "dm.txt", "base\n")
            commitAll(root, "base")

            git(root, "checkout", "-q", "-b", "side")
            write(root, "f.txt", "a\nTHEIRS\nc\n")
            Files.delete(root.resolve("del.txt"))
            write(root, "md.txt", "theirs-md\n")
            Files.delete(root.resolve("dm.txt"))
            write(root, "aa.txt", "theirs-add\n")
            commitAll(root, "side")

            git(root, "checkout", "-q", "main")
            write(root, "f.txt", "a\nOURS\nc\n")
            write(root, "del.txt", "ours-del\n")
            Files.delete(root.resolve("md.txt"))
            write(root, "dm.txt", "ours-dm\n")
            write(root, "aa.txt", "ours-add\n")
            commitAll(root, "main")

            assertEquals(1, runGit(root, "merge", "side").exitCode)

            val repository = JvmRepository.open(root)
            val head = requireNotNull(repository.headCommitId())
            val entries = DiffService(repository).commitToWorktree(head)
            assertEquals(listOf("aa.txt", "f.txt", "md.txt"), entries.map { it.path })
            assertTrue(entries.none { it.status == DiffStatus.DELETED }, entries.toString())

            val expected = runGit(root, "diff", "HEAD", "--no-color").stdout
            val actual = UnifiedDiffFormatter().format(entries)
            assertContentEquals(expected, actual, actual.decodeToString())
        }
    }

    @Test
    fun submoduleDiffsMatchGitAndAreNeverBinary() {
        requireGit()
        withTempDirectory { root ->
            val source = root.resolve("source")
            initRepository(source)
            write(source, "a.txt", "one\n")
            commitAll(source, "one")
            write(source, "a.txt", "two\n")
            commitAll(source, "two")
            val newer = gitText(source, "rev-parse", "HEAD").trim()
            val older = gitText(source, "rev-parse", "HEAD~1").trim()

            val repo = root.resolve("repo")
            initRepository(repo)
            write(repo, "x.txt", "x\n")
            commitAll(repo, "initial")
            git(
                repo,
                "-c", "protocol.file.allow=always",
                "submodule", "add", "-q", source.toString(), "sub"
            )
            commitAll(repo, "add submodule")
            assertEquals(newer, gitText(repo.resolve("sub"), "rev-parse", "HEAD").trim())

            val repository = JvmRepository.open(repo)
            val service = DiffService(repository)
            assertEquals(emptyList(), service.indexToWorktree())

            git(repo.resolve("sub"), "checkout", "-q", older)
            val expectedWorktree = runGit(repo, "diff", "--no-color").stdout
            val actualEntries = service.indexToWorktree()
            val actualWorktree = UnifiedDiffFormatter().format(actualEntries)
            assertContentEquals(expectedWorktree, actualWorktree, actualWorktree.decodeToString())
            assertTrue(actualEntries.none { it.binary })
            assertTrue(
                "-Subproject commit $newer" in actualWorktree.decodeToString(),
                actualWorktree.decodeToString()
            )
            assertTrue(
                "+Subproject commit $older" in actualWorktree.decodeToString(),
                actualWorktree.decodeToString()
            )

            val expectedStat = runGit(repo, "diff", "--stat", "--no-color").stdout
            val actualStat = UnifiedDiffFormatter(UnifiedDiffOptions(stat = true))
                .format(actualEntries)
            assertContentEquals(expectedStat, actualStat, actualStat.decodeToString())

            val expectedHead = runGit(repo, "diff", "HEAD", "--no-color").stdout
            val actualHead = UnifiedDiffFormatter().format(
                service.commitToWorktree(requireNotNull(repository.headCommitId()))
            )
            assertContentEquals(expectedHead, actualHead, actualHead.decodeToString())

            deleteRecursively(repo.resolve("sub"))
            val expectedDeleted = runGit(repo, "diff", "--no-color").stdout
            val deletedEntries = service.indexToWorktree()
            val actualDeleted = UnifiedDiffFormatter().format(deletedEntries)
            assertContentEquals(expectedDeleted, actualDeleted, actualDeleted.decodeToString())
            assertEquals(DiffStatus.DELETED, deletedEntries.single().status)
            assertTrue("Binary files" !in actualDeleted.decodeToString(), actualDeleted.decodeToString())
        }
    }

    @Test
    fun skipWorktreeAndAssumeUnchangedMatchGitStatusAndDiff() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            write(root, "skip.txt", "one\n")
            write(root, "assume.txt", "one\n")
            write(root, "normal.txt", "one\n")
            commitAll(root, "base")
            git(root, "update-index", "--skip-worktree", "skip.txt")
            git(root, "update-index", "--assume-unchanged", "assume.txt")
            write(root, "skip.txt", "changed\n")
            write(root, "assume.txt", "changed\n")
            write(root, "normal.txt", "changed\n")

            val expectedStatus = runGit(root, "status", "--porcelain").stdout.decodeToString()
            assertEquals(" M normal.txt\n", expectedStatus)

            val repository = JvmRepository.open(root)
            val status = StatusService(repository).compute(UntrackedFilesMode.NO)
            assertEquals(listOf("normal.txt"), status.changed.map { it.path })
            assertEquals(
                listOf("normal.txt"),
                DiffService(repository).indexToWorktree().map { it.path }
            )
            assertEquals(
                listOf("normal.txt"),
                DiffService(repository)
                    .commitToWorktree(requireNotNull(repository.headCommitId()))
                    .map { it.path }
            )

            IndexOperations(repository).add(emptyList(), updateOnly = true)
            val index = repository.indexFile.read()
            assertTrue(index.getEntry("skip.txt")!!.skipWorktree)
            assertTrue(index.getEntry("assume.txt")!!.assumeValid)
            assertEquals(
                "one\n",
                repository.objectDatabase.readRaw(index.getEntry("skip.txt")!!.objectId)
                    .data.decodeToString()
            )
        }
    }

    @Test
    fun statTruncatesLongPathsAndScalesBarsLikeGit() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            write(
                root,
                "a/very/long/directory/name/that/goes/on/abcdefghijklmnopqrstuvwxyz.txt",
                "one\n"
            )
            write(root, "another.txt", "one\n")
            write(root, "short.txt", "one\n")
            Files.write(
                root.resolve("binary.dat"),
                byteArrayOf('b'.code.toByte(), 0, 'x'.code.toByte())
            )
            commitAll(root, "base")

            write(
                root,
                "a/very/long/directory/name/that/goes/on/abcdefghijklmnopqrstuvwxyz.txt",
                (1..7).joinToString("\n") + "\n"
            )
            write(root, "another.txt", "one\ntwo\n")
            write(root, "short.txt", (1..500).joinToString("\n") + "\n")
            Files.write(
                root.resolve("binary.dat"),
                byteArrayOf('b'.code.toByte(), 0, 'y'.code.toByte())
            )
            git(root, "add", "-A")

            val expected = runGit(root, "diff", "--cached", "--stat", "--no-color").stdout
            val repository = JvmRepository.open(root)
            val actual = UnifiedDiffFormatter(UnifiedDiffOptions(stat = true))
                .format(DiffService(repository).headToIndex())

            assertContentEquals(expected, actual, actual.decodeToString())
            val text = actual.decodeToString()
            // The long path must be truncated rather than dropping every graph.
            assertTrue(".../that/goes/on/abcdefghijklmnopqrstuvwxyz.txt" in text, text)
            // both sides of another.txt's change stay visible after scaling
            assertTrue(" +-\n" in text, text)
        }
    }

    @Test
    fun statUnmergedRowsAndFileCountsMatchGit() {
        requireGit()
        withTempDirectory { root ->
            initRepository(root)
            write(root, "only.txt", "base\n")
            write(root, "third.txt", "base\n")
            commitAll(root, "base")
            git(root, "checkout", "-q", "-b", "side")
            write(root, "only.txt", "side\n")
            commitAll(root, "side")
            git(root, "checkout", "-q", "main")
            write(root, "only.txt", "main\n")
            commitAll(root, "main")
            assertEquals(1, runGit(root, "merge", "side").exitCode)

            val repository = JvmRepository.open(root)
            val formatter = UnifiedDiffFormatter(UnifiedDiffOptions(stat = true))
            val onlyUnmerged = formatter.format(DiffService(repository).headToIndex())
            assertContentEquals(
                runGit(root, "diff", "--cached", "--stat", "--no-color").stdout,
                onlyUnmerged,
                onlyUnmerged.decodeToString()
            )
            assertTrue("0 files changed" in onlyUnmerged.decodeToString())
            val unmergedWorktree = formatter.format(DiffService(repository).indexToWorktree())
            assertContentEquals(
                runGit(root, "diff", "--stat", "--no-color").stdout,
                unmergedWorktree,
                unmergedWorktree.decodeToString()
            )

            write(root, "third.txt", "changed\n")
            git(root, "add", "third.txt")
            val mixed = formatter.format(DiffService(repository).headToIndex())
            assertContentEquals(
                runGit(root, "diff", "--cached", "--stat", "--no-color").stdout,
                mixed,
                mixed.decodeToString()
            )
            assertTrue("| Unmerged" in mixed.decodeToString(), mixed.decodeToString())
            assertTrue("1 file changed" in mixed.decodeToString(), mixed.decodeToString())
            val mixedWorktree = formatter.format(DiffService(repository).indexToWorktree())
            assertContentEquals(
                runGit(root, "diff", "--stat", "--no-color").stdout,
                mixedWorktree,
                mixedWorktree.decodeToString()
            )
        }
    }

    private fun initRepository(directory: Path) {
        Files.createDirectories(directory)
        git(directory, "init", "-q", "-b", "main")
        git(directory, "config", "user.name", "Alice")
        git(directory, "config", "user.email", "alice@example.com")
    }

    private fun write(directory: Path, name: String, text: String) {
        val file = directory.resolve(name)
        file.parent?.let { Files.createDirectories(it) }
        Files.writeString(file, text)
    }

    private fun commitAll(directory: Path, message: String) {
        git(directory, "add", "-A")
        git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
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

    private fun git(directory: Path, vararg args: String) {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
    }

    private fun gitText(directory: Path, vararg args: String): String =
        runGit(directory, *args).stdout.decodeToString()

    private fun runGit(directory: Path, vararg args: String): GitResult {
        val builder = ProcessBuilder(listOf("git") + args)
        builder.directory(directory.toFile())
        builder.environment().apply {
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", emptyGlobalConfig.toString())
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
            remove("GIT_DIR")
            remove("GIT_WORK_TREE")
            remove("GIT_INDEX_FILE")
            remove("GIT_OBJECT_DIRECTORY")
            remove("GIT_ALTERNATE_OBJECT_DIRECTORIES")
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        return GitResult(process.waitFor(), stdout, stderr)
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-diff-interop-")
        try {
            return block(directory)
        } finally {
            deleteRecursively(directory)
        }
    }

    private fun deleteRecursively(directory: Path) {
        if (!Files.exists(directory)) return
        Files.walk(directory).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    private companion object {
        val emptyGlobalConfig: Path =
            Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
                Files.writeString(it, "")
                it.toFile().deleteOnExit()
            }
    }
}
