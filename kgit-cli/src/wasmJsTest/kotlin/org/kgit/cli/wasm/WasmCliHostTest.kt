package org.kgit.cli.wasm

import org.kgit.cli.RecordingOutput
import org.kgit.cli.fs.HostPath
import org.kgit.cli.runCli
import org.kgit.core.objects.Commit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end Wasm CLI test on a real Node filesystem.
 *
 * It drives the actual common CLI through [WasmCliHost]: init, add (regular,
 * executable, symbolic link), commit, log, status, diff and ls-files --stage.
 * Repository state is then read back through the common core, and `git fsck
 * --strict` is used when a git executable is available.
 */
class WasmCliHostTest {
    private val windows = nodePlatform() == "win32"

    @Test
    fun binaryStdinAndStdoutRemainByteExact() {
        val root = wasmTestTempRoot("kgit-wasm-binary-")
        try {
            val data = byteArrayOf(0, 1, 2, 10, 13, 127, -1, -128, 0, 42)
            val stdout = RecordingOutput()
            val stderr = RecordingOutput()
            val host = WasmCliHost(
                cwd = root,
                stdinOverride = data,
                stdout = stdout,
                stderr = stderr
            )

            assertEquals(0, runCli(listOf("init", "-q"), host), stderr.text())
            stdout.clear()

            assertEquals(
                0,
                runCli(listOf("hash-object", "-w", "--stdin"), host),
                stderr.text()
            )
            val objectId = stdout.text().trim()
            assertEquals(40, objectId.length, "unexpected object id: $objectId")

            stdout.clear()
            assertEquals(
                0,
                runCli(listOf("cat-file", "-p", objectId), host),
                stderr.text()
            )
            assertContentEquals(data, stdout.bytes())

            stdout.clear()
            assertEquals(
                0,
                runCli(listOf("cat-file", "-s", objectId), host),
                stderr.text()
            )
            assertEquals(data.size.toString(), stdout.text().trim())
        } finally {
            wasmTestCleanup(root)
        }
    }

