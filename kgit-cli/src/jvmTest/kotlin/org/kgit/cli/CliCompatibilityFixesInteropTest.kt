package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression coverage for log/show formatting, gc pack duplication, clone
 * destination naming, init.defaultBranch, and mixed -F/-m commit messages.
 */
class CliCompatibilityFixesInteropTest {
    private val identityEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice Ünïcode",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_NAME" to "Bob",
        "GIT_COMMITTER_EMAIL" to "bob@example.com",
        "GIT_COMMITTER_DATE" to "@1700000100 -0530"
    )

    private fun commitWithGit(
        repo: Path,
        message: String,
        env: Map<String, String> = identityEnv
    ) {
        val result = runGit(
            repo,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", message,
            environment = env
        )
        check(result.exitCode == 0) { result.stderr }
    }

    private fun prepareHistory(repo: Path) {
        initGitRepository(repo)
        Files.writeString(repo.resolve("a.txt"), "one\n")
        git(repo, "add", ".")
        commitWithGit(repo, "first subject\n\nbody line 1\nbody line 2\n\nbody para 2")
        Files.writeString(repo.resolve("a.txt"), "two\n")
        Files.writeString(repo.resolve("b.txt"), "new\n")
        git(repo, "add", ".")
        commitWithGit(repo, "second")
        git(repo, "branch", "side")
        git(repo, "tag", "v1")
        git(repo, "tag", "-a", "a1", "-m", "annotated")
    }

    @Test
    fun logPrettyPresetsAndPlaceholdersMatchGit() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)

            for (preset in listOf(
                "oneline", "short", "medium", "full", "fuller",
                "email", "raw", "reference"
            )) {
                val expected = runGit(repo, "log", "-2", "--pretty=$preset")
                val actual = runKg(repo, "log", "-2", "--pretty=$preset")
                assertEquals(expected.exitCode, actual.exitCode, preset)
                assertEquals(expected.stdoutText(), actual.stdoutText(), preset)
            }

            val placeholders = listOf(
                "%t", "%p", "%ad", "%ai", "%aI", "%cd", "%ci", "%cI",
                "%b", "%B", "%D", "%d", "%H %h %T %P", "%an <%ae> %cn <%ce>"
            )
            for (format in placeholders) {
                val expected = runGit(repo, "log", "-1", "--format=$format")
                val actual = runKg(repo, "log", "-1", "--format=$format")
                assertEquals(expected.exitCode, actual.exitCode, format)
                assertEquals(expected.stdoutText(), actual.stdoutText(), format)
            }

            for (dateStyle in listOf(
                "default", "iso", "iso-strict", "short", "raw",
                "unix", "relative", "local", "rfc2822"
            )) {
                val format = "--format=%ad|%cd"
                val expected = runGit(repo, "log", "-1", "$format", "--date=$dateStyle")
                val actual = runKg(repo, "log", "-1", "$format", "--date=$dateStyle")
                assertEquals(expected.exitCode, actual.exitCode, dateStyle)
                assertEquals(expected.stdoutText(), actual.stdoutText(), dateStyle)
            }

            val unknownPretty = runKg(repo, "log", "--pretty=bogus")
            assertEquals(128, unknownPretty.exitCode)
            assertTrue("invalid --pretty format: bogus" in unknownPretty.stderr)
            val unknownDate = runKg(repo, "log", "--date=bogus")
            assertEquals(128, unknownDate.exitCode)
            assertTrue("unknown date format bogus" in unknownDate.stderr)
        }
    }

    @Test
    fun showUsesTheSamePrettyDispatcherAsLog() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)
            for (preset in listOf(
                "oneline", "short", "medium", "full", "fuller",
                "email", "raw", "reference"
            )) {
                val expected = runGit(repo, "show", "--pretty=$preset", "HEAD~1")
                val actual = runKg(repo, "show", "--pretty=$preset", "HEAD~1")
                assertEquals(expected.exitCode, actual.exitCode, preset)
                assertEquals(expected.stdoutText(), actual.stdoutText(), preset)
            }
            assertEquals(
                runGit(repo, "show", "-p", "HEAD").stdoutText(),
                runKg(repo, "show", "-p", "HEAD").stdoutText()
            )
        }
    }

    @Test
    fun logDiffOptionsMatchGitAndMergeCommitsHaveNoDefaultPatch() {
        requireGit()
        withTempDir { repo ->
            prepareHistory(repo)
            git(repo, "checkout", "-q", "-b", "topic", "HEAD~1")
            Files.writeString(repo.resolve("topic.txt"), "topic\n")
            git(repo, "add", ".")
            commitWithGit(repo, "topic")
            git(repo, "checkout", "-q", "main")
            git(repo, "merge", "-q", "--no-ff", "topic", "-m", "merge topic")

            for (extra in listOf(
                emptyList(),
                listOf("--oneline"),
                listOf("--pretty=short"),
                listOf("--format=%s"),
                listOf("--pretty=format:%s")
            )) {
                for (option in listOf("-p", "--stat", "--name-only", "--name-status")) {
                    val args = listOf("log", "-5") + extra + option
                    val expected = runGit(repo, *args.toTypedArray())
                    val actual = runKg(repo, *args.toTypedArray())
                    assertEquals(expected.exitCode, actual.exitCode, args.toString())
                    assertEquals(
                        expected.stdoutText(),
                        actual.stdoutText(),
                        args.toString()
                    )
                }
            }

            // The merge commit itself produces no patch by default.
            val mergeLog = runKg(repo, "log", "-1", "-p", "HEAD")
            assertEquals(0, mergeLog.exitCode, mergeLog.stderr)
            assertFalse("diff --git" in mergeLog.stdoutText(), mergeLog.stdoutText())
        }
    }

    @Test
    fun gcDoesNotDuplicateObjectsAlreadyPackedByGit() {
        requireGit()
        withTempDir { repo ->
            initGitRepository(repo)
            for (index in 1..3) {
                Files.writeString(repo.resolve("f$index.txt"), "$index\n")
                git(repo, "add", ".")
                commitWithGit(repo, "commit $index")
            }
            git(repo, "gc", "-q")

            val packsBefore = packFiles(repo)
            val countBefore = countObjects(repo)
            val result = runKg(repo, "gc")
            assertEquals(0, result.exitCode, result.stderr)
            assertTrue("Nothing new to pack." in result.stdoutText(), result.stdoutText())
            assertEquals(packsBefore, packFiles(repo))
            assertEquals(countBefore["in-pack"], countObjects(repo)["in-pack"])
            assertEquals("1", countObjects(repo)["packs"])

            // A new loose commit is the only thing a subsequent gc may pack.
            Files.writeString(repo.resolve("f4.txt"), "4\n")
            git(repo, "add", ".")
            commitWithGit(repo, "commit 4")
            val packed = runKg(repo, "gc")
            assertEquals(0, packed.exitCode, packed.stderr)
            assertEquals(2, packFiles(repo).size)
            assertEquals("2", countObjects(repo)["packs"])

            val packsAfter = packFiles(repo)
            val unchanged = runKg(repo, "gc")
            assertEquals(0, unchanged.exitCode, unchanged.stderr)
            assertTrue("Nothing new to pack." in unchanged.stdoutText())
            assertEquals(packsAfter, packFiles(repo))

            val verify = runGit(repo, "fsck", "--strict", "--no-dangling")
            assertEquals(0, verify.exitCode, verify.stderr)
            for (index in packFiles(repo)) {
                val indexPath = repo.resolve(
                    ".git/objects/pack/${index.removeSuffix(".pack")}.idx"
                )
                val verified = runGit(repo, "verify-pack", "-v", indexPath.toString())
                assertEquals(0, verified.exitCode, verified.stderr)
                assertTrue(": ok" in verified.stdoutText(), verified.stdoutText())
            }
        }
    }

    @Test
    fun bareCloneDefaultDirectoryKeepsTheGitSuffix() {
        requireGit()
        withTempDir { root ->
            val sources = Files.createDirectories(root.resolve("sources"))
            val plain = sources.resolve("plain")
            initGitRepository(plain)
            commitFile(plain)
            val named = sources.resolve("named.git")
            initGitRepository(named)
            commitFile(named)

            val gitRun = Files.createDirectories(root.resolve("git-run"))
            val kgRun = Files.createDirectories(root.resolve("kg-run"))

            for (source in listOf("../sources/plain", "../sources/named.git")) {
                val gitClone = runGit(gitRun, "clone", "-q", "--bare", source)
                assertEquals(0, gitClone.exitCode, gitClone.stderr)
                val kgClone = runKg(kgRun, "clone", "-q", "--bare", source)
                assertEquals(0, kgClone.exitCode, kgClone.stderr)
            }
            for (name in listOf("plain.git", "named.git")) {
                assertTrue(
                    Files.isDirectory(gitRun.resolve(name)),
                    "git clone did not create $name"
                )
                assertTrue(
                    Files.isDirectory(kgRun.resolve(name)),
                    "kgit clone did not create $name"
                )
            }
            assertTrue(Files.isRegularFile(kgRun.resolve("plain.git/HEAD")))
            assertTrue(Files.isRegularFile(kgRun.resolve("named.git/HEAD")))

            // A non-bare clone still strips the .git suffix.
            val gitNonBare = runGit(gitRun, "clone", "-q", "../sources/named.git")
            assertEquals(0, gitNonBare.exitCode, gitNonBare.stderr)
            val kgNonBare = runKg(kgRun, "clone", "-q", "../sources/named.git")
            assertEquals(0, kgNonBare.exitCode, kgNonBare.stderr)
            assertTrue(Files.isDirectory(gitRun.resolve("named")))
            assertTrue(Files.isDirectory(kgRun.resolve("named")))
        }
    }

    @Test
    fun initUsesInitDefaultBranchButExplicitBranchWins() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            Files.writeString(
                home.resolve(".gitconfig"),
                "[init]\n\tdefaultBranch = trunk\n"
            )
            val env = mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to home.resolve(".config").toString()
            )
            val gitConfig = home.resolve(".gitconfig").toString()

            val gitDefault = runGit(
                root,
                "init", "-q", "git-default",
                environment = mapOf("GIT_CONFIG_GLOBAL" to gitConfig)
            )
            assertEquals(0, gitDefault.exitCode, gitDefault.stderr)
            val kgDefault = runKg(root, "init", "-q", "kg-default", env = env)
            assertEquals(0, kgDefault.exitCode, kgDefault.stderr)
            assertEquals(
                Files.readString(root.resolve("git-default/.git/HEAD")),
                Files.readString(root.resolve("kg-default/.git/HEAD"))
            )
            assertEquals(
                "ref: refs/heads/trunk\n",
                Files.readString(root.resolve("kg-default/.git/HEAD"))
            )

            val gitExplicit = runGit(
                root,
                "init", "-q", "-b", "release", "git-explicit",
                environment = mapOf("GIT_CONFIG_GLOBAL" to gitConfig)
            )
            assertEquals(0, gitExplicit.exitCode, gitExplicit.stderr)
            val kgExplicit = runKg(
                root, "init", "-q", "-b", "release", "kg-explicit", env = env
            )
            assertEquals(0, kgExplicit.exitCode, kgExplicit.stderr)
            assertEquals(
                "ref: refs/heads/release\n",
                Files.readString(root.resolve("kg-explicit/.git/HEAD"))
            )
        }
    }

    @Test
    fun mixedFileAndMessageCommitIdsMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("a.txt"), "one\n")
            git(repo, "add", ".")
            val tree = git(repo, "write-tree").trim()
            val base = runGit(
                repo,
                "commit-tree", tree, "-m", "base",
                environment = identityEnv
            )
            assertEquals(0, base.exitCode, base.stderr)
            val baseId = base.stdoutText().trim()
            git(repo, "update-ref", "refs/heads/main", baseId)

            val noNewline = root.resolve("no-newline.txt")
            Files.writeString(noNewline, "nonl")

            // Git's own `commit` rejects mixing -m and -F, so compare kGit's
            // mixed invocation with Git committing the message Git would build
            // from the same inputs via commit-tree.
            val cases = listOf(
                listOf("-F", noNewline.toString(), "-m", "m2") to "nonl\nm2\n",
                listOf("-m", "m1", "-F", noNewline.toString()) to "m1\n\nnonl\n"
            )
            for ((arguments, composedMessage) in cases) {
                git(repo, "reset", "--soft", baseId)
                val composed = root.resolve("composed.txt")
                Files.writeString(composed, composedMessage)
                Files.writeString(repo.resolve("a.txt"), "changed\n")
                git(repo, "add", "a.txt")

                val gitCommit = runGit(
                    repo,
                    "-c", "commit.gpgsign=false",
                    "commit", "-q", "-F", composed.toString(),
                    environment = identityEnv
                )
                assertEquals(0, gitCommit.exitCode, gitCommit.stderr)
                val gitId = git(repo, "rev-parse", "HEAD").trim()

                git(repo, "reset", "--soft", baseId)
                val kgCommit = runKg(
                    repo,
                    "commit", *arguments.toTypedArray(),
                    env = identityEnv
                )
                assertEquals(0, kgCommit.exitCode, kgCommit.stderr)
                assertEquals(gitId, git(repo, "rev-parse", "HEAD").trim())
            }
        }
    }

    private fun packFiles(repo: Path): List<String> {
        val directory = repo.resolve(".git/objects/pack")
        if (!Files.isDirectory(directory)) return emptyList()
        return Files.list(directory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".pack") }
                .map { it.fileName.toString() }
                .sorted()
                .toList()
        }
    }

    private fun countObjects(repo: Path): Map<String, String> =
        git(repo, "count-objects", "-v")
            .lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf(": ")
                if (separator < 0) null
                else line.substring(0, separator) to line.substring(separator + 2)
            }
            .toMap()
}
