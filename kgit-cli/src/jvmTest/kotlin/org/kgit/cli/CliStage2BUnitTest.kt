package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliStage2BUnitTest {
    private val identityEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice Ünïcode",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_NAME" to "Bob",
        "GIT_COMMITTER_EMAIL" to "bob@example.com",
        "GIT_COMMITTER_DATE" to "1700000100 -0530"
    )

    @Test
    fun writeTreePrintsTheEmptyTreeAndATreeForStagedFiles() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            val empty = runKg(repo, "write-tree")
            assertEquals(0, empty.exitCode, empty.stderr)
            assertEquals("4b825dc642cb6eb9a060e54bf8d69288fbee4904\n", empty.stdoutText())

            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val tree = runKg(repo, "write-tree")
            assertEquals(0, tree.exitCode, tree.stderr)
            assertEquals(40, tree.stdoutText().trim().length)
            assertTrue(tree.stdoutText().trim() != "4b825dc642cb6eb9a060e54bf8d69288fbee4904")
        }
    }

    @Test
    fun commitTreeUsesEnvironmentIdentitiesAndProducesAReadableCommit() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val tree = runKg(repo, "write-tree").stdoutText().trim()

            val commit = runKg(
                repo,
                "commit-tree", tree, "-m", "one", "-m", "two",
                env = identityEnv
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            val id = commit.stdoutText().trim()
            assertEquals(40, id.length)

            val body = runKg(repo, "cat-file", "-p", id)
            assertEquals(0, body.exitCode, body.stderr)
            val text = body.stdoutText()
            assertTrue(text.contains("tree $tree\n"))
            assertTrue(text.contains("author Alice Ünïcode <alice@example.com> 1700000000 +0900\n"))
            assertTrue(text.contains("committer Bob <bob@example.com> 1700000100 -0530\n"))
            assertTrue(text.endsWith("\n\none\n\ntwo\n"))
        }
    }

    @Test
    fun commitTreeRejectsWrongObjectTypesAndMissingIdentity() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val tree = runKg(repo, "write-tree").stdoutText().trim()
            val blob = runKg(repo, "hash-object", "-w", "a.txt").stdoutText().trim()

            val badTree = runKg(repo, "commit-tree", blob, "-m", "x", env = identityEnv)
            assertEquals(128, badTree.exitCode)
            assertTrue(badTree.stderr.startsWith("fatal: "))

            val badParent = runKg(
                repo, "commit-tree", tree, "-p", tree, "-m", "x", env = identityEnv
            )
            assertEquals(128, badParent.exitCode)
            assertTrue(badParent.stderr.contains("not a commit"))

            val noIdentity = runKg(repo, "commit-tree", tree, "-m", "x")
            assertEquals(128, noIdentity.exitCode)
            assertTrue(noIdentity.stderr.contains("user.name") || noIdentity.stderr.contains("user.email"))
        }
    }

    @Test
    fun commitTreeReadsTheMessageFromStdinWhenNoMessageOptionIsGiven() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val tree = runKg(repo, "write-tree").stdoutText().trim()

            val commit = runKg(
                repo,
                "commit-tree", tree,
                stdin = "stdin message\n\nbody\n".encodeToByteArray(),
                env = identityEnv
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            val id = commit.stdoutText().trim()
            val body = runKg(repo, "cat-file", "-p", id).stdoutText()
            assertTrue(body.endsWith("\n\nstdin message\n\nbody\n"))
        }
    }

    @Test
    fun commitRejectsAMessageThatCleansToEmptyWhenChangesExist() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(0, runKg(repo, "commit", "-m", "first", env = identityEnv).exitCode)
            val before = runKg(repo, "rev-parse", "HEAD").stdoutText()

            Files.writeString(repo.resolve("a.txt"), "changed\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val empty = runKg(repo, "commit", "-m", "   ", env = identityEnv)
            assertEquals(1, empty.exitCode)
            assertTrue(empty.stderr.contains("empty commit message"), empty.stderr)
            assertEquals(before, runKg(repo, "rev-parse", "HEAD").stdoutText())
        }
    }

    @Test
    fun commitRequiresAMessageAndReturnsOneWhenThereIsNothingToCommit() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)

            val noMessage = runKg(repo, "commit", env = identityEnv)
            assertEquals(128, noMessage.exitCode)
            assertTrue(noMessage.stderr.contains("message"))

            val first = runKg(repo, "commit", "-m", "initial subject", env = identityEnv)
            assertEquals(0, first.exitCode, first.stderr)
            assertTrue(first.stdoutText().contains("(root-commit)"))
            assertTrue(first.stdoutText().contains("initial subject"))

            val nothing = runKg(repo, "commit", "-m", "again", env = identityEnv)
            assertEquals(1, nothing.exitCode, nothing.stderr)
            assertTrue(nothing.stdoutText().contains("nothing to commit"))

            val emptyMessage = runKg(repo, "commit", "-m", "", env = identityEnv)
            assertEquals(1, emptyMessage.exitCode, emptyMessage.stderr)
            assertTrue(emptyMessage.stdoutText().contains("nothing to commit"))

            val empty = runKg(repo, "commit", "--allow-empty", "-m", "empty", env = identityEnv)
            assertEquals(0, empty.exitCode, empty.stderr)
        }
    }

    @Test
    fun commitAllStagesTrackedModificationsButNotNewFiles() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("tracked.txt"), "one\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(0, runKg(repo, "commit", "-m", "first", env = identityEnv).exitCode)

            Files.writeString(repo.resolve("tracked.txt"), "two\n")
            Files.writeString(repo.resolve("new.txt"), "new\n")
            val commit = runKg(repo, "commit", "-a", "-m", "second", env = identityEnv)
            assertEquals(0, commit.exitCode, commit.stderr)

            val status = runKg(repo, "status", "--porcelain")
            assertEquals("?? new.txt\n", status.stdoutText())
        }
    }

    @Test
    fun commitSupportsPathspecAndAuthorOverride() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")
            Files.writeString(repo.resolve("b.txt"), "b\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val partial = runKg(repo, "commit", "-m", "x", "a.txt", env = identityEnv)
            assertEquals(0, partial.exitCode, partial.stderr)
            val first = runKg(repo, "rev-parse", "HEAD").stdoutText().trim()
            val firstTree = runKg(repo, "ls-tree", "--name-only", first).stdoutText()
            assertTrue(firstTree.contains("a.txt"), firstTree)
            assertTrue(!firstTree.contains("b.txt"), firstTree)

            val commit = runKg(
                repo, "commit", "-m", "authored",
                "--author=Explicit Person <explicit@example.com>",
                env = identityEnv
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            val id = runKg(repo, "rev-parse", "HEAD").stdoutText().trim()
            val body = runKg(repo, "cat-file", "-p", id).stdoutText()
            assertTrue(body.contains("author Explicit Person <explicit@example.com> 1700000000 +0900"))
            assertTrue(body.contains("committer Bob <bob@example.com> 1700000100 -0530"))
        }
    }

    @Test
    fun logFormatsAndLimitsCommits() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            val noHead = runKg(repo, "log")
            assertEquals(128, noHead.exitCode)
            assertTrue(noHead.stderr.contains("does not have any commits"))

            Files.writeString(repo.resolve("a.txt"), "one\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(0, runKg(repo, "commit", "-m", "first subject", env = identityEnv).exitCode)
            Files.writeString(repo.resolve("a.txt"), "two\n")
            assertEquals(0, runKg(repo, "add", ".").exitCode)
            assertEquals(0, runKg(repo, "commit", "-m", "second subject", env = identityEnv).exitCode)

            val oneline = runKg(repo, "log", "--oneline")
            assertEquals(0, oneline.exitCode, oneline.stderr)
            val lines = oneline.stdoutText().lineSequence().filter { it.isNotEmpty() }.toList()
            assertEquals(2, lines.size)
            assertTrue(lines[0].endsWith(" second subject"))
            assertTrue(lines[1].endsWith(" first subject"))

            val limited = runKg(repo, "log", "-n", "1", "--oneline")
            assertEquals(1, limited.stdoutText().lineSequence().count { it.isNotEmpty() })

            val formatted = runKg(repo, "log", "--format=%H|%s|%an|%ae|%at|%cn|%ce|%ct|%T|%P")
            assertEquals(0, formatted.exitCode, formatted.stderr)
            val firstLine = formatted.stdoutText().lineSequence().first { it.isNotEmpty() }
            val fields = firstLine.split('|')
            assertEquals(10, fields.size)
            assertEquals("second subject", fields[1])
            assertEquals("Alice Ünïcode", fields[2])
            assertEquals("1700000000", fields[4])
            assertEquals("Bob", fields[5])
            assertEquals("1700000100", fields[7])
            assertTrue(fields[9].isNotEmpty())

            val range = runKg(repo, "log", "HEAD..HEAD")
            assertEquals(0, range.exitCode, range.stderr)
            assertEquals("", range.stdoutText())
        }
    }

    @Test
    fun statusPorcelainShortBranchNulAndUnbornHead() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.writeString(repo.resolve("a.txt"), "a\n")

            val untracked = runKg(repo, "status", "--porcelain")
            assertEquals("?? a.txt\n", untracked.stdoutText())

            assertEquals(0, runKg(repo, "add", ".").exitCode)
            val branch = runKg(repo, "status", "--porcelain", "-b")
            assertEquals(
                "## No commits yet on main\nA  a.txt\n",
                branch.stdoutText()
            )

            val nul = runKg(repo, "status", "-z", "-b")
            assertEquals(0, nul.exitCode, nul.stderr)
            assertContentEquals(
                "## No commits yet on main\u0000A  a.txt\u0000".encodeToByteArray(),
                nul.stdout
            )

            val long = runKg(repo, "status")
            assertEquals(0, long.exitCode, long.stderr)
            assertTrue(long.stdoutText().contains("On branch main"))
            assertTrue(long.stdoutText().contains("No commits yet"))
            assertTrue(long.stdoutText().contains("Changes to be committed:"))

            val v2 = runKg(repo, "status", "--porcelain=v2", "--branch")
            assertEquals(0, v2.exitCode, v2.stderr)
            val v2Lines = v2.stdoutText().lines()
            assertEquals("# branch.oid (initial)", v2Lines[0])
            assertEquals("# branch.head main", v2Lines[1])
            assertTrue(
                v2Lines[2].startsWith(
                    "1 A. N... 000000 100644 100644 " +
                        "0000000000000000000000000000000000000000 "
                ),
                v2Lines[2]
            )
            assertTrue(v2Lines[2].endsWith(" a.txt"), v2Lines[2])
        }
    }

    @Test
    fun bareUntrackedFilesOptionMeansAll() {
        withTempDir { repo ->
            assertEquals(0, runKg(repo, "init", "-q").exitCode)
            Files.createDirectories(repo.resolve("d"))
            Files.writeString(repo.resolve("d/a"), "a\n")
            Files.writeString(repo.resolve("d/b"), "b\n")

            val normal = runKg(repo, "status", "--porcelain")
            assertEquals("?? d/\n", normal.stdoutText())
            val all = runKg(repo, "status", "--porcelain", "--untracked-files")
            assertEquals(0, all.exitCode, all.stderr)
            assertEquals("?? d/a\n?? d/b\n", all.stdoutText())
        }
    }

    @Test
    fun statusBareRepositoryFailsAndUnknownOptionsUseUsageExitCode() {
        withTempDir { root ->
            assertEquals(0, runKg(root, "init", "-q", "--bare", "bare.git").exitCode)
            val bare = root.resolve("bare.git")
            val status = runKg(bare, "status")
            assertEquals(128, status.exitCode)
            assertTrue(status.stderr.contains("work tree"))

            val unknown = runKg(bare, "status", "--nope")
            assertEquals(129, unknown.exitCode)
            assertTrue(unknown.stderr.startsWith("error: "), unknown.stderr)
            assertTrue(unknown.stderr.contains("usage: kgit status"), unknown.stderr)
        }
    }
}
