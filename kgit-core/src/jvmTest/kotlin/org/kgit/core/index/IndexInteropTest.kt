package org.kgit.core.index

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.fs.NioFileStore
import org.kgit.core.repo.JvmRepository
import org.kgit.core.worktree.IndexOperations
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Cross-implementation tests for the index binary format. These are skipped when
 * the real `git` executable is unavailable.
 */
class IndexInteropTest {
    @Test
    fun readsGitVersionThreeIndexAndPreservesSkipWorktree() {
        requireGit()
        withTempDir { directory ->
            git(directory, "init", "-q", "-b", "main")
            git(directory, "config", "user.name", "Alice")
            git(directory, "config", "user.email", "alice@example.com")
            Files.writeString(directory.resolve("a.txt"), "a\n")
            git(directory, "add", "a.txt")
            git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            git(directory, "update-index", "--index-version", "3")
            git(directory, "update-index", "--skip-worktree", "a.txt")

            val repository = JvmRepository.open(directory)
            val before = repository.indexFile.read()
            assertEquals(3, before.version)
            assertTrue(before.getEntry("a.txt")!!.skipWorktree)
            assertFalse(before.getEntry("a.txt")!!.intentToAdd)

            Files.writeString(directory.resolve("b.txt"), "b\n")
            assertEquals(1, IndexOperations(repository).add(listOf("b.txt")))

            val after = repository.indexFile.read()
            assertEquals(3, after.version)
            assertTrue(after.getEntry("a.txt")!!.skipWorktree)
            assertTrue(after.getEntry("b.txt") != null)

            // Read again before any git command can rewrite the index with
            // refreshed stat data or optional extensions.
            val reread = DirCache.read(NioFileStore(directory.resolve(".git")), "index")
            assertEquals(after, reread)

            assertEquals(
                listOf(
                    "100644 78981922613b2afb6025042ff6bd878ac1994e85 0\ta.txt",
                    "100644 61780798228d17af2d34fce4cfbdf35556832472 0\tb.txt"
                ),
                git(directory, "ls-files", "-s").lineSequence().filter { it.isNotEmpty() }.toList()
            )
            val listed = git(directory, "ls-files", "-t")
            assertTrue(listed.contains("S a.txt"), listed)
            assertEquals(
                listOf("A  b.txt"),
                git(directory, "status", "--porcelain").lineSequence()
                    .filter { it.isNotEmpty() }.toList()
            )
        }
    }

    @Test
    fun readsGitVersionFourIndexAndWritesGitReadableIndex() {
        requireGit()
        withTempDir { directory ->
            git(directory, "init", "-q", "-b", "main")
            git(directory, "config", "user.name", "Alice")
            git(directory, "config", "user.email", "alice@example.com")
            Files.createDirectories(directory.resolve("dir/sub"))
            Files.writeString(directory.resolve("dir/one.txt"), "one\n")
            Files.writeString(directory.resolve("dir/sub/three.txt"), "three\n")
            Files.writeString(directory.resolve("dir/two.txt"), "two\n")
            git(directory, "add", "-A")
            git(directory, "update-index", "--index-version", "4")
            git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            val repository = JvmRepository.open(directory)
            val before = repository.indexFile.read()
            assertEquals(4, before.version)
            assertEquals(
                listOf("dir/one.txt", "dir/sub/three.txt", "dir/two.txt"),
                before.entries.map { it.path }
            )

            Files.writeString(directory.resolve("dir/sub/four.txt"), "four\n")
            assertEquals(1, IndexOperations(repository).add(listOf("dir/sub/four.txt")))

            val after = repository.indexFile.read()
            assertEquals(4, after.version)
            assertTrue(after.getEntry("dir/sub/four.txt") != null)
            assertEquals(
                after,
                DirCache.read(NioFileStore(directory.resolve(".git")), "index")
            )
            assertEquals(
                listOf(
                    "100644 5626abf0f72e58d7a153368ba57db4c673c0e171 0\tdir/one.txt",
                    "100644 8510665149157c2bc901848c3e0b746954e9cbd9 0\tdir/sub/four.txt",
                    "100644 2bdf67abb163a4ffb2d7f3f0880c9fe5068ce782 0\tdir/sub/three.txt",
                    "100644 f719efd430d52bcfc8566a43b2eb655688d38871 0\tdir/two.txt"
                ),
                git(directory, "ls-files", "-s").lineSequence().filter { it.isNotEmpty() }.toList()
            )
            assertEquals(
                listOf("A  dir/sub/four.txt"),
                git(directory, "status", "--porcelain").lineSequence()
                    .filter { it.isNotEmpty() }.toList()
            )
        }
    }

