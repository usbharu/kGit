package org.kgit.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.fs.NioFileStore
import org.kgit.core.objects.Commit
import org.kgit.core.repo.GitConfig
import org.kgit.core.repo.RefDatabase
import org.kgit.core.storage.ObjectDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * JVM-only checks for inputs that Git itself accepts but older kGit releases
 * rejected: unusual identities, header-only objects, non-UTF-8 configuration
 * and one-level pseudo-refs.
 */
class GitValidityInteropTest {
    @Test
    fun readsCommitWithSpacedEmailHighOffsetAndNoMessage() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val tree = runGit(directory, "mktree", input = ByteArray(0)).stdoutText().trim()
            val payload = buildString {
                append("tree $tree\n")
                append("author A <a b@c> 1700000000 +9900\n")
                append("committer A <a b@c> 1700000000 +9959\n")
            }.encodeToByteArray()
            val commitId = runGit(
                directory,
                "hash-object", "-w", "-t", "commit", "--stdin", "--literally",
                input = payload
            ).stdoutText().trim()

            // Git considers this object valid even though it has no blank line
            // and therefore no message.
            runGit(directory, "fsck", "--strict", "--no-progress")

            val objectId = ObjectId.fromString(commitId)
            val database = ObjectDatabase(NioFileStore(directory.resolve(".git")))
            val commit = database.read(objectId) as Commit
            assertEquals("A", commit.author.name)
            assertEquals("a b@c", commit.author.email)
            assertEquals(5940, commit.author.tzOffsetMinutes)
            assertEquals(5999, commit.committer.tzOffsetMinutes)
            assertEquals("", commit.message)
            assertContentEquals(payload, commit.encode())
            assertContentEquals(payload, runGit(directory, "cat-file", "commit", commitId).stdout)
        }
    }

    @Test
    fun gitReadsLargeIncompressibleObjectWrittenByKgit() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val payload = randomBytes(4_900_000)
            val database = ObjectDatabase(NioFileStore(directory.resolve(".git")))
            val id = database.insert(ObjectType.BLOB, payload)

            assertContentEquals(
                payload,
                runGit(directory, "cat-file", "blob", id.name()).stdout
            )
            runGit(directory, "fsck", "--strict", "--no-progress")
        }
    }

    @Test
    fun loadsBomAndLatin1ConfigThatGitAccepts() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val configPath = directory.resolve(".git").resolve("config")
            val configBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
                ("[core]\n" +
                    "\trepositoryformatversion = 0\n" +
                    "\tfilemode = false\n" +
                    "\tbare = false\n" +
                    "\tlabel = caf").encodeToByteArray() +
                byteArrayOf(0xE9.toByte()) +
                "\n".encodeToByteArray()
            Files.write(configPath, configBytes)

            // Git reads the same file without special handling.
            val labelBytes = runGit(directory, "config", "--get", "core.label").stdout
            assertContentEquals("caf".encodeToByteArray(), labelBytes.copyOfRange(0, 3))
            assertEquals(0xE9.toByte(), labelBytes[3])

            val config = GitConfig.load(NioFileStore(directory.resolve(".git")), "config")
            assertEquals(false, config.getBoolean("core", null, "filemode"))
            assertEquals(false, config.getBoolean("core", null, "bare"))
            assertEquals("caf\uFFFD", config.getString("core", null, "label"))
        }
    }

    @Test
    fun pseudoRefsWrittenByKgitAreVisibleToGitAndViceVersa() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            Files.writeString(directory.resolve("file.txt"), "content\n")
            runGit(directory, "add", "file.txt")
            runGit(
                directory,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", "initial",
                environment = mapOf(
                    "GIT_AUTHOR_DATE" to "1700000000 +0900",
                    "GIT_COMMITTER_DATE" to "1700000000 +0900"
                )
            )
            val headText = runGit(directory, "rev-parse", "HEAD").stdoutText().trim()
            val head = ObjectId.fromString(headText)
            runGit(directory, "update-ref", "ORIG_HEAD", headText)

            val gitDir = NioFileStore(directory.resolve(".git"))
            val refs = RefDatabase(gitDir)
            assertEquals(head, refs.resolve("ORIG_HEAD"))

            refs.update("MERGE_HEAD", head)
            assertEquals(headText, runGit(directory, "rev-parse", "MERGE_HEAD").stdoutText().trim())

            Files.writeString(
                directory.resolve(".git").resolve("FETCH_HEAD"),
                "$headText\t\tbranch 'main' of https://example.com/repo\n"
            )
            assertEquals(head, refs.resolve("FETCH_HEAD"))
        }
    }

    private fun initRepository(directory: Path) {
        runGit(directory, "init", "-q")
        runGit(directory, "config", "user.name", "Alice Ünïcode")
        runGit(directory, "config", "user.email", "alice@example.com")
    }

    private fun randomBytes(size: Int): ByteArray {
        val result = ByteArray(size)
        var state = 0x24681357
        for (index in 0 until size) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            result[index] = (state ushr 12).toByte()
        }
        return result
    }

    private data class GitResult(val exitCode: Int, val stdout: ByteArray, val stderr: String) {
        fun stdoutText(): String = stdout.decodeToString()
    }

    private fun runGit(
        directory: Path,
        vararg args: String,
        input: ByteArray? = null,
        environment: Map<String, String> = emptyMap()
    ): GitResult {
        val command = listOf("git") + args.toList()
        val builder = ProcessBuilder(command)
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
            putAll(environment)
        }
        val process = builder.start()
        if (input != null) {
            process.outputStream.use { it.write(input) }
        } else {
            process.outputStream.close()
        }
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            error("git ${args.joinToString(" ")} failed with $exitCode: $stderr")
        }
        return GitResult(exitCode, stdout, stderr)
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {        val directory = Files.createTempDirectory("kgit-gitvalidity-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                val paths = Files.walk(directory)
                try {
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                } finally {
                    paths.close()
                }
            }
        }
    }

    companion object {
        private val emptyGlobalConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
            Files.writeString(it, "")
            it.toFile().deleteOnExit()
        }

        private fun requireGit() {
            val available = try {
                val process = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
                process.inputStream.readBytes()
                process.waitFor() == 0
            } catch (exception: Exception) {
                false
            }
            assumeTrue(available, "git CLI is not available")
        }
    }
}
