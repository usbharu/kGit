package org.kgit.cli

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 3 core storage compatibility checks against the real Git CLI.
 */
class Wave3CoreStorageInteropTest {
    @Test
    fun fsckTreatsACorruptPackAsFatalLikeGit() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo, contents = "packed content\n".repeat(32), message = "packed")
            git(repo, "gc", "--aggressive", "--prune=now")
            val packDirectory = repo.resolve(".git/objects/pack")
            val pack = Files.list(packDirectory).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".pack") }.findFirst().orElse(null)
            } ?: error("git gc must create a pack file")
            pack.toFile().setWritable(true)
            val bytes = Files.readAllBytes(pack)
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
            Files.write(pack, bytes)

            val gitResult = runGit(repo, "fsck", "--strict", "--no-progress")
            val gitOutput = gitResult.stdoutText() + gitResult.stderr
            val kgitResult = runKg(repo, "fsck", "--strict", "--no-progress")
            assertEquals(128, gitResult.exitCode, gitOutput)
            assertEquals(
                gitResult.exitCode,
                kgitResult.exitCode,
                "kGit stderr:\n${kgitResult.stderr}"
            )
            assertTrue("fatal:" in gitOutput, gitOutput)
            assertTrue(
                kgitResult.stderr.startsWith("fatal: "),
                "kGit must report corrupt packs as fatal:\n${kgitResult.stderr}"
            )
        }
    }
}