    @Test
    fun versionFourVarintPrefixStripsWithLongPathsRoundTripWithGit() {
        requireGit()
        withTempDir { directory ->
            git(directory, "init", "-q", "-b", "main")
            git(directory, "config", "user.name", "Alice")
            git(directory, "config", "user.email", "alice@example.com")
            val longName = "a".repeat(200)
            Files.writeString(directory.resolve(longName), "long\n")
            Files.writeString(directory.resolve("z.txt"), "z\n")
            git(directory, "add", "-A")
            git(directory, "update-index", "--index-version", "4")
            git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")

            val repository = JvmRepository.open(directory)
            val before = repository.indexFile.read()
            assertEquals(4, before.version)
            assertEquals(listOf(longName, "z.txt"), before.entries.map { it.path })

            // Git encodes a 200-byte prefix strip as `80 48`, not LEB128.
            val raw = Files.readAllBytes(directory.resolve(".git/index"))
            val stripOffset = 12 + (62 + 1 + longName.length + 1) + 62
            assertEquals(
                listOf(0x80, 0x48),
                raw.copyOfRange(stripOffset, stripOffset + 2).map { it.toInt() and 0xFF }
            )

            Files.writeString(directory.resolve("m.txt"), "m\n")
            assertEquals(1, IndexOperations(repository).add(listOf("m.txt")))
            val after = repository.indexFile.read()
            assertEquals(4, after.version)
            assertEquals(listOf(longName, "m.txt", "z.txt"), after.entries.map { it.path })
            assertEquals(after, DirCache.read(NioFileStore(directory.resolve(".git")), "index"))

            val listed = git(directory, "ls-files", "--stage").lineSequence()
                .filter { it.isNotEmpty() }
                .toList()
            assertEquals(3, listed.size, listed.toString())
            assertTrue(listed.any { it.endsWith("\t$longName") }, listed.toString())
            assertTrue(listed.any { it.endsWith("\tm.txt") }, listed.toString())
            assertTrue(listed.any { it.endsWith("\tz.txt") }, listed.toString())
            assertEquals(
                listOf("A  m.txt"),
                git(directory, "status", "--porcelain").lineSequence()
                    .filter { it.isNotEmpty() }
                    .toList()
            )
        }
    }

    @Test
    fun readsGitIndexWithChecksumAndDropsStaleCacheTreeOnWrite() {
        requireGit()
        withTempDir { directory ->
            git(directory, "init", "-q", "-b", "main")
            git(directory, "config", "user.name", "Alice")
            git(directory, "config", "user.email", "alice@example.com")
            Files.createDirectories(directory.resolve("dir"))
            Files.writeString(directory.resolve("dir/a.txt"), "a\n")
            git(directory, "add", ".")
            git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            // write-tree records the cache-tree extension in the index.
            git(directory, "write-tree")

            val store = NioFileStore(directory.resolve(".git"))
            val cache = DirCache.read(store, "index")
            assertEquals(1, cache.entries.size)
            assertTrue(cache.extensions.any { it.signature == "TREE" })

            val repository = JvmRepository.open(directory)
            Files.writeString(directory.resolve("new.txt"), "new\n")
            assertEquals(1, IndexOperations(repository).add(listOf("new.txt")))
            assertEquals(0, runGit(directory, "fsck", "--strict", "--no-dangling").exitCode)
            assertTrue(
                "new.txt" in git(directory, "ls-files")
            )
        }
    }

    @Test
    fun addPreservesGitlinksAndRmRemovesTheirDirectoryLikeGit() {
        requireGit()
        withTempDir { directory ->
            git(directory, "init", "-q", "-b", "main")
            git(directory, "config", "user.name", "Alice")
            git(directory, "config", "user.email", "alice@example.com")
            Files.writeString(directory.resolve("a.txt"), "a\n")
            git(directory, "add", "a.txt")
            git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base")
            val gitlinkId = git(directory, "rev-parse", "HEAD").trim()
            Files.createDirectories(directory.resolve("sub"))
            Files.writeString(directory.resolve("sub/inner.txt"), "inner\n")
            git(
                directory,
                "update-index",
                "--add",
                "--cacheinfo",
                "160000,$gitlinkId,sub"
            )
            git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "gitlink")

            val repository = JvmRepository.open(directory)
            IndexOperations(repository).add(emptyList(), updateOnly = true)
            IndexOperations(repository).add(listOf("."), all = true)
            assertEquals(
                listOf(
                    "100644 78981922613b2afb6025042ff6bd878ac1994e85 0\ta.txt",
                    "160000 $gitlinkId 0\tsub"
                ),
                git(directory, "ls-files", "-s").lineSequence()
                    .filter { it.isNotEmpty() }
                    .toList()
            )
            assertFalse(git(directory, "ls-files").contains("sub/inner.txt"))

            assertEquals(1, IndexOperations(repository).remove(listOf("sub")))
            assertFalse(Files.exists(directory.resolve("sub")))
            assertEquals(
                listOf("D  sub"),
                git(directory, "status", "--porcelain").lineSequence()
                    .filter { it.isNotEmpty() }
                    .toList()
            )
        }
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

    private fun git(directory: Path, vararg args: String): String {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
        return result.stdout.decodeToString()
    }

    private data class GitResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String
    )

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
        }
        val process = builder.start()
        process.outputStream.close()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        val exitCode = process.waitFor()
        return GitResult(exitCode, stdout, stderr)
    }

    private fun <T> withTempDir(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-index-interop-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private companion object {
        val emptyGlobalConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
            Files.writeString(it, "")
            it.toFile().deleteOnExit()
        }
    }
}
