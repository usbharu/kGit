package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectType
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.repo.JvmRepository
import org.kgit.core.worktree.IgnoreRules
import org.kgit.core.worktree.StatusService
import org.kgit.core.worktree.WorkingTree
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Regression tests for the Stage 2 re-review findings: literal invocation
 * prefixes, raw index path bytes, home-relative `core.excludesFile`, and
 * escaped literal `rm` pathspecs.
 */
@MutationTest
class CliStage2RereviewInteropTest {
    private val metacharDirectories = listOf("[ab]", "a*b", "q?")
    private val siblingDirectories = listOf("a", "b", "ab", "qq")

    @Test
    fun pathspecPrefixIsLiteralForMetacharacterDirectories() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            initMetacharRepository(gitRepo)
            initMetacharRepository(kgitRepo)

            // Read-only comparisons: the invocation directory itself must never
            // be interpreted as a wildcard when selecting or displaying paths.
            for (directory in metacharDirectories) {
                val gitDirectory = gitRepo.resolve(directory)
                val kgitDirectory = kgitRepo.resolve(directory)
                for (arguments in listOf(
                    emptyArray(),
                    arrayOf("."),
                    arrayOf("file"),
                    arrayOf("*"),
                    arrayOf("*.txt")
                )) {
                    val expected = runGit(gitDirectory, "ls-files", *arguments)
                    val actual = runKg(kgitDirectory, "ls-files", *arguments)
                    val label = "ls-files from $directory ${arguments.joinToString(" ")}"
                    assertEquals(0, expected.exitCode, "$label: ${expected.stderr}")
                    assertEquals(0, actual.exitCode, "$label: ${actual.stderr}")
                    assertEquals(expected.stdoutText(), actual.stdoutText(), label)
                }
                assertEquals(
                    "file\n",
                    runKg(kgitDirectory, "ls-files").stdoutText(),
                    "only the file below '$directory' is visible"
                )
            }

            // `add` from a metacharacter directory must stage only that
            // directory, not sibling paths matched by an accidental pattern.
            val newFiles = metacharDirectories + siblingDirectories
            for (directory in newFiles) {
                Files.writeString(gitRepo.resolve(directory).resolve("new.txt"), "new\n")
                Files.writeString(kgitRepo.resolve(directory).resolve("new.txt"), "new\n")
            }
            for (directory in metacharDirectories) {
                val expected = runGit(gitRepo.resolve(directory), "add", "new.txt")
                val actual = runKg(kgitRepo.resolve(directory), "add", "new.txt")
                val label = "add from $directory"
                assertEquals(0, expected.exitCode, "$label: ${expected.stderr}")
                assertEquals(0, actual.exitCode, "$label: ${actual.stderr}")
                assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"), label)
                assertEquals(
                    git(gitRepo, "status", "--porcelain"),
                    git(kgitRepo, "status", "--porcelain"),
                    label
                )
            }
            assertEquals(
                listOf("[ab]/new.txt", "a*b/new.txt", "q?/new.txt"),
                git(kgitRepo, "ls-files").lineSequence()
                    .filter { it.endsWith("/new.txt") }
                    .sorted()
                    .toList(),
                "sibling directories must stay untracked"
            )

