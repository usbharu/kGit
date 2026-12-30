package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Interoperability coverage for the Wave 3 worktree, diff, merge and
 * attribute fixes (W2-08 .. W2-25), verified against the real git CLI.
 */
class Wave3WorktreeMergeInteropTest {
    private fun gitOk(repo: Path, vararg args: String): String {
        val result = runGit(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun initRepo(repo: Path) {
        Files.createDirectories(repo)
        gitOk(repo, "init", "-q", "-b", "main")
        gitOk(repo, "config", "user.name", "Alice")
        gitOk(repo, "config", "user.email", "alice@example.com")
        gitOk(repo, "config", "commit.gpgsign", "false")
    }

    private fun write(repo: Path, name: String, contents: String) {
        val target = repo.resolve(name)
        target.parent?.let { Files.createDirectories(it) }
        Files.writeString(target, contents)
    }

    private fun commit(repo: Path, message: String): String {
        gitOk(repo, "add", "-A")
        gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
        return gitOk(repo, "rev-parse", "HEAD").trim()
    }


    private fun appendIndexExtension(repo: Path, signature: String, payload: ByteArray) {
        val index = repo.resolve(".git").resolve("index")
        val bytes = Files.readAllBytes(index)
        val body = bytes.copyOfRange(0, bytes.size - 20)
        val withExtension = body +
            signature.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(
                (payload.size ushr 24).toByte(),
                (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(),
                payload.size.toByte()
            ) +
            payload
        val checksum = MessageDigest.getInstance("SHA-1").digest(withExtension)
        Files.write(index, withExtension + checksum)
    }

    private fun assertIndexHasExtension(repo: Path, signature: String, payload: ByteArray) {
        val bytes = Files.readAllBytes(repo.resolve(".git").resolve("index"))
        val expected = signature.toByteArray(Charsets.US_ASCII) +
            byteArrayOf(
                (payload.size ushr 24).toByte(),
                (payload.size ushr 16).toByte(),
                (payload.size ushr 8).toByte(),
                payload.size.toByte()
            ) +
            payload
        assertTrue(
            bytes.asList().windowed(expected.size).any { window ->
                window.toByteArray().contentEquals(expected)
            },
            "index must retain optional extension $signature"
        )
    }

    @Test
    fun mixedResetKeepsSkipWorktreeAndClearsAssumeUnchangedOnlyWhenEntryChanges() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, "a.txt", "one\n")
            write(repo, "b.txt", "one\n")
            write(repo, "c.txt", "one\n")
            write(repo, "keep.txt", "keep\n")
            commit(repo, "one")
            write(repo, "a.txt", "two\n")
            write(repo, "b.txt", "two\n")
            commit(repo, "two")
            gitOk(repo, "update-index", "--skip-worktree", "a.txt")
            gitOk(repo, "update-index", "--assume-unchanged", "b.txt")
            gitOk(repo, "update-index", "--assume-unchanged", "c.txt")
            write(repo, "a.txt", "local\n")

            val result = runKg(repo, "reset", "--mixed", "HEAD~1")

            assertEquals(0, result.exitCode, result.stderr)
            val listed = gitOk(repo, "ls-files", "-v")
            assertTrue("S a.txt" in listed.lineSequence(), listed)
            // b.txt changes between HEAD and HEAD~1, so assume-unchanged is
            // cleared like Git; c.txt is unchanged and keeps its flag.
            assertTrue(listed.lineSequence().any { it == "H b.txt" }, listed)
            assertTrue(listed.lineSequence().any { it == "h c.txt" }, listed)
            assertEquals(" M b.txt\n", gitOk(repo, "status", "--porcelain"))
        }
    }

