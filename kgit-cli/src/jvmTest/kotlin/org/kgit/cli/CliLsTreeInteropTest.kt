package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Byte-for-byte interoperability coverage for `kgit ls-tree`.
 *
 * The tests build ordinary Git repositories (including tags, a submodule-like
 * gitlink tree, and trees with non-UTF-8 names) and compare kGit's stdout and
 * exit code with the installed Git. Path filtering, traversal order, quoting,
 * long output and subdirectory-relative displays are all checked this way.
 */
@MutationTest
class CliLsTreeInteropTest {
    private fun prepareRepository(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("a.txt"), "hello\n")
        Files.writeString(repo.resolve("b file.txt"), "one\n")
        Files.createDirectories(repo.resolve("dir"))
        Files.writeString(repo.resolve("dir/b.txt"), "x")
        Files.createDirectories(repo.resolve("sub/deep"))
        Files.writeString(repo.resolve("sub/c.txt"), "yy")
        Files.writeString(repo.resolve("sub/deep/d.txt"), "zzz")
        Files.createDirectories(repo.resolve("nest/a/b/c"))
        Files.writeString(repo.resolve("nest/a/f1.txt"), "n1")
        Files.writeString(repo.resolve("nest/a/b/f2.txt"), "n2")
        Files.writeString(repo.resolve("nest/a/b/c/f3.txt"), "n3")
        Files.writeString(repo.resolve("run.sh"), "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(
            repo.resolve("run.sh"),
            PosixFilePermissions.fromString("rwxr-xr-x")
        )
        Files.createSymbolicLink(repo.resolve("link"), Path.of("a.txt"))
        git(repo, "add", "-A")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
    }

    private fun assertSameOutput(repo: Path, vararg args: String) {
        val expected = runGit(repo, "ls-tree", *args)
        val actual = runKg(repo, "ls-tree", *args)
        val context = args.joinToString(" ")
        assertEquals(expected.exitCode, actual.exitCode, context)
        assertContentEquals(expected.stdout, actual.stdout, context)
    }

    private fun assertSameOutputAt(directory: Path, vararg args: String) {
        val expected = runGit(directory, "ls-tree", *args)
        val actual = runKg(directory, "ls-tree", *args)
        val context = "${directory.fileName}: ${args.joinToString(" ")}"
        assertEquals(expected.exitCode, actual.exitCode, context)
        assertContentEquals(expected.stdout, actual.stdout, context)
    }

    @Test
    fun basicListingRecursionAndTreeFiltersMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareRepository(repo)
            for (args in listOf(
                arrayOf("HEAD"),
                arrayOf("-r", "HEAD"),
                arrayOf("-t", "HEAD"),
                arrayOf("-r", "-t", "HEAD"),
                arrayOf("-d", "HEAD"),
                arrayOf("-r", "-d", "HEAD"),
                arrayOf("-d", "-t", "HEAD"),
                arrayOf("-r", "-d", "-t", "HEAD"),
                arrayOf("-rt", "HEAD"),
                arrayOf("HEAD", "-r"),
                arrayOf("HEAD", "dir"),
                arrayOf("HEAD", "dir/"),
                arrayOf("-r", "HEAD", "dir"),
                arrayOf("-r", "-t", "HEAD", "sub/deep"),
                arrayOf("-r", "-d", "HEAD", "sub/deep/d.txt"),
                arrayOf("-t", "HEAD", "dir/b.txt"),
                arrayOf("HEAD", "missing"),
                arrayOf("HEAD", "missing/"),
                arrayOf("HEAD", "a.txt", "dir"),
                arrayOf("HEAD", "dir", "a.txt"),
                arrayOf("HEAD", "dir", "dir"),
                arrayOf("HEAD", ".", "sub/deep/d.txt"),
                arrayOf("HEAD", "sub/", "sub/deep"),
                arrayOf("HEAD", "sub/", "sub/deep/"),
                arrayOf("HEAD", "sub", "sub/deep/d.txt"),
                arrayOf("-t", "HEAD", "dir/nope")
            )) {
                assertSameOutput(repo, *args)
            }
        }
    }

    @Test
    fun longNamesObjectsAndAbbreviationsMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareRepository(repo)
            for (args in listOf(
                arrayOf("-l", "HEAD"),
                arrayOf("--long", "-r", "-t", "HEAD"),
                arrayOf("-l", "-r", "-d", "HEAD"),
                arrayOf("--name-only", "HEAD"),
                arrayOf("--name-only", "-r", "HEAD"),
                arrayOf("--name-status", "-r", "-t", "HEAD"),
                arrayOf("--object-only", "HEAD"),
                arrayOf("--object-only", "--abbrev=6", "-r", "HEAD"),
                arrayOf("--abbrev", "HEAD"),
                arrayOf("--abbrev=4", "HEAD"),
                arrayOf("--abbrev=12", "-l", "HEAD"),
                arrayOf("--abbrev=0", "HEAD"),
                arrayOf("--no-abbrev", "--abbrev", "HEAD"),
                arrayOf("--abbrev", "--no-abbrev", "-r", "HEAD")
            )) {
                assertSameOutput(repo, *args)
            }

            // core.abbrev supplies the length for a bare --abbrev.
            git(repo, "config", "core.abbrev", "5")
            assertSameOutput(repo, "--abbrev", "HEAD")
            git(repo, "config", "--unset", "core.abbrev")
        }
    }

    @Test
    fun nulTerminationAndCustomFormatsMatchGitByteForByte() {
        requireGit()
        withTempDir { repo ->
            prepareRepository(repo)
            git(repo, "config", "core.quotePath", "true")
            for (args in listOf(
                arrayOf("-z", "HEAD"),
                arrayOf("-z", "-r", "-t", "HEAD"),
                arrayOf("-z", "-l", "-r", "HEAD"),
                arrayOf("-z", "--name-only", "HEAD"),
                arrayOf("-z", "--object-only", "--abbrev=7", "HEAD"),
                arrayOf("-z", "--format=%(path)", "HEAD"),
                arrayOf("-z", "--format=%(objectname) %(path)", "HEAD"),
                arrayOf(
                    "--format=%(objectmode) %(objecttype) %(objectname) %(path)",
                    "HEAD"
                ),
                arrayOf("--format=%(objectname) %(path)", "--abbrev=8", "HEAD"),
                arrayOf("--format=%(objectsize) %(path)", "HEAD"),
                arrayOf("--format=%(objectsize:padded) %(path)", "-r", "HEAD"),
                arrayOf("--format=%x09%(path)%x0a", "-r", "-t", "HEAD"),
                arrayOf("--format=%(path)%x00%(objectname)", "-z", "HEAD"),
                arrayOf("--format=%% %(objectname) %(path) \u00E9", "HEAD"),
                arrayOf("--format", "%(objectname)", "HEAD")
            )) {
                assertSameOutput(repo, *args)
            }
        }
    }

    @Test
    fun subdirectoryPathsAndFullNameMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareRepository(repo)
            val sub = repo.resolve("sub")
            for (args in listOf(
                arrayOf("HEAD"),
                arrayOf("-r", "HEAD"),
                arrayOf("-t", "HEAD"),
                arrayOf("-r", "-t", "HEAD"),
                arrayOf("-d", "-t", "HEAD"),
                arrayOf("-r", "-d", "HEAD"),
                arrayOf("HEAD", "."),
                arrayOf("HEAD", ".."),
                arrayOf("HEAD", "../a.txt"),
                arrayOf("HEAD", "../dir"),
                arrayOf("HEAD", "deep"),
                arrayOf("HEAD", "deep/"),
                arrayOf("-r", "HEAD", "deep"),
                arrayOf("HEAD", ":/dir/b.txt"),
                arrayOf("--full-name", "HEAD"),
                arrayOf("--full-name", "-t", "HEAD"),
                arrayOf("--full-tree", "HEAD"),
                arrayOf("--full-tree", "-r", "-t", "HEAD"),
                arrayOf("--full-tree", "--no-full-tree", "HEAD"),
                arrayOf("--full-name", "--full-tree", "--no-full-tree", "HEAD"),
                arrayOf("--full-tree", "HEAD", "dir"),
                arrayOf("--full-tree", "HEAD", "dir/b.txt"),
                arrayOf("--full-name", "HEAD", "../dir/b.txt")
            )) {
                assertSameOutputAt(sub, *args)
            }

            // Deeper than one level: ancestor trees are displayed as ../, ../../
            // and so on, and must include Git's trailing slash.
            val nested = repo.resolve("nest/a/b/c")
            for (args in listOf(
                arrayOf("-t", "HEAD"),
                arrayOf("-r", "-t", "HEAD"),
                arrayOf("-z", "-t", "HEAD"),
                arrayOf("-l", "-r", "-t", "HEAD"),
                arrayOf("--full-name", "-t", "HEAD"),
                arrayOf("HEAD", ".."),
                arrayOf("HEAD", "../.."),
                arrayOf("HEAD", "../../..")
            )) {
                assertSameOutputAt(nested, *args)
            }
        }
    }

    @Test
    fun treeIshFormsArePeeledAndNonTreesAreRejected() {
        requireGit()
        withTempDir { repo ->
            prepareRepository(repo)
            git(repo, "tag", "lightweight")
            git(repo, "tag", "-a", "annotated", "-m", "release")
            val commit = git(repo, "rev-parse", "HEAD").trim()
            val tree = git(repo, "rev-parse", "HEAD^{tree}").trim()
            val blob = git(repo, "rev-parse", "HEAD:a.txt").trim()
            // An annotated tag that points directly at a tree still peels.
            git(repo, "tag", "-a", "tree-tag", "-m", "tree", tree)

            for (spec in listOf(
                "HEAD",
                "HEAD^{tree}",
                "lightweight",
                "annotated",
                "tree-tag",
                commit,
                tree
            )) {
                assertSameOutput(repo, "-r", "-t", spec)
            }

            for (spec in listOf(blob, "HEAD:a.txt", "does-not-exist")) {
                val expected = runGit(repo, "ls-tree", spec)
                val actual = runKg(repo, "ls-tree", spec)
                assertEquals(expected.exitCode, actual.exitCode, spec)
                assertContentEquals(expected.stdout, actual.stdout, spec)
                assertEquals(expected.stderr, actual.stderr, spec)
            }

            val noArguments = runKg(repo, "ls-tree")
            assertEquals(129, noArguments.exitCode)
            assertTrue(noArguments.stdout.isEmpty())
            assertTrue(noArguments.stderr.contains("usage: kgit ls-tree"))
        }
    }

    @Test
    fun emptyRepositoryAndMissingTreeIshMatchGitErrors() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            val expected = runGit(repo, "ls-tree", "HEAD")
            val actual = runKg(repo, "ls-tree", "HEAD")
            assertEquals(expected.exitCode, actual.exitCode)
            assertContentEquals(expected.stdout, actual.stdout)
            assertEquals(expected.stderr, actual.stderr)
        }
    }

    @Test
    fun unusualPathBytesAreQuotedAndNulOutputIsRaw() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            val blob = git(
                repo,
                "hash-object", "-w", "--stdin",
                input = "data".encodeToByteArray()
            ).trim()
            val names = listOf(
                // Invalid UTF-8 byte 0xFF, then control characters and UTF-8.
                "bad-".encodeToByteArray() + byteArrayOf(0xFF.toByte()) +
                    ".txt".encodeToByteArray(),
                "tab\tname.txt".encodeToByteArray(),
                "quote\"name.txt".encodeToByteArray(),
                "back\\slash.txt".encodeToByteArray(),
                "newline\nname.txt".encodeToByteArray(),
                "ctrl\u0001.txt".encodeToByteArray(),
                "hi-\u00E9.txt".encodeToByteArray()
            )
            val treeInput = names.fold(ByteArray(0)) { bytes, name ->
                bytes + "100644 blob $blob\t".encodeToByteArray() + name +
                    byteArrayOf(0)
            }
            val tree = git(repo, "mktree", "-z", input = treeInput).trim()

            for (args in listOf(
                arrayOf(tree),
                arrayOf("-z", tree),
                arrayOf("--name-only", tree),
                arrayOf("-z", "--name-only", tree),
                arrayOf("--format=%(path)", tree),
                arrayOf("-z", "--format=%(path)", tree)
            )) {
                assertSameOutput(repo, *args)
            }

            // core.quotePath=false leaves high bytes raw but still quotes
            // control characters, quotes and backslashes.
            git(repo, "config", "core.quotePath", "false")
            assertSameOutput(repo, tree)
            assertSameOutput(repo, "--format=%(path)", tree)
        }
    }

    @Test
    fun gitlinkEntriesUseCommitTypeAndDashSize() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            val commit = "1111111111111111111111111111111111111111"
            val treeInput = "160000 commit $commit\tsubmodule\n".encodeToByteArray()
            val tree = git(repo, "mktree", input = treeInput).trim()
            for (args in listOf(
                arrayOf(tree),
                arrayOf("-l", tree),
                arrayOf("-d", tree),
                arrayOf("-r", "-d", tree),
                arrayOf("--format=%(objecttype) %(objectsize) %(path)", tree),
                arrayOf("--name-status", tree)
            )) {
                assertSameOutput(repo, *args)
            }
        }
    }

    @Test
    fun directoryOnlyAndNameOnlyInteractionsMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareRepository(repo)
            for (args in listOf(
                arrayOf("-d", "HEAD"),
                arrayOf("-d", "HEAD", "sub/"),
                arrayOf("-r", "-d", "HEAD", "sub/"),
                arrayOf("-d", "-t", "HEAD", "sub/"),
                arrayOf("--name-only", "-d", "HEAD"),
                arrayOf("-d", "HEAD", "sub/deep"),
                arrayOf("-d", "-t", "HEAD", "sub/deep"),
                arrayOf("-d", "HEAD", "dir/b.txt")
            )) {
                assertSameOutput(repo, *args)
            }
        }
    }
}
