package org.kgit.core.objects

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.NioFileStore
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.util.Zlib
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * JVM-only cross-implementation tests against the real `git` CLI. Tests are skipped
 * when Git is not installed.
 */
class GitCliInteropTest {
    @Test
    fun blobHashesMatchGitHashObject() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val contents = listOf(
                ByteArray(0),
                "hello\n".encodeToByteArray(),
                "Ünïcode 日本語\n".encodeToByteArray(),
                byteArrayOf(0, 1, 2, -1, -2, 0x7F),
                randomBytes(100_000)
            )
            for (content in contents) {
                val expected = runGit(directory, "hash-object", "--stdin", input = content).stdoutText().trim()
                val actual = GitObjectCodec.hashObject(ObjectType.BLOB, content).name()
                assertEquals(expected, actual)
            }
        }
    }

    @Test
    fun treeHashesMatchGitHashObject() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val blobA = GitObjectCodec.hashObject(ObjectType.BLOB, "a\n".encodeToByteArray())
            val blobB = GitObjectCodec.hashObject(ObjectType.BLOB, "b\n".encodeToByteArray())
            val tree = Tree(
                listOf(
                    TreeEntry(FileMode.TREE, "foo", ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904")),
                    TreeEntry(FileMode.REGULAR_FILE, "foo.txt", blobA),
                    TreeEntry(FileMode.EXECUTABLE_FILE, "run.sh", blobB),
                    TreeEntry(FileMode.SYMLINK, "link", blobA),
                    TreeEntry(FileMode.REGULAR_FILE, "日本語.txt", blobA)
                )
            )
            val payload = tree.encode()
            val expected = runGit(directory, "hash-object", "-t", "tree", "--stdin", input = payload)
                .stdoutText().trim()
            assertEquals(expected, GitObjectCodec.hashObject(ObjectType.TREE, payload).name())

            val written = runGit(
                directory,
                "hash-object", "-w", "-t", "tree", "--stdin",
                input = payload
            ).stdoutText().trim()
            val readBack = runGit(directory, "cat-file", "tree", written).stdout
            assertContentEquals(payload, readBack)
            val parsed = Tree.parse(readBack)
            assertContentEquals(payload, parsed.encode())
        }
    }

    @Test
    fun deepTreeFromGitIsFlattenedAndCheckedOut() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val blob = runGit(
                directory,
                "hash-object", "-w", "--stdin",
                input = "leaf\n".encodeToByteArray()
            ).stdoutText().trim()
            var tree = runGit(
                directory,
                "mktree",
                input = "100644 blob $blob\tf\n".encodeToByteArray()
            ).stdoutText().trim()
            repeat(149) {
                tree = runGit(
                    directory,
                    "mktree",
                    input = "040000 tree $tree\td\n".encodeToByteArray()
                ).stdoutText().trim()
            }
            val commit = runGit(
                directory,
                "commit-tree", tree, "-m", "deep"
            ).stdoutText().trim()
            runGit(directory, "update-ref", "HEAD", commit)
            runGit(directory, "reset", "-q", "--hard", "HEAD")
            assertEquals("", runGit(directory, "status", "--porcelain").stdoutText())

            val database = ObjectDatabase(NioFileStore(directory.resolve(".git")))
            val items = TreeFlattener(database).flatten(ObjectId.fromString(tree))

            assertEquals(1, items.size)
            assertEquals("d/".repeat(149) + "f", items.single().path)
            assertEquals(299, items.single().pathBytes.size)
            assertTrue(Files.isRegularFile(directory.resolve(items.single().path)))
        }
    }

    @Test
    fun commitHashMatchesGitAndGitCanReadKotlinCommit() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            createInitialCommit(directory)
            val treeId = ObjectId.fromString(
                runGit(directory, "rev-parse", "HEAD^{tree}").stdoutText().trim()
            )
            val parentId = ObjectId.fromString(
                runGit(directory, "rev-parse", "HEAD").stdoutText().trim()
            )
            val signature = "-----BEGIN PGP SIGNATURE-----\n" +
                " \n" +
                " iQIzBAABCAAdFiEEfakefakefakefakefakefakefakefakefake\n" +
                " =dead\n" +
                " -----END PGP SIGNATURE-----"
            val commit = Commit(
                tree = treeId,
                parents = listOf(parentId),
                author = PersonIdent("Alice Ünïcode", "alice@example.com", 1_700_000_000, 540),
                committer = PersonIdent("Alice Ünïcode", "alice@example.com", 1_700_000_100, 540),
                message = "Commit made by kGit\n\nMulti-line 日本語 message.\n",
                encoding = "UTF-8",
                extraHeaders = listOf("gpgsig" to signature)
            )
            val payload = commit.encode()
            val expected = runGit(directory, "hash-object", "-t", "commit", "--stdin", input = payload)
                .stdoutText().trim()
            assertEquals(expected, GitObjectCodec.hashObject(ObjectType.COMMIT, payload).name())

            val written = runGit(
                directory,
                "hash-object", "-w", "-t", "commit", "--stdin", "--literally",
                input = payload
            ).stdoutText().trim()
            assertEquals("commit", runGit(directory, "cat-file", "-t", written).stdoutText().trim())
            val readBack = runGit(directory, "cat-file", "commit", written).stdout
            assertContentEquals(payload, readBack)

            val parsed = Commit.parse(readBack)
            assertEquals(commit.tree, parsed.tree)
            assertEquals(commit.parents, parsed.parents)
            assertEquals(commit.author, parsed.author)
            assertEquals(commit.committer, parsed.committer)
            assertEquals(commit.message, parsed.message)
            assertEquals(commit.extraHeaders, parsed.extraHeaders)
            assertContentEquals(payload, parsed.encode())
        }
    }

    @Test
    fun parsesAndReserializesRealGitCommit() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            Files.writeString(directory.resolve("file.txt"), "content\n")
            runGit(directory, "add", "file.txt")
            val message = "Unicode commit 件名\n\n本文 with é and ü.\n"
            runGit(
                directory,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "-m", message,
                environment = mapOf(
                    "GIT_AUTHOR_DATE" to "1700000000 +0900",
                    "GIT_COMMITTER_DATE" to "1700000100 -0530"
                )
            )
            val payload = runGit(directory, "cat-file", "commit", "HEAD").stdout
            val commit = Commit.parse(payload)
            assertContentEquals(payload, commit.encode())

            val expectedId = runGit(directory, "rev-parse", "HEAD").stdoutText().trim()
            assertEquals(expectedId, GitObjectCodec.hashObject(ObjectType.COMMIT, payload).name())
            assertEquals("Alice Ünïcode", commit.author.name)
            assertEquals("alice@example.com", commit.author.email)
            assertEquals(1_700_000_000L, commit.author.whenSeconds)
            assertEquals(540, commit.author.tzOffsetMinutes)
            assertEquals(-330, commit.committer.tzOffsetMinutes)
            assertEquals(message, commit.message)
        }
    }

    @Test
    fun parsesAndReserializesRealGitTree() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            Files.writeString(directory.resolve("foo.txt"), "x\n")
            Files.createDirectories(directory.resolve("foo"))
            Files.writeString(directory.resolve("foo").resolve("bar"), "y\n")
            Files.writeString(directory.resolve("日本語.txt"), "unicode\n")
            Files.writeString(directory.resolve("run.sh"), "#!/bin/sh\necho hi\n")
            directory.resolve("run.sh").toFile().setExecutable(true)
            runGit(directory, "add", "-A")

            val treeId = runGit(directory, "write-tree").stdoutText().trim()
            val payload = runGit(directory, "cat-file", "tree", treeId).stdout
            val tree = Tree.parse(payload)
            assertContentEquals(payload, tree.encode())
            assertEquals(treeId, GitObjectCodec.hashObject(ObjectType.TREE, payload).name())

            val names = tree.entries.map { it.name }
            assertTrue("foo.txt" in names)
            assertTrue("foo" in names)
            assertTrue("日本語.txt" in names)
            // Real Git sorts foo.txt (0x2E) before the directory key foo/ (0x2F).
            assertTrue(names.indexOf("foo.txt") < names.indexOf("foo"))
            assertEquals(FileMode.TREE, tree.entries.first { it.name == "foo" }.mode)

            val shuffled = Tree(tree.entries.reversed())
            assertContentEquals(payload, shuffled.encode())
            assertEquals(treeId, GitObjectCodec.hashObject(shuffled).name())
        }
    }

    @Test
    fun parsesAndReserializesRealGitTag() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            createInitialCommit(directory)
            val message = "Tag ünïcode\n\n詳細な説明\n"
            runGit(
                directory,
                "-c", "tag.gpgSign=false",
                "tag", "-a", "v1.0.0", "-m", message,
                environment = mapOf("GIT_COMMITTER_DATE" to "1700000200 +0000")
            )
            val payload = runGit(directory, "cat-file", "tag", "v1.0.0").stdout
            val tag = Tag.parse(payload)
            assertContentEquals(payload, tag.encode())
            assertEquals("v1.0.0", tag.tagName)
            assertEquals(ObjectType.COMMIT, tag.objectType)
            assertNotNull(tag.tagger)
            assertEquals(message, tag.message)
            assertEquals(
                runGit(directory, "rev-parse", "v1.0.0").stdoutText().trim(),
                GitObjectCodec.hashObject(ObjectType.TAG, payload).name()
            )
        }
    }

    @Test
    fun kotlinInflaterReadsGitLooseObjectStream() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            val content = "loose object zlib interop\n".encodeToByteArray()
            val id = runGit(directory, "hash-object", "-w", "--stdin", input = content)
                .stdoutText().trim()
            val loosePath = directory.resolve(".git")
                .resolve("objects")
                .resolve(id.substring(0, 2))
                .resolve(id.substring(2))
            assertTrue(Files.exists(loosePath), "git did not create a loose object at $loosePath")
            val compressed = Files.readAllBytes(loosePath)
            val inflated = Zlib.inflate(compressed)
            val expected = "blob ${content.size}\u0000".encodeToByteArray() + content
            assertContentEquals(expected, inflated)
        }
    }

    @Test
    fun readsNonUtf8TreeAndCommitObjectsWrittenByGit() {
        requireGit()
        withTempDirectory { directory ->
            initRepository(directory)
            createInitialCommit(directory)
            val database = ObjectDatabase(NioFileStore(directory.resolve(".git")))
            val blobId = runGit(directory, "rev-parse", "HEAD:hello.txt").stdoutText().trim()

            val treeName = byteArrayOf(
                'b'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(),
                0xFF.toByte(), '.'.code.toByte(), 't'.code.toByte(),
                'x'.code.toByte(), 't'.code.toByte()
            )
            val treePayload = "100644 ".encodeToByteArray() + treeName + byteArrayOf(0) +
                ObjectId.fromString(blobId).toByteArray()
            val treeId = runGit(
                directory,
                "hash-object", "-w", "--literally", "-t", "tree", "--stdin",
                input = treePayload
            ).stdoutText().trim()
            val treeObjectId = ObjectId.fromString(treeId)
            val treeRaw = database.readRaw(treeObjectId)
            assertContentEquals(treePayload, treeRaw.data)
            val tree = database.read(treeObjectId) as Tree
            assertContentEquals(treeName, tree.entries.single().nameBytes)
            assertContentEquals(treePayload, tree.encode())
            assertContentEquals(treePayload, runGit(directory, "cat-file", "tree", treeId).stdout)

            val commitMessage = byteArrayOf(
                'b'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(),
                0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte()
            )
            val commitPayload = buildString {
                append("tree $treeId\n")
                append("author A <a@example.com> 1700000000 +0000\n")
                append("committer A <a@example.com> 1700000000 +0000\n")
                append("\n")
            }.encodeToByteArray() + commitMessage
            val commitId = runGit(
                directory,
                "hash-object", "-w", "--literally", "-t", "commit", "--stdin",
                input = commitPayload
            ).stdoutText().trim()
            val commitObjectId = ObjectId.fromString(commitId)
            val commit = database.read(commitObjectId) as Commit
            assertContentEquals(commitMessage, commit.messageBytes)
            assertTrue('\uFFFD' in commit.message)
            assertContentEquals(commitPayload, commit.encode())
            assertContentEquals(
                runGit(directory, "cat-file", "commit", commitId).stdout,
                commit.encode()
            )
        }
    }

    private fun createInitialCommit(directory: Path) {
        Files.writeString(directory.resolve("hello.txt"), "hello\n")
        runGit(directory, "add", "hello.txt")
        runGit(
            directory,
            "-c", "commit.gpgsign=false",
            "commit", "-q", "-m", "initial",
            environment = mapOf(
                "GIT_AUTHOR_DATE" to "1700000000 +0900",
                "GIT_COMMITTER_DATE" to "1700000000 +0900"
            )
        )
    }

    private fun initRepository(directory: Path) {
        runGit(directory, "init", "-q")
        runGit(directory, "config", "user.name", "Alice Ünïcode")
        runGit(directory, "config", "user.email", "alice@example.com")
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

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-gitcli-")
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
