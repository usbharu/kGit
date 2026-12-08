package org.kgit.core.storage

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.fs.NioFileStore
import org.kgit.core.pack.VerifyPackService
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * JVM interop checks for object storage damage that Git's ordinary reader
 * tolerates but stricter verification reports: corrupt loose copies shadowing a
 * valid packed object, trailing bytes after a loose zlib stream, and CRC-only
 * index damage.
 */
@MutationTest
class ObjectRobustnessInteropTest {
    @Test
    fun corruptLooseObjectFallsBackToPackedCopyLikeGit() {
        requireGit()
        withTempDirectory { repo ->
            initRepository(repo)
            val payload = "packed copy survives corruption\n".encodeToByteArray()
            Files.write(repo.resolve("file.txt"), payload)
            git(repo, "add", "file.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
            git(repo, "gc", "--prune=now", "-q")
            val id = ObjectId.fromString(
                git(repo, "rev-parse", "HEAD:file.txt").decodeToString().trim()
            )
            val loose = loosePath(repo, id)
            assertFalse(Files.exists(loose), "gc should have removed the loose copy")
            Files.createDirectories(loose.parent)
            Files.write(loose, "not a zlib stream".encodeToByteArray())

            assertEquals(
                payload.size.toString(),
                git(repo, "cat-file", "-s", id.name()).decodeToString().trim()
            )

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            val raw = runUnderTest { database.readRaw(id) }
            assertEquals(ObjectType.BLOB, raw.type)
            assertContentEquals(payload, raw.data)
            assertFailsWith<CorruptObjectException> { runUnderTest { database.readRawStrict(id) } }
        }
    }

    @Test
    fun insertRepairsACorruptLooseObjectForGitFsck() {
        requireGit()
        withTempDirectory { repo ->
            initRepository(repo)
            val payload = "repair me\n".encodeToByteArray()
            val id = ObjectId.fromString(
                git(repo, "hash-object", "--stdin", input = payload)
                    .decodeToString().trim()
            )
            val loose = loosePath(repo, id)
            Files.createDirectories(loose.parent)
            Files.write(loose, "GARBAGE".encodeToByteArray())
            val before = runGit(repo, "fsck", "--strict", "--no-progress", "--no-dangling")
            assertNotEquals(0, before.exitCode, "the fixture must be corrupt before the repair")

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            assertEquals(id, runUnderTest { database.insert(ObjectType.BLOB, payload) })

            assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
            assertContentEquals(payload, git(repo, "cat-file", "blob", id.name()))
            assertEquals(
                0,
                runGit(repo, "fsck", "--strict", "--no-progress", "--no-dangling").exitCode
            )
        }
    }

    @Test
    fun trailingGarbageAfterLooseZlibIsReadableButStrictlyRejected() {
        requireGit()
        withTempDirectory { repo ->
            initRepository(repo)
            val payload = "trailing garbage fixture\n".encodeToByteArray()
            val id = ObjectId.fromString(
                git(repo, "hash-object", "-w", "--stdin", input = payload)
                    .decodeToString().trim()
            )
            val loose = loosePath(repo, id)
            makeWritable(loose)
            Files.write(loose, Files.readAllBytes(loose) + "garbage".encodeToByteArray())

            // Git's ordinary reader stops at the end of the zlib stream.
            assertContentEquals(payload, git(repo, "cat-file", "blob", id.name()))

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
            val failure = assertFailsWith<CorruptObjectException> {
                runUnderTest { database.readRawStrict(id) }
            }
            assertTrue("trailing byte" in (failure.message ?: ""), failure.message)

            val fsck = runGit(repo, "fsck", "--strict", "--no-progress", "--no-dangling")
            assertNotEquals(0, fsck.exitCode, "Git considers trailing garbage corruption")
        }
    }

    @Test
    fun crcOnlyIndexDamageIsToleratedByReadsButRejectedByVerification() {
        requireGit()
        withTempDirectory { repo ->
            initRepository(repo)
            val payload = "crc-only index damage\n".encodeToByteArray()
            Files.write(repo.resolve("file.txt"), payload)
            git(repo, "add", "file.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
            git(repo, "gc", "--prune=now", "-q")
            val id = ObjectId.fromString(
                git(repo, "rev-parse", "HEAD:file.txt").decodeToString().trim()
            )
            val index = Files.list(repo.resolve(".git/objects/pack")).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".idx") }.findFirst()
                    .orElseThrow { AssertionError("gc did not create a pack index") }
            }
            val damaged = Files.readAllBytes(index)
            val count = readU32(damaged, 8 + 255 * 4).toInt()
            val crcStart = 8 + 256 * 4 + count * 20
            for (entry in 0 until count) {
                val position = crcStart + entry * 4
                damaged[position] = (damaged[position].toInt() xor 0x40).toByte()
            }
            val body = damaged.copyOfRange(0, damaged.size - 20)
            val resealed = body + Sha1.digest(body)
            makeWritable(index)
            Files.write(index, resealed)

            // Git ignores the CRC field for ordinary object access.
            assertContentEquals(payload, git(repo, "cat-file", "blob", id.name()))

            val store = NioFileStore(repo.resolve(".git"))
            val database = ObjectDatabase(store)
            assertContentEquals(payload, runUnderTest { database.readRaw(id).data })
            val strictRead = assertFailsWith<CorruptPackException> {
                runUnderTest { database.readRawStrict(id) }
            }
            assertTrue("CRC-32" in (strictRead.message ?: ""), strictRead.message)
            val verification = assertFailsWith<CorruptPackException> {
                runUnderTest { VerifyPackService(store).verify("objects/pack/${index.fileName}") }
            }
            assertTrue("CRC-32" in (verification.message ?: ""), verification.message)
        }
    }

    private fun initRepository(directory: Path) {
        git(directory, "init", "-q")
        git(directory, "config", "user.name", "Alice")
        git(directory, "config", "user.email", "alice@example.com")
    }

    private fun loosePath(repository: Path, id: ObjectId): Path {
        val name = id.name()
        return repository.resolve(".git/objects/${name.substring(0, 2)}/${name.substring(2)}")
    }

    private fun makeWritable(path: Path) {
        try {
            val permissions = Files.getPosixFilePermissions(path).toMutableSet()
            permissions.add(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            check(path.toFile().setWritable(true)) { "cannot make $path writable" }
        }
    }

    private fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private data class GitResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String
    )

    private fun git(
        directory: Path,
        vararg args: String,
        input: ByteArray? = null
    ): ByteArray {
        val result = runGit(directory, *args, input = input)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
        }
        return result.stdout
    }

    private fun runGit(
        directory: Path,
        vararg args: String,
        input: ByteArray? = null
    ): GitResult {
        val builder = ProcessBuilder(listOf("git") + args.toList())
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
        return GitResult(exitCode, stdout, stderr)
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-object-robust-")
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
        private val emptyGlobalConfig: Path =
            Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
                Files.writeString(it, "")
                it.toFile().deleteOnExit()
            }

        private fun requireGit() {
            val available = try {
                val process = ProcessBuilder("git", "--version")
                    .redirectErrorStream(true)
                    .start()
                process.inputStream.readBytes()
                process.waitFor() == 0
            } catch (_: Exception) {
                false
            }
            assumeTrue(available, "git CLI is not available")
        }
    }
}