            // `rm` from a metacharacter directory must delete only that
            // directory's file; an unescaped prefix would also match `a/file`,
            // `ab/file` and `qq/file`.
            for (repo in listOf(gitRepo, kgitRepo)) {
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "add new")
            }
            for (directory in metacharDirectories) {
                val expected = runGit(gitRepo.resolve(directory), "rm", "file")
                val actual = runKg(kgitRepo.resolve(directory), "rm", "file")
                val label = "rm from $directory"
                assertEquals(0, expected.exitCode, "$label: ${expected.stderr}")
                assertEquals(0, actual.exitCode, "$label: ${actual.stderr}")
                assertEquals(expected.stdoutText(), actual.stdoutText(), label)
                assertEquals(expected.stderr, actual.stderr, label)
                assertEquals(git(gitRepo, "ls-files"), git(kgitRepo, "ls-files"), label)
            }
            for (sibling in siblingDirectories) {
                assertTrue(
                    Files.exists(kgitRepo.resolve(sibling).resolve("file")),
                    "sibling $sibling/file must not be deleted"
                )
                assertTrue(
                    "$sibling/file" in git(kgitRepo, "ls-files"),
                    "sibling $sibling/file must stay in the index"
                )
            }
        }
    }

    @Test
    fun lsFilesPreservesRawIndexPathBytes() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.createDirectories(repo.resolve("dir"))

            val repository = JvmRepository.open(repo)
            val objectId = repository.objectDatabase.insert(
                ObjectType.BLOB,
                "raw\n".encodeToByteArray()
            )
            val rootPath = "bad".encodeToByteArray() +
                byteArrayOf(0xFF.toByte()) + ".txt".encodeToByteArray()
            val subPath = "dir/bad".encodeToByteArray() +
                byteArrayOf(0xFE.toByte()) + ".txt".encodeToByteArray()
            repository.indexFile.update { current ->
                val builder = DirCacheBuilder(current.version, current.extensions)
                builder.addAll(current.entries)
                builder.add(DirCacheEntry(rootPath, objectId, FileMode.REGULAR_FILE, size = 4))
                builder.add(DirCacheEntry(subPath, objectId, FileMode.REGULAR_FILE, size = 4))
                builder.build()
            }

            // The fixture must really contain a non-UTF-8 byte.
            assertTrue(
                runGit(repo, "ls-files", "-z").stdout.contains(0xFF.toByte()),
                "crafted index path must contain a raw 0xff byte"
            )

            val argumentSets = listOf(
                arrayOf("ls-files", "-z"),
                arrayOf("ls-files"),
                arrayOf("ls-files", "-s"),
                arrayOf("ls-files", "-s", "-z")
            )
            for (arguments in argumentSets) {
                val expected = runGit(repo, *arguments)
                val actual = runKg(repo, *arguments)
                val label = "root ${arguments.joinToString(" ")}"
                assertEquals(0, expected.exitCode, "$label: ${expected.stderr}")
                assertEquals(0, actual.exitCode, "$label: ${actual.stderr}")
                assertContentEquals(expected.stdout, actual.stdout, label)
            }

            // Prefix trimming must also operate on raw bytes, including paths
            // below a valid UTF-8 invocation directory.
            val subdirectory = repo.resolve("dir")
            for (arguments in argumentSets) {
                val expected = runGit(subdirectory, *arguments)
                val actual = runKg(subdirectory, *arguments)
                val label = "dir ${arguments.joinToString(" ")}"
                assertEquals(0, expected.exitCode, "$label: ${expected.stderr}")
                assertEquals(0, actual.exitCode, "$label: ${actual.stderr}")
                assertContentEquals(expected.stdout, actual.stdout, label)
            }

            // core.quotePath=false leaves high bytes unquoted but still uses the
            // original bytes for display.
            git(repo, "config", "core.quotePath", "false")
            val expected = runGit(repo, "ls-files")
            val actual = runKg(repo, "ls-files")
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(0, actual.exitCode, actual.stderr)
            assertContentEquals(expected.stdout, actual.stdout)
        }
    }

    @Test
    fun coreExcludesFileExpandsHomeRelativePathWithGitPrecedence() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            val home = root.resolve("home")
            Files.createDirectories(home)
            initGitRepository(repo)

            // Global (lowest) ignores every *.log; info/exclude re-includes two
            // names; .gitignore re-ignores one of them (highest precedence).
            Files.writeString(home.resolve(".kgit-global-ignore"), "*.log\n")
            Files.writeString(
                repo.resolve(".git/info/exclude"),
                "!keep.log\n!again.log\n"
            )
            Files.writeString(repo.resolve(".gitignore"), "again.log\n")
            git(repo, "add", ".gitignore")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            git(repo, "config", "core.excludesFile", "~/.kgit-global-ignore")

            for (name in listOf("root.log", "keep.log", "again.log", "b.txt", "sub/deep.log")) {
                Files.createDirectories(repo.resolve(name).parent)
                Files.writeString(repo.resolve(name), "x\n")
            }

            val environment = mapOf("HOME" to home.toString())
            val expected = runGit(
                repo,
                "ls-files", "-o", "--exclude-standard",
                environment = environment
            )
            assertEquals(0, expected.exitCode, expected.stderr)
            assertEquals(
                listOf("b.txt", "keep.log"),
                expected.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList()
            )

            val repository = JvmRepository.open(repo)
            // Inject the temp home instead of relying on the real user home.
            repository.homeDirectory = home.toString()
            val rules = IgnoreRules(
                repository.gitDir,
                repository.workTree!!,
                repository.config,
                repository.externalFileReader,
                repository.homeDirectory
            )
            val tracked = repository.indexFile.read().entries.map { it.path }.toSet()
            val actual = WorkingTree(repository.workTree!!, rules)
                .walk(pathspecs = listOf("."), includeIgnored = false)
                .map { it.path }
                .filter { it !in tracked }
                .sorted()
            assertEquals(
                expected.stdoutText().lineSequence().filter { it.isNotEmpty() }.sorted().toList(),
                actual
            )

            val status = StatusService(repository).compute().entries.map { it.path }
            assertEquals(listOf("b.txt", "keep.log"), status)
        }
    }

    @Test
    fun rmAcceptsEscapedLiteralFilenames() {
        requireGit()
        assumePosix()
        withTempDir { root ->
            val gitRepo = root.resolve("git-repo")
            val kgitRepo = root.resolve("kgit-repo")
            val directNames = listOf("a*b", "q?.txt", "br[x].txt")
            // A POSIX file name may contain a literal backslash. The
            // index-side pathspec handling is compared with git via
            // `rm --cached` below; working-tree handling is covered by the
            // dedicated backslash regression test.
            val backslashName = "back\\slash.txt"
            for (repo in listOf(gitRepo, kgitRepo)) {
                initGitRepository(repo)
                for (name in directNames + backslashName) {
                    Files.writeString(repo.resolve(name), "content\n")
                }
                git(repo, "add", ".")
                git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
            }

            val specs = listOf(
                "a\\*b",
                "q\\?.txt",
                "br\\[x\\].txt"
            )
            for (spec in specs) {
                val expected = runGit(gitRepo, "rm", spec)
                val actual = runKg(kgitRepo, "rm", spec)
                val label = "rm $spec"
                assertEquals(expected.exitCode, actual.exitCode, label)
                assertEquals(expected.stdoutText(), actual.stdoutText(), label)
                assertEquals(expected.stderr, actual.stderr, label)
                assertEquals(
                    git(gitRepo, "ls-files", "-s"),
                    git(kgitRepo, "ls-files", "-s"),
                    label
                )
            }

            for (name in directNames) {
                assertFalse(
                    Files.exists(kgitRepo.resolve(name)),
                    "escaped literal '$name' must be removed without -r"
                )
                assertFalse(name in git(kgitRepo, "ls-files"), name)
            }

            val escapedBackslash = "back\\\\slash.txt"
            val expected = runGit(gitRepo, "rm", "--cached", escapedBackslash)
            val actual = runKg(kgitRepo, "rm", "--cached", escapedBackslash)
            assertEquals(expected.exitCode, actual.exitCode)
            assertEquals(expected.stdoutText(), actual.stdoutText())
            assertEquals(expected.stderr, actual.stderr)
            assertEquals(git(gitRepo, "ls-files", "-s"), git(kgitRepo, "ls-files", "-s"))
            assertTrue(Files.exists(gitRepo.resolve(backslashName)))
            assertTrue(Files.exists(kgitRepo.resolve(backslashName)))
        }
    }

    private fun initMetacharRepository(repo: Path) {
        initGitRepository(repo)
        for (directory in metacharDirectories + siblingDirectories) {
            Files.createDirectories(repo.resolve(directory))
            Files.writeString(repo.resolve(directory).resolve("file"), "$directory\n")
        }
        git(repo, "add", ".")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "baseline")
    }

    private fun assumePosix() {
        assumeTrue(
            !System.getProperty("os.name").lowercase().contains("win"),
            "POSIX path names are required"
        )
    }
}