    @Test
    fun wasmHostRunsTheCliFlowAndProducesGitCompatibleState() {
        val root = wasmTestTempRoot("kgit-wasm-cli-")
        try {
            val stdout = RecordingOutput()
            val stderr = RecordingOutput()
            val identity = mapOf(
                "GIT_AUTHOR_NAME" to "Wasm Tester",
                "GIT_AUTHOR_EMAIL" to "wasm@example.com",
                "GIT_COMMITTER_NAME" to "Wasm Tester",
                "GIT_COMMITTER_EMAIL" to "wasm@example.com",
                "GIT_AUTHOR_DATE" to "@1700000000 +0000",
                "GIT_COMMITTER_DATE" to "@1700000000 +0000"
            )
            val host = WasmCliHost(
                cwd = root,
                envOverrides = identity,
                stdout = stdout,
                stderr = stderr
            )

            fun run(vararg args: String): Pair<Int, String> {
                stdout.clear()
                stderr.clear()
                val code = runCli(args.toList(), host)
                return code to stdout.text()
            }

            fun path(name: String): String = HostPath.resolve(root, name, windows)

            val init = run("init", "-q")
            assertEquals(0, init.first, "init failed: ${stderr.text()}")
            assertTrue(host.isRegularFile(path(".git/HEAD")))
            assertFalse(host.isDirectory(path(".git/HEAD")))

            val temporary = host.createTempDirectory(root, "kgit-wasm-tmp-")
            assertTrue(host.isDirectory(temporary))
            assertTrue(host.fileName(temporary)!!.startsWith("kgit-wasm-tmp-"))
            host.deleteRecursively(temporary)
            assertFalse(host.pathExists(temporary))

            host.writeText(path("hello.txt"), "hello wasm\n")
            host.writeText(path("script.sh"), "#!/bin/sh\necho hi\n")
            if (!windows) {
                host.writeText(path("target.txt"), "target content\n")
                val script = path("script.sh")
                // Use the store path instead of an OS-specific chmod call so
                // the executable bit goes through the Node interop under test.
                host.fileStore(root).setExecutable("script.sh", true)
                assertTrue(host.fileStore(root).isExecutable("script.sh"))
                host.fileStore(root).writeSymbolicLink("link.txt", "target.txt")
                assertTrue(host.fileStore(root).isSymbolicLink("link.txt"))
                assertTrue(host.isRegularFile(script))
            }

            val addFiles = if (windows) {
                arrayOf("add", "hello.txt", "script.sh")
            } else {
                arrayOf("add", "hello.txt", "script.sh", "link.txt", "target.txt")
            }
            val add = run(*addFiles)
            assertEquals(0, add.first, "add failed: ${stderr.text()}")

            val staged = run("ls-files", "--stage")
            assertEquals(0, staged.first, "ls-files failed: ${stderr.text()}")
            assertTrue(staged.second.contains("100644") && staged.second.contains("hello.txt"))
            assertTrue(staged.second.contains("script.sh"))
            if (!windows) {
                assertTrue(
                    staged.second.contains("100755"),
                    "executable mode was not staged: ${staged.second}"
                )
                assertTrue(
                    staged.second.contains("120000") && staged.second.contains("link.txt"),
                    "symlink mode was not staged: ${staged.second}"
                )
            } else {
                assertFalse(staged.second.contains("100755"))
            }

            val commit = run("commit", "-m", "initial wasm commit")
            assertEquals(0, commit.first, "commit failed: ${stderr.text()}")

            val log = run("log", "--oneline")
            assertEquals(0, log.first, "log failed: ${stderr.text()}")
            assertTrue(log.second.contains("initial wasm commit"))

            val status = run("status", "--porcelain")
            assertEquals(0, status.first, "status failed: ${stderr.text()}")
            assertEquals("", status.second)

            // Clone through the host temp-directory + atomic directory rename
            // path, replacing a pre-existing empty destination.
            val clone = path("clone")
            host.createDirectories(clone)
            val cloneRun = run("clone", "-q", root, clone)
            assertEquals(0, cloneRun.first, "clone failed: ${stderr.text()}")
            val clonedRepository = host.openRepositoryAt(clone)
            val committedHead = host.openRepository(root, null).headCommitId()
            assertNotNull(committedHead)
            assertEquals(committedHead, clonedRepository.headCommitId())
            assertEquals("hello wasm\n", host.readText(path("clone/hello.txt")))
            host.deleteRecursively(clone)
            assertFalse(host.pathExists(clone))

            val show = run("show", "--stat", "HEAD")
            assertEquals(0, show.first, "show failed: ${stderr.text()}")
            assertTrue(show.second.contains("hello.txt"))

            // Change a tracked file and exercise the unified diff command.
            host.writeText(path("hello.txt"), "hello wasm changed\n")
            val diff = run("diff")
            assertEquals(0, diff.first, "diff failed: ${stderr.text()}")
            assertTrue(diff.second.contains("hello.txt"), "diff was: ${diff.second}")
            assertTrue(diff.second.contains("-hello wasm"), "diff was: ${diff.second}")
            assertTrue(diff.second.contains("+hello wasm changed"), "diff was: ${diff.second}")

            // Read the same repository back through kgit-core rather than
            // trusting only the CLI's own output.
            val repository = host.openRepository(root, null)
            assertFalse(repository.isBare)
            assertEquals(path(".git"), host.gitDirPath(repository))
            assertEquals(root, host.workTreePath(repository))
            val head = repository.headCommitId()
            assertNotNull(head, "HEAD did not resolve to a commit")
            val parsed = repository.objectDatabase.read(head)
            assertTrue(parsed is Commit)
            assertEquals("initial wasm commit\n", parsed.message)

            // Discovery from a nested directory and reset of the dirty file.
            host.createDirectories(path("nested/deeper"))
            val nested = host.openRepository(path("nested/deeper"), null)
            assertEquals(path(".git"), host.gitDirPath(nested))
            assertContentEquals(
                repository.gitDir.read("HEAD"),
                host.fileStore(path(".git")).read("HEAD")
            )

            if (!windows) {
                // A .git file (worktree indirection) resolves to the real Git
                // directory and keeps the linked directory as work tree.
                val separate = path("separate")
                assertEquals(0, run("init", "-q", separate).first)
                val linked = path("linked")
                host.createDirectories(linked)
                wasmTestWriteText(
                    HostPath.resolve(linked, ".git", windows),
                    "gitdir: ../separate/.git\n"
                )
                val linkedRepository = host.openRepository(linked, null)
                assertEquals(
                    HostPath.resolve(separate, ".git", windows),
                    host.gitDirPath(linkedRepository)
                )
                assertEquals(linked, host.workTreePath(linkedRepository))
            }

            val bare = path("bare.git")
            val bareInit = run("init", "--bare", "-q", bare)
            assertEquals(0, bareInit.first, "bare init failed: ${stderr.text()}")
            val bareRepository = host.openRepositoryAt(bare)
            assertTrue(bareRepository.isBare)
            assertEquals(null, host.workTreePath(bareRepository))
            assertEquals(bare, host.gitDirPath(bareRepository))

            // Host-side git compatibility check when git is available.
            val fsck = wasmTestGitFsck(root)
            if (fsck.isNotEmpty()) {
                assertTrue(
                    fsck.startsWith("0|"),
                    "git fsck --strict rejected the repository: $fsck"
                )
            }
        } finally {
            wasmTestCleanup(root)
        }
    }
}
