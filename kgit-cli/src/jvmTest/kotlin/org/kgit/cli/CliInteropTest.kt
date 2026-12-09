package org.kgit.cli

import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.repo.JvmRepository
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliInteropTest {
    @Test
    fun kgitInitIsAcceptedByGitFsckAndStatus() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            val init = runKg(root, "init", "repo")
            assertEquals(0, init.exitCode, init.stderr)

            val fsck = runGit(repository, "fsck", "--strict", "--no-dangling")
            assertEquals(0, fsck.exitCode, fsck.stderr)
            val status = runGit(repository, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())

            // The config written by kGit must be readable by git.
            assertEquals("false", git(repository, "config", "--bool", "core.bare").trim())
            assertEquals(
                "0",
                git(repository, "config", "--int", "core.repositoryformatversion").trim()
            )
        }
    }

    @Test
    fun hashObjectInterop() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(repository.resolve("hello.txt"), "hello\n")

            val hash = runKg(repository, "hash-object", "-w", "hello.txt")
            assertEquals(0, hash.exitCode, hash.stderr)
            val id = hash.stdoutText().trim()
            assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", id)
            assertEquals("blob", git(repository, "cat-file", "-t", id).trim())
            assertEquals("hello\n", git(repository, "cat-file", "-p", id))

            val fsck = runGit(repository, "fsck", "--strict", "--no-dangling")
            assertEquals(0, fsck.exitCode, fsck.stderr)
        }
    }

    @Test
    fun readsObjectsAndRefsWrittenByGit() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)
            commitFile(repository)
            git(repository, "-c", "tag.gpgSign=false", "tag", "-a", "v1.0.0", "-m", "release")

            val head = git(repository, "rev-parse", "HEAD").trim()
            val tree = git(repository, "rev-parse", "HEAD^{tree}").trim()

            for (spec in listOf("HEAD", tree, "v1.0.0")) {
                assertEquals(
                    git(repository, "cat-file", "-t", spec),
                    runKg(repository, "cat-file", "-t", spec).stdoutText()
                )
                assertEquals(
                    git(repository, "cat-file", "-s", spec),
                    runKg(repository, "cat-file", "-s", spec).stdoutText()
                )
                assertContentEquals(
                    runGit(repository, "cat-file", "-p", spec).stdout,
                    runKg(repository, "cat-file", "-p", spec).stdout
                )
            }

            assertEquals(head + "\n", runKg(repository, "rev-parse", "HEAD").stdoutText())
            for (spec in listOf(
                "HEAD^{commit}",
                "HEAD^{tree}",
                "HEAD^{object}",
                "v1.0.0^{}",
                "v1.0.0^{object}",
                "v1.0.0^{commit}",
                "v1.0.0^{tree}",
                "v1.0.0^{tag}"
            )) {
                assertEquals(
                    git(repository, "rev-parse", spec),
                    runKg(repository, "rev-parse", spec).stdoutText(),
                    "rev-parse $spec"
                )
            }
            assertEquals(
                git(repository, "show-ref"),
                runKg(repository, "show-ref").stdoutText()
            )

            git(repository, "pack-refs", "--all")
            assertEquals(
                git(repository, "show-ref"),
                runKg(repository, "show-ref").stdoutText()
            )
            assertEquals(head + "\n", runKg(repository, "rev-parse", "HEAD").stdoutText())
            val verifyTag = runKg(repository, "show-ref", "--verify", "refs/tags/v1.0.0")
            assertEquals(0, verifyTag.exitCode, verifyTag.stderr)
            assertTrue(verifyTag.stdoutText().contains("refs/tags/v1.0.0"))
        }
    }

    @Test
    fun treePrettyPrintMatchesGitQuoting() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)
            Files.writeString(repository.resolve("日本語.txt"), "unicode\n")
            Files.writeString(repository.resolve("a b.txt"), "space\n")
            Files.writeString(repository.resolve("quote\"name.txt"), "quote\n")
            git(repository, "add", "-A")
            git(repository, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")

            val tree = git(repository, "rev-parse", "HEAD^{tree}").trim()
            assertContentEquals(
                runGit(repository, "cat-file", "-p", tree).stdout,
                runKg(repository, "cat-file", "-p", tree).stdout
            )

            git(repository, "config", "core.quotepath", "false")
            assertContentEquals(
                runGit(repository, "cat-file", "-p", tree).stdout,
                runKg(repository, "cat-file", "-p", tree).stdout
            )
        }
    }

    @Test
    fun updateRefAndSymbolicRefInterop() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)
            commitFile(repository)
            val head = git(repository, "rev-parse", "HEAD").trim()

            val update = runKg(repository, "update-ref", "refs/heads/topic", "HEAD")
            assertEquals(0, update.exitCode, update.stderr)
            val gitVerify = runGit(repository, "show-ref", "--verify", "refs/heads/topic")
            assertEquals(0, gitVerify.exitCode, gitVerify.stderr)
            assertEquals("$head refs/heads/topic\n", gitVerify.stdoutText())

            val symbolic = runKg(repository, "symbolic-ref", "HEAD", "refs/heads/topic")
            assertEquals(0, symbolic.exitCode, symbolic.stderr)
            assertEquals("refs/heads/topic\n", git(repository, "symbolic-ref", "HEAD"))
            assertEquals(head + "\n", runKg(repository, "rev-parse", "HEAD").stdoutText())
            assertEquals(head + "\n", git(repository, "rev-parse", "HEAD"))

            val status = runGit(repository, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())

            val delete = runKg(repository, "update-ref", "-d", "refs/heads/topic", head)
            assertEquals(0, delete.exitCode, delete.stderr)
            assertNotEquals(
                0,
                runGit(repository, "show-ref", "--verify", "refs/heads/topic").exitCode
            )
        }
    }

    @Test
    fun abbreviatedRevisionsMatchFullIds() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            Files.writeString(repository.resolve("hello.txt"), "hello\n")
            val full = runKg(repository, "hash-object", "-w", "hello.txt").stdoutText().trim()
            val prefix = full.substring(0, 7)

            assertEquals(full + "\n", runKg(repository, "rev-parse", prefix).stdoutText())
            assertEquals(full + "\n", git(repository, "rev-parse", prefix))
        }
    }

    @Test
    fun objectsWrittenByKgitAreAcceptedByGitFsck() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            Files.createDirectories(repository)
            val kgit = JvmRepository.init(repository)
            val database = kgit.objectDatabase

            val blob = database.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())
            val tree = database.insert(
                Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "hello.txt", blob)))
            )
            val identity = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)
            val commit = database.insert(
                Commit(
                    tree = tree,
                    parents = emptyList(),
                    author = identity,
                    committer = identity,
                    message = "initial\n"
                )
            )
            kgit.refDatabase.update("refs/heads/main", commit)

            val fsck = runGit(repository, "fsck", "--strict", "--no-dangling")
            assertEquals(0, fsck.exitCode, fsck.stderr)
            assertEquals(commit.name(), git(repository, "rev-parse", "HEAD").trim())
            assertEquals("hello\n", git(repository, "cat-file", "-p", "HEAD:hello.txt"))
            assertEquals(
                "${commit.name()} refs/heads/main\n",
                git(repository, "show-ref", "--verify", "refs/heads/main")
            )
        }
    }

    @Test
    fun hashObjectValidationAndNoArgumentBehaviorMatchesGit() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            val garbage = "not a tree".encodeToByteArray()

            val gitRejected = runGit(
                repository,
                "hash-object", "-t", "tree", "--stdin",
                input = garbage
            )
            val kgitRejected = runKg(
                repository,
                "hash-object", "-t", "tree", "--stdin",
                stdin = garbage
            )
            assertEquals(128, gitRejected.exitCode)
            assertEquals(gitRejected.exitCode, kgitRejected.exitCode)
            assertTrue("fatal:" in gitRejected.stderr)
            assertTrue(kgitRejected.stderr.startsWith("fatal: "))

            val gitLiteral = runGit(
                repository,
                "hash-object", "-t", "tree", "--stdin", "--literally",
                input = garbage
            )
            val kgitLiteral = runKg(
                repository,
                "hash-object", "-t", "tree", "--stdin", "--literally",
                stdin = garbage
            )
            assertEquals(0, kgitLiteral.exitCode, kgitLiteral.stderr)
            assertEquals(gitLiteral.stdoutText(), kgitLiteral.stdoutText())

            val gitNoArgs = runGit(repository, "hash-object", input = garbage)
            val kgitNoArgs = runKg(repository, "hash-object", stdin = garbage)
            assertEquals(0, gitNoArgs.exitCode)
            assertEquals(gitNoArgs.exitCode, kgitNoArgs.exitCode)
            assertEquals("", gitNoArgs.stdoutText())
            assertEquals(gitNoArgs.stdoutText(), kgitNoArgs.stdoutText())
        }
    }

    @Test
    fun nonUtf8CommitWrittenByGitIsReadAndPrintedExactly() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)
            commitFile(repository)
            val tree = git(repository, "rev-parse", "HEAD^{tree}").trim()
            val payload = buildString {
                append("tree $tree\n")
                append("author A <a@example.com> 1700000000 +0000\n")
                append("committer A <a@example.com> 1700000000 +0000\n")
                append("\n")
                append("bad ")
            }.encodeToByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                "\nmessage\n".encodeToByteArray()

            val id = runGit(
                repository,
                "hash-object", "-w", "--literally", "-t", "commit", "--stdin",
                input = payload
            ).stdoutText().trim()
            assertContentEquals(payload, runGit(repository, "cat-file", "commit", id).stdout)

            val kgitCat = runKg(repository, "cat-file", "-p", id)
            assertEquals(0, kgitCat.exitCode, kgitCat.stderr)
            assertContentEquals(runGit(repository, "cat-file", "-p", id).stdout, kgitCat.stdout)
            assertEquals("commit\n", runKg(repository, "cat-file", "-t", id).stdoutText())
        }
    }

    @Test
    fun packedRefUpdatesAndDeletesRemainReadableByGit() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)
            commitFile(repository)
            git(repository, "-c", "tag.gpgSign=false", "tag", "-a", "v1", "-m", "release")
            git(repository, "pack-refs", "--all")
            val head = git(repository, "rev-parse", "HEAD").trim()
            val tag = git(repository, "rev-parse", "refs/tags/v1").trim()

            val update = runKg(
                repository,
                "update-ref", "refs/heads/main", head, head
            )
            assertEquals(0, update.exitCode, update.stderr)

            val deleteTag = runKg(repository, "update-ref", "-d", "refs/tags/v1", tag)
            assertEquals(0, deleteTag.exitCode, deleteTag.stderr)
            assertNotEquals(
                0,
                runGit(repository, "show-ref", "--verify", "refs/tags/v1").exitCode
            )
            assertEquals(
                "$head refs/heads/main\n",
                git(repository, "show-ref", "--verify", "refs/heads/main")
            )
        }
    }

    @Test
    fun showRefMissingRefExitCodesMatchGit() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)

            val gitVerify = runGit(repository, "show-ref", "--verify", "refs/heads/missing")
            val kgitVerify = runKg(repository, "show-ref", "--verify", "refs/heads/missing")
            assertEquals(128, gitVerify.exitCode)
            assertEquals(gitVerify.exitCode, kgitVerify.exitCode)
            assertEquals(
                "fatal: 'refs/heads/missing' - not a valid ref\n",
                kgitVerify.stderr
            )

            val gitQuiet = runGit(repository, "show-ref", "--verify", "-q", "refs/heads/missing")
            val kgitQuiet = runKg(repository, "show-ref", "--verify", "-q", "refs/heads/missing")
            assertEquals(1, gitQuiet.exitCode)
            assertEquals(gitQuiet.exitCode, kgitQuiet.exitCode)
            assertEquals("", kgitQuiet.stderr)

            val gitNormal = runGit(repository, "show-ref", "refs/heads/missing")
            val kgitNormal = runKg(repository, "show-ref", "refs/heads/missing")
            assertEquals(1, gitNormal.exitCode)
            assertEquals(gitNormal.exitCode, kgitNormal.exitCode)
        }
    }

    @Test
    fun revisionExistenceSemanticsMatchGit() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            initGitRepository(repository)
            commitFile(repository)

            val missing = "1234567890123456789012345678901234567890"
            assertEquals("$missing\n", git(repository, "rev-parse", missing))
            val kgitFull = runKg(repository, "rev-parse", missing)
            assertEquals(0, kgitFull.exitCode, kgitFull.stderr)
            assertEquals("$missing\n", kgitFull.stdoutText())

            val gitVerify = runGit(repository, "rev-parse", "--verify", missing)
            val kgitVerify = runKg(repository, "rev-parse", "--verify", missing)
            assertEquals(gitVerify.exitCode, kgitVerify.exitCode)
            assertEquals(gitVerify.stdoutText(), kgitVerify.stdoutText())

            val abbreviate = "1234567"
            val gitAbbrev = runGit(repository, "rev-parse", "--verify", abbreviate)
            val kgitAbbrev = runKg(repository, "rev-parse", "--verify", abbreviate)
            assertEquals(128, gitAbbrev.exitCode)
            assertEquals(gitAbbrev.exitCode, kgitAbbrev.exitCode)
        }
    }

    @Test
    fun kgitInitializedRepositoryAcceptsGitCommits() {
        requireGit()
        withTempDir { root ->
            val repository = root.resolve("repo")
            assertEquals(0, runKg(root, "init", "repo").exitCode)
            git(repository, "config", "user.name", "Alice")
            git(repository, "config", "user.email", "alice@example.com")
            Files.writeString(repository.resolve("hello.txt"), "hello\n")
            git(repository, "add", "hello.txt")
            git(repository, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")

            val fsck = runGit(repository, "fsck", "--strict", "--no-dangling")
            assertEquals(0, fsck.exitCode, fsck.stderr)

            val head = git(repository, "rev-parse", "HEAD").trim()
            assertEquals(head + "\n", runKg(repository, "rev-parse", "HEAD").stdoutText())
            assertContentEquals(
                runGit(repository, "cat-file", "-p", "HEAD").stdout,
                runKg(repository, "cat-file", "-p", "HEAD").stdout
            )
            assertEquals(
                git(repository, "show-ref"),
                runKg(repository, "show-ref").stdoutText()
            )
        }
    }
}