    @Test
    fun checkoutResetMergeConflictAndAbortPreserveUnknownOptionalIndexExtensions() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, "f.txt", "base\n")
            commit(repo, "base")
            gitOk(repo, "checkout", "-q", "-b", "other")
            write(repo, "f.txt", "other\n")
            commit(repo, "other")
            gitOk(repo, "checkout", "-q", "main")
            val extension = byteArrayOf(1, 2, 3, 4)
            appendIndexExtension(repo, "ZZZZ", extension)

            val checkout = runKg(repo, "checkout", "other")
            assertEquals(0, checkout.exitCode, checkout.stderr)
            assertIndexHasExtension(repo, "ZZZZ", extension)
            assertEquals("other\n", Files.readString(repo.resolve("f.txt")))

            val reset = runKg(repo, "reset", "--mixed", "main")
            assertEquals(0, reset.exitCode, reset.stderr)
            assertIndexHasExtension(repo, "ZZZZ", extension)

            val conflictRepo = root.resolve("conflict")
            initRepo(conflictRepo)
            write(conflictRepo, "f.txt", "a\nb\nc\n")
            commit(conflictRepo, "base")
            gitOk(conflictRepo, "checkout", "-q", "-b", "side")
            write(conflictRepo, "f.txt", "a\nTHEIRS\nc\n")
            commit(conflictRepo, "theirs")
            gitOk(conflictRepo, "checkout", "-q", "main")
            write(conflictRepo, "f.txt", "a\nOURS\nc\n")
            commit(conflictRepo, "ours")
            appendIndexExtension(conflictRepo, "ZZZZ", extension)

            val merge = runKg(conflictRepo, "merge", "side")
            assertEquals(1, merge.exitCode, merge.stderr)
            assertIndexHasExtension(conflictRepo, "ZZZZ", extension)

            val abort = runKg(conflictRepo, "merge", "--abort")
            assertEquals(0, abort.exitCode, abort.stderr)
            assertIndexHasExtension(conflictRepo, "ZZZZ", extension)
            assertEquals("a\nOURS\nc\n", Files.readString(conflictRepo.resolve("f.txt")))
        }
    }

    @Test
    fun mergeRespectsBinaryAndMinusMergeAttributes() {
        requireGit()
        for (attribute in listOf("binary", "-merge")) {
            withTempDir { root ->
                val repo = root.resolve("repo")
                initRepo(repo)
                write(repo, ".gitattributes", "f.txt $attribute\n")
                write(repo, "f.txt", "a\nb\nc\n")
                commit(repo, "base")
                gitOk(repo, "checkout", "-q", "-b", "side")
                write(repo, "f.txt", "a\nTHEIRS\nc\n")
                commit(repo, "theirs")
                gitOk(repo, "checkout", "-q", "main")
                write(repo, "f.txt", "a\nOURS\nc\n")
                commit(repo, "ours")

                val merge = runKg(repo, "merge", "side")

                assertEquals(1, merge.exitCode, "attribute=$attribute: ${merge.stderr}")
                assertEquals("a\nOURS\nc\n", Files.readString(repo.resolve("f.txt")))
                val stages = gitOk(repo, "ls-files", "-s", "--", "f.txt")
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .map { it.split('\t').first().trim().split(' ').last() }
                    .toList()
                assertEquals(listOf("1", "2", "3"), stages)
                assertTrue(
                    "UU f.txt" in gitOk(repo, "status", "--porcelain").lineSequence(),
                    "conflict must be recorded"
                )
                assertTrue(
                    "Cannot merge binary files" in merge.stderr || "Cannot merge binary files" in merge.stdoutText()
                )
            }
        }
    }

    @Test
    fun diffRenameModeChangeAndBinaryAttributeMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, ".gitattributes", "*.bin binary\n")
            write(repo, "a.txt", "line1\nline2\nline3\nline4\n")
            write(repo, "old.bin", "line1\nline2\nline3\nline4\n")
            commit(repo, "base")
            gitOk(repo, "mv", "a.txt", "b.txt")
            write(repo, "b.txt", "line1\nline2\nline3\nline5\n")
            gitOk(repo, "update-index", "--chmod=+x", "b.txt")
            gitOk(repo, "mv", "old.bin", "new.bin")
            write(repo, "new.bin", "line1\nline2\nline3\nline6\n")
            commit(repo, "rename")

            val expected = gitOk(repo, "-c", "core.abbrev=7", "diff", "--no-color", "HEAD~1", "HEAD")
            val actual = runKg(repo, "diff", "HEAD~1", "HEAD")

            assertEquals(0, actual.exitCode, actual.stderr)
            assertEquals(expected, actual.stdoutText())
        }
    }

    @Test
    fun lsFilesModifiedRespectsAttributesCleanAndCoreFilemode() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, ".gitattributes", "*.txt text eol=crlf\n")
            val target = repo.resolve("crlf.txt")
            Files.writeString(target, "line1\r\nline2\r\n")
            commit(repo, "base")
            assertEquals("", gitOk(repo, "ls-files", "-m").trim())

            val modified = runKg(repo, "ls-files", "-m")
            assertEquals(0, modified.exitCode, modified.stderr)
            assertEquals("", modified.stdoutText())

            gitOk(repo, "config", "core.filemode", "false")
            // Change only the executable bit; Git ignores it with filemode=false.
            gitOk(repo, "update-index", "--chmod=+x", "crlf.txt")
            val permissionOnly = runKg(repo, "ls-files", "-m")
            assertEquals(0, permissionOnly.exitCode, permissionOnly.stderr)
            assertEquals("", permissionOnly.stdoutText())

            Files.writeString(target, "line1\r\nchanged\r\n")
            val changed = runKg(repo, "ls-files", "-m")
            assertEquals("crlf.txt\n", changed.stdoutText())
        }
    }

    @Test
    fun statusAndDiffDetectSubmoduleHeadChangeAndDirtyWorktree() {
        requireGit()
        withTempDir { root ->
            val sub = root.resolve("sub-origin")
            initRepo(sub)
            write(sub, "a.txt", "one\n")
            val one = commit(sub, "one")
            write(sub, "a.txt", "two\n")
            val two = commit(sub, "two")

            val repo = root.resolve("super")
            initRepo(repo)
            gitOk(repo, "-c", "protocol.file.allow=always", "submodule", "add", "-q", sub.toString(), "sub")
            gitOk(repo, "commit", "-q", "-m", "add submodule")
            val subWork = repo.resolve("sub")

            // Checked-out submodule HEAD differs from the recorded gitlink.
            gitOk(subWork, "checkout", "-q", one)
            assertEquals(" M sub\n", runKg(repo, "status", "--porcelain").stdoutText())
            assertEquals(" M sub\n", gitOk(repo, "status", "--porcelain"))
            val mismatchDiff = runKg(repo, "diff")
            assertEquals(0, mismatchDiff.exitCode, mismatchDiff.stderr)
            assertTrue(
                "-Subproject commit $two" in mismatchDiff.stdoutText(),
                mismatchDiff.stdoutText()
            )
            assertTrue(
                "+Subproject commit $one" in mismatchDiff.stdoutText(),
                mismatchDiff.stdoutText()
            )

            // Dirty tracked file with HEAD restored to the recorded commit.
            gitOk(subWork, "checkout", "-q", two)
            write(subWork, "a.txt", "dirty\n")
            assertEquals(" M sub\n", runKg(repo, "status", "--porcelain").stdoutText())
            assertEquals(" M sub\n", gitOk(repo, "status", "--porcelain"))
            val dirtyDiff = runKg(repo, "diff")
            assertEquals(0, dirtyDiff.exitCode, dirtyDiff.stderr)
            assertTrue(
                "+Subproject commit $two-dirty" in dirtyDiff.stdoutText(),
                dirtyDiff.stdoutText()
            )
            val dirtyGit = gitOk(repo, "diff", "--ignore-submodules=none")
            assertTrue("+Subproject commit $two-dirty" in dirtyGit, dirtyGit)

            // Untracked file inside the initialized submodule also marks it dirty.
            gitOk(subWork, "checkout", "-q", "--", "a.txt")
            write(subWork, "untracked.txt", "u\n")
            assertEquals(" M sub\n", runKg(repo, "status", "--porcelain").stdoutText())
        }
    }

    @Test
    fun gitattributesPosixClassesAndQuotedPatternsMatchGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initRepo(repo)
            write(repo, ".gitattributes", "data[[:digit:]].txt text eol=crlf\n\"a b.txt\" text eol=crlf\n")
            Files.writeString(repo.resolve("data1.txt"), "one\r\ntwo\r\n")
            Files.writeString(repo.resolve("a b.txt"), "one\r\ntwo\r\n")
            Files.writeString(repo.resolve("datax.txt"), "one\ntwo\n")
            commit(repo, "base")

            assertEquals("", gitOk(repo, "status", "--porcelain").trim())
            val status = runKg(repo, "status", "--porcelain")
            assertEquals(0, status.exitCode, status.stderr)
            assertEquals("", status.stdoutText())
            val modified = runKg(repo, "ls-files", "-m")
            assertEquals(0, modified.exitCode, modified.stderr)
            assertEquals("", modified.stdoutText())

            Files.writeString(repo.resolve("data1.txt"), "one\r\nchanged\r\n")
            val changed = runKg(repo, "ls-files", "-m")
            assertEquals("data1.txt\n", changed.stdoutText())
            assertEquals("data1.txt\n", gitOk(repo, "ls-files", "-m"))
        }
    }
}
