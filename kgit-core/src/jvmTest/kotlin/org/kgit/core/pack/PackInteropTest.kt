package org.kgit.core.pack

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.fs.NioFileStore
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * JVM-only interoperability tests that let the real Git CLI build packs with
 * delta chains, then verify that kGit reads every object and detects damaged
 * pack or index files without crashing.
 */
@MutationTest
class PackInteropTest {
    @Test
    fun readsEveryObjectFromAnAggressivelyGcPack() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            val head = git(repo, "rev-parse", "HEAD").trim()
            git(repo, "gc", "--aggressive", "--prune=now")

            val packDirectory = repo.resolve(".git/objects/pack")
            val indexes = Files.list(packDirectory).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".idx") }.toList()
            }
            assertTrue(indexes.isNotEmpty(), "git gc produced no pack index")
            assertNoLooseObjects(repo)

            val verifyPack = git(repo, "verify-pack", "-v", indexes.single().toString())
            val hasDelta = verifyPack.lineSequence().any { line ->
                val fields = line.trim().split(Regex("\\s+"))
                fields.size >= 7 && fields[5].toIntOrNull() != null
            }
            assertTrue(hasDelta, "fixture did not produce any delta object:\n$verifyPack")

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            val table = git(
                repo,
                "cat-file", "--batch-all-objects", "--batch-check=%(objectname) %(objecttype) %(objectsize)"
            )
            val objects = table.lineSequence().filter { it.isNotBlank() }.toList()
            assertTrue(objects.size > 20, "expected a non-trivial object set, was ${objects.size}")
            for (line in objects) {
                val fields = line.split(" ")
                val id = runUnderTest { ObjectId.fromString(fields[0]) }
                val type = fields[1]
                val size = fields[2].toInt()
                val raw = runUnderTest { database.readRaw(id) }
                assertEquals(type, raw.type.label, "type of ${id.name()}")
                assertEquals(size, raw.data.size, "size of ${id.name()}")
                assertContentEquals(
                    gitRaw(repo, type, id.name()),
                    raw.data,
                    "payload of ${id.name()}"
                )
                assertTrue(runUnderTest { database.has(id) })
            }

            // Full and abbreviated revision resolution both cover packed ids.
            assertEquals(
                head,
                runUnderTest { database.resolveAbbrev(head.substring(0, 7)).single().name() }
            )
        }
    }

    @Test
    fun readsObjectsFromMultiplePacks() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            val firstPacks = Files.list(repo.resolve(".git/objects/pack")).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".idx") }.count()
            }

            Files.writeString(repo.resolve("later.txt"), "later\n")
            git(repo, "add", "-A")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "later")
            git(repo, "repack", "-d")

            val indexes = Files.list(repo.resolve(".git/objects/pack")).use { stream ->
                stream.filter { it.fileName.toString().endsWith(".idx") }.toList()
            }
            assertTrue(indexes.size >= 2, "expected multiple packs, found ${indexes.size}")
            assertTrue(firstPacks >= 1)

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            assertTrue(runUnderTest { database.packRegistry.packCount() } >= 2)
            val table = git(
                repo,
                "cat-file", "--batch-all-objects", "--batch-check=%(objectname) %(objecttype) %(objectsize)"
            )
            for (line in table.lineSequence().filter { it.isNotBlank() }) {
                val fields = line.split(" ")
                val id = runUnderTest { ObjectId.fromString(fields[0]) }
                val raw = runUnderTest { database.readRaw(id) }
                assertEquals(fields[1], raw.type.label)
                assertEquals(fields[2].toInt(), raw.data.size)
            }
            val head = git(repo, "rev-parse", "HEAD").trim()
            assertEquals(
                head,
                runUnderTest { database.resolveAbbrev(head.substring(0, 8)).single().name() }
            )
        }
    }

    @Test
    fun readsPacksWithNonStandardBaseNamesThatGitAlsoReads() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            val index = singleIndex(repo)
            val pack = index.resolveSibling(
                index.fileName.toString().removeSuffix(".idx") + ".pack"
            )
            val customIndex = index.resolveSibling("custom.idx")
            val customPack = index.resolveSibling("custom.pack")
            Files.move(index, customIndex)
            Files.move(pack, customPack)

            val head = git(repo, "rev-parse", "HEAD").trim()
            assertTrue(git(repo, "cat-file", "-p", head).isNotEmpty())

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            val id = runUnderTest { ObjectId.fromString(head) }
            assertTrue(runUnderTest { database.has(id) })
            assertEquals(head, runUnderTest { database.readRaw(id).id.name() })
            assertEquals(
                listOf("objects/pack/custom.pack"),
                runUnderTest { database.packRegistry.packPaths() }
            )
            assertEquals(
                head,
                runUnderTest { database.resolveAbbrev(head.substring(0, 8)).single().name() }
            )
        }
    }

    @Test
    fun unrelatedDamagedPackDoesNotBlockHealthyObjects() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            val head = ObjectId.fromString(git(repo, "rev-parse", "HEAD").trim())

            val damagedPayload = "only inside the damaged pack\n".encodeToByteArray()
            val damagedId = PackTestData.objectId(ObjectType.BLOB, damagedPayload)
            val fixture = PackBuilder().apply {
                addBase(ObjectType.BLOB, damagedPayload)
            }.build()
            val damagedPack = fixture.pack.copyOf()
            damagedPack[damagedPack.size - 1] =
                (damagedPack[damagedPack.size - 1].toInt() xor 1).toByte()
            val packDirectory = repo.resolve(".git/objects/pack")
            Files.write(packDirectory.resolve("pack-damaged.pack"), damagedPack)
            Files.write(packDirectory.resolve("pack-damaged.idx"), fixture.index)

            val store = NioFileStore(repo.resolve(".git"))
            val database = ObjectDatabase(store)
            assertTrue(runUnderTest { database.has(head) })
            assertEquals(head.name(), runUnderTest { database.readRaw(head).id.name() })
            assertTrue(
                runUnderTest { database.packRegistry.diagnostics() }
                    .single().message.contains("checksum")
            )

            val failure = assertFailsWith<CorruptPackException> {
                runUnderTest { database.readRaw(damagedId) }
            }
            assertTrue("damaged pack" in (failure.message ?: ""), failure.message)

            // Git continues to read the repository too, so the fixture models
            // the interoperability case rather than a kGit-only state.
            assertTrue(git(repo, "cat-file", "-p", head.name()).isNotEmpty())
        }
    }

    @Test
    fun reportsCorruptPackTrailerWithoutCrashing() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            val index = singleIndex(repo)
            val pack = index.resolveSibling(index.fileName.toString().removeSuffix(".idx") + ".pack")
            val bytes = Files.readAllBytes(pack)
            assertTrue(bytes.size > 100)
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
            pack.toFile().setWritable(true)
            Files.write(pack, bytes)

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            val head = ObjectId.fromString(git(repo, "rev-parse", "HEAD").trim())
            val failure = assertFailsWith<CorruptPackException> {
                runUnderTest { database.has(head) }
            }
            assertTrue("checksum" in (failure.message ?: ""), failure.message)
        }
    }

    @Test
    fun reportsTruncatedIndexAndBadIndexChecksum() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            val index = singleIndex(repo)
            val original = Files.readAllBytes(index)
            index.toFile().setWritable(true)
            Files.write(index, original.copyOfRange(0, original.size - 8))

            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            val head = ObjectId.fromString(git(repo, "rev-parse", "HEAD").trim())
            assertFailsWith<CorruptPackException> {
                runUnderTest { database.has(head) }
            }

            val changed = original.copyOf()
            changed[changed.size - 1] = (changed[changed.size - 1].toInt() xor 1).toByte()
            Files.write(index, changed)
            val fresh = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            val failure = assertFailsWith<CorruptPackException> {
                runUnderTest { fresh.has(head) }
            }
            assertTrue("checksum" in (failure.message ?: ""), failure.message)
        }
    }

    @Test
    fun readsLooseObjectsAlongsidePacks() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            // Add a loose object after gc; the packed history stays packed.
            val content = "loose base added after gc\n".encodeToByteArray()
            val loose = gitBytes(repo, "hash-object", "-w", "--stdin", input = content)
            val id = runUnderTest { ObjectId.fromString(loose.decodeToString().trim()) }
            val database = ObjectDatabase(NioFileStore(repo.resolve(".git")))
            assertContentEquals(content, runUnderTest { database.readRaw(id).data })
        }
    }

    @Test
    fun packIndexOffsetsAgreeWithGitShowIndex() {
        requireGit()
        withTempDirectory { root ->
            val repo = createRepositoryWithHistory(root)
            git(repo, "gc", "--aggressive", "--prune=now")
            val index = singleIndex(repo)
            val indexBytes = Files.readAllBytes(index)
            val parsed = runUnderTest { PackIndex.parse(indexBytes) }
            val expected = git(repo, "show-index", inputPath = index)
                .lineSequence()
                .filter { it.isNotBlank() }
                .associate { line ->
                    val fields = line.trim().split(" ")
                    fields[1] to fields[0].toLong()
                }
            assertEquals(expected.size, runUnderTest { parsed.objectCount })
            for (entry in runUnderTest { parsed.entries }) {
                assertEquals(
                    expected[entry.id.name()],
                    entry.offset,
                    "offset of ${entry.id.name()}"
                )
                assertEquals(entry.offset, runUnderTest { parsed.offsetOf(entry.id) })
            }
        }
    }

    private fun createRepositoryWithHistory(root: Path): Path {
        val repo = root.resolve("repo")
        Files.createDirectories(repo)
        git(repo, "init", "-q", "-b", "main")
        git(repo, "config", "user.name", "Alice")
        git(repo, "config", "user.email", "alice@example.com")
        git(repo, "config", "commit.gpgsign", "false")

        val base = buildString {
            repeat(400) { append("line ").append(it).append(": the quick brown fox\n") }
        }
        Files.writeString(repo.resolve("large.txt"), base)
        Files.writeString(repo.resolve("other.txt"), "other\n")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "initial")

        for (round in 1..20) {
            val changed = buildString {
                repeat(400) {
                    if (it == round * 7 % 400) {
                        append("line ").append(it).append(": changed in round ").append(round).append('\n')
                    } else {
                        append("line ").append(it).append(": the quick brown fox\n")
                    }
                }
            }
            Files.writeString(repo.resolve("large.txt"), changed)
            Files.writeString(repo.resolve("file-$round.txt"), "round $round\n")
            git(repo, "add", "-A")
            git(repo, "commit", "-q", "-m", "round $round")
        }
        git(repo, "tag", "-a", "v1", "-m", "release")
        return repo
    }

    private fun singleIndex(repo: Path): Path =
        Files.list(repo.resolve(".git/objects/pack")).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".idx") }.findFirst()
                .orElseThrow { AssertionError("no pack index found") }
        }

    private fun assertNoLooseObjects(repo: Path) {
        val objects = repo.resolve(".git/objects")
        val loose = Files.walk(objects).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .filter { path ->
                    val relative = objects.relativize(path).toString().replace('\\', '/')
                    relative.length == 41 && relative[2] == '/' &&
                        relative.substring(0, 2).all { it in '0'..'9' || it in 'a'..'f' }
                }
                .count()
        }
        assertEquals(0L, loose, "expected only packs to remain after git gc")
    }

    private fun gitRaw(repo: Path, type: String, id: String): ByteArray =
        gitBytes(repo, "cat-file", type, id)

    private fun git(repo: Path, vararg args: String): String =
        gitBytes(repo, *args).decodeToString()

    private fun git(repo: Path, vararg args: String, inputPath: Path): String {
        val command = listOf("git") + args.toList()
        val builder = ProcessBuilder(command)
        builder.directory(repo.toFile())
        builder.redirectInput(inputPath.toFile())
        builder.environment().apply {
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", emptyGlobalConfig.toString())
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_PAGER", "cat")
        }
        val process = builder.start()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { stderr }
        return stdout.decodeToString()
    }

    private fun gitBytes(repo: Path, vararg args: String, input: ByteArray? = null): ByteArray {
        val builder = ProcessBuilder(listOf("git") + args.toList())
        builder.directory(repo.toFile())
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
        check(exitCode == 0) {
            "git ${args.joinToString(" ")} failed ($exitCode): $stderr"
        }
        return stdout
    }

    private fun requireGit() {
        val available = try {
            val process = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor() == 0
        } catch (_: Exception) {
            false
        }
        assumeTrue(available, "git CLI is not available")
    }

    private fun <T> withTempDirectory(block: (Path) -> T): T {
        val directory = Files.createTempDirectory("kgit-pack-interop-")
        try {
            return block(directory)
        } finally {
            if (Files.exists(directory)) {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }
        }
    }

    private companion object {
        val emptyGlobalConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
            Files.writeString(it, "")
            it.toFile().deleteOnExit()
        }
    }
}
