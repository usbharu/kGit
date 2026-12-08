package org.kgit.core.pack

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.repo.CountObjects
import org.kgit.core.repo.GcService
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.Reachability
import org.kgit.core.repo.Repository
import org.kgit.core.fs.NioFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * JVM interop for the Stage 4B writers and services: Git must accept kGit packs,
 * Git must still read a repository after kGit gc, and verify-pack metadata must
 * agree with Git for packs containing real delta chains.
 */
@MutationTest
class Stage4BPackInteropTest {
    @Test
    fun gitAcceptsKgitPackAndAllObjectsSurviveLooseRemoval() {
        requireGit()
        withTempDirectory { root ->
            val repoPath = createRepositoryWithHistory(root)
            val repository = JvmRepository.open(repoPath)
            val table = git(
                repoPath,
                "cat-file",
                "--batch-all-objects",
                "--batch-check=%(objectname) %(objecttype) %(objectsize)"
            )
            val objects = table.lineSequence().filter { it.isNotBlank() }.map { line ->
                val fields = line.split(' ')
                Triple(runUnderTest { ObjectId.fromString(fields[0]) }, fields[1], fields[2].toInt())
            }.toList()
            assertTrue(objects.size > 10)

            val result = runUnderTest {
                PackWriter(repository.objectDatabase, repository.gitDir)
                    .write(objects.map { it.first })
            }

            assertEquals(objects.size, result.objectCount)
            assertTrue(result.packSize > 32)
            val indexBytes = repository.gitDir.read(result.indexPath)
            val index = runUnderTest { PackIndex.parse(indexBytes) }
            assertEquals(result.packChecksum, index.packChecksum)
            val packBytes = repository.gitDir.read(result.packPath)
            assertContentEquals(
                result.packChecksum.toByteArray(),
                packBytes.copyOfRange(packBytes.size - 20, packBytes.size)
            )
            assertContentEquals(
                result.packChecksum.toByteArray(),
                Sha1.digest(packBytes, 0, packBytes.size - 20)
            )

            val verify = git(repoPath, "verify-pack", "-v", ".git/${result.indexPath}")
            assertTrue("non delta: ${objects.size} objects" in verify, verify)
            assertTrue(": ok" in verify, verify)

            for ((id, type, size) in objects) {
                val path = loosePath(repoPath, id)
                if (Files.isRegularFile(path)) Files.delete(path)
                assertEquals(type, git(repoPath, "cat-file", "-t", id.name()).trim())
                assertEquals(size, git(repoPath, "cat-file", "-s", id.name()).trim().toInt())
            }

            assertEquals(0, runGit(repoPath, "fsck", "--strict", "--no-dangling").exitCode)
            val after = git(
                repoPath,
                "cat-file",
                "--batch-all-objects",
                "--batch-check=%(objectname) %(objecttype) %(objectsize)"
            )
            assertEquals(
                objects.map { "${it.first.name()} ${it.second} ${it.third}" },
                after.lineSequence().filter { it.isNotBlank() }.toList()
            )
        }
    }

    @Test
    fun gitAcceptsKgitEmptyPack() {
        requireGit()
        withTempDirectory { root ->
            val repoPath = createRepositoryWithHistory(root)
            val repository = JvmRepository.open(repoPath)
            val result = runUnderTest {
                PackWriter(repository.objectDatabase, repository.gitDir).write(emptyList())
            }
            assertEquals(32, result.packSize)
            assertEquals(
                "029d08823bd8a8eab510ad6ac75c823cfd3ed31e",
                runUnderTest { result.packChecksum.name() }
            )
            val verify = runGit(repoPath, "verify-pack", "-v", ".git/${result.indexPath}")
            assertEquals(0, verify.exitCode, verify.stderr)
            assertTrue(": ok" in verify.stdoutText(), verify.stdoutText())
            assertEquals(0, runGit(repoPath, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun gcPacksStagedBlobPreservesIndexAndLeavesUnreachableLooseObjects() {
        requireGit()
        withTempDirectory { root ->
            val repoPath = createRepositoryWithHistory(root)
            Files.writeString(repoPath.resolve("staged.txt"), "staged but not committed\n")
            git(repoPath, "add", "staged.txt")
            val stagedId = git(repoPath, "rev-parse", ":staged.txt").trim()
            val unreachable = git(
                repoPath,
                "hash-object", "-w", "--stdin",
                input = "unreachable loose object\n".encodeToByteArray()
            ).trim()
            val stagedListBefore = git(repoPath, "ls-files", "-s")
            val statusBefore = git(repoPath, "status", "--porcelain")

            val repository = JvmRepository.open(repoPath)
            val countObjects = CountObjects(repository)
            val before = runUnderTest { countObjects.count() }
            val gc = GcService(repository)
            val result = runUnderTest { gc.gc() }
            assertTrue(result.packedObjects > 0)

            val packIndex = requireNotNull(result.packPath).removeSuffix(".pack") + ".idx"
            val stagedObjectId = ObjectId.fromString(stagedId)
            val pack = runUnderTest { PackFile.open(repository.gitDir, packIndex) }
            assertTrue(runUnderTest { pack.has(stagedObjectId) })
            assertEquals(stagedListBefore, git(repoPath, "ls-files", "-s"))
            assertEquals(statusBefore, git(repoPath, "status", "--porcelain"))
            assertTrue(Files.isRegularFile(loosePath(repoPath, ObjectId.fromString(unreachable))))
            assertTrue(before.count > result.looseAfter)

            val verifyIndex = requireNotNull(result.packPath).removeSuffix(".pack") + ".idx"
            val verify = git(repoPath, "verify-pack", "-v", ".git/$verifyIndex")
            assertTrue(": ok" in verify, verify)
            assertEquals(0, runGit(repoPath, "fsck", "--strict", "--no-dangling").exitCode)

            // Repeated gc is safe and does not delete the unreachable object.
            val secondGc = GcService(repository)
            val second = runUnderTest { secondGc.gc() }
            assertEquals(0, second.removedLoose)
            assertTrue(Files.isRegularFile(loosePath(repoPath, ObjectId.fromString(unreachable))))

            // Git's own gc still accepts the repository afterwards.
            val gitGc = runGit(repoPath, "gc", "--prune=now")
            assertEquals(0, gitGc.exitCode, gitGc.stderr)
            assertEquals(0, runGit(repoPath, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun gcWorksWhenTheRepositoryAlreadyHasPacks() {
        requireGit()
        withTempDirectory { root ->
            val repoPath = createRepositoryWithHistory(root)
            assertEquals(0, runGit(repoPath, "gc", "--prune=now").exitCode)
            val oldPack = singleIndex(repoPath)
            Files.writeString(repoPath.resolve("later.txt"), "later\n")
            git(repoPath, "add", "-A")
            git(repoPath, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "later")

            val repository = JvmRepository.open(repoPath)
            val gc = GcService(repository)
            val result = runUnderTest { gc.gc() }
            assertTrue(Files.isRegularFile(oldPack), "old packs must not be removed")
            assertEquals(0, runGit(repoPath, "fsck", "--strict", "--no-dangling").exitCode)
            assertTrue(Files.isRegularFile(repoPath.resolve(".git").resolve(requireNotNull(result.packPath))))
            assertEquals(
                git(repoPath, "rev-parse", "HEAD").trim(),
                runUnderTest { repository.headCommitId()?.name() }
            )
        }
    }

    @Test
    fun verifyPackMetadataMatchesGitForDeltaChains() {
        requireGit()
        withTempDirectory { root ->
            val repoPath = createRepositoryWithHistory(root)
            assertEquals(0, runGit(repoPath, "gc", "--aggressive", "--prune=now").exitCode)
            val index = singleIndex(repoPath)
            val repository = JvmRepository.open(repoPath)
            val verifyService = VerifyPackService(repository.gitDir)
            val result = runUnderTest {
                verifyService.verify("objects/pack/${index.fileName}")
            }
            val gitVerify = git(repoPath, "verify-pack", "-v", index.toString())
            val gitLines = gitVerify.lineSequence()
                .filter { it.isNotBlank() && !it.startsWith("non delta:") && !it.startsWith("chain length") && !it.endsWith(": ok") }
                .map { line ->
                    val fields = line.trim().split(Regex("\\s+"))
                    fields[0] to fields
                }
                .toMap()
            assertEquals(result.entries.size, gitLines.size)
            for (entry in result.entries) {
                val fields = gitLines[entry.id.name()] ?: error("git did not list ${entry.id.name()}")
                assertEquals(entry.type.label, fields[1])
                assertEquals(entry.compressedSize, fields[3].toLong())
                assertEquals(entry.offset, fields[4].toLong())
                if (entry.deltaDepth > 0) {
                    assertEquals(entry.deltaDepth, fields[5].toInt())
                    assertEquals(entry.baseId?.name(), fields[6])
                } else {
                    assertEquals(5, fields.size)
                    // For non-deltas Git's "size" column is the object size.
                    assertEquals(entry.size, fields[2].toLong())
                }
                assertEquals(
                    git(repoPath, "cat-file", "-s", entry.id.name()).trim().toLong(),
                    entry.size,
                    "resolved object size of ${entry.id.name()}"
                )
            }
            assertTrue(result.nonDeltaCount > 0)
            assertTrue(result.chainLengths.isNotEmpty())
        }
    }

    @Test
    fun reachabilityAfterGitGcEqualsThePackedObjectSetAndCountObjectsFieldsMatch() {
        requireGit()
        withTempDirectory { root ->
            val repoPath = createRepositoryWithHistory(root)
            assertEquals(0, runGit(repoPath, "gc", "--prune=now").exitCode)
            val repository = JvmRepository.open(repoPath)
            val reachability = Reachability(repository)
            val reachable = runUnderTest { reachability.collectAll() }
            val allObjects = git(
                repoPath,
                "cat-file", "--batch-all-objects", "--batch-check=%(objectname)"
            ).lineSequence().filter { it.isNotBlank() }
                .map { runUnderTest { ObjectId.fromString(it) } }.toSet()
            assertEquals(allObjects, reachable)

            val gitCounts = parseGitCounts(git(repoPath, "count-objects", "-v"))
            val countObjects = CountObjects(repository)
            val counts = runUnderTest { countObjects.count() }
            assertEquals(gitCounts.getValue("count").toLong(), counts.count)
            assertEquals(gitCounts.getValue("in-pack").toLong(), counts.inPack)
            assertEquals(gitCounts.getValue("packs").toInt(), counts.packs)
            assertEquals(gitCounts.getValue("prune-packable").toLong(), counts.prunePackable)
            assertEquals(gitCounts.getValue("size-pack").toLong(), counts.sizePackKiB)
            assertEquals(gitCounts.getValue("garbage").toLong(), counts.garbage)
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
            repeat(300) { append("line ").append(it).append(": quick brown fox\n") }
        }
        Files.writeString(repo.resolve("large.txt"), base)
        Files.writeString(repo.resolve("other.txt"), "other\n")
        git(repo, "add", "-A")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        for (round in 1..12) {
            val changed = buildString {
                repeat(300) {
                    if (it == round * 13 % 300) {
                        append("line ").append(it).append(": changed ").append(round).append('\n')
                    } else {
                        append("line ").append(it).append(": quick brown fox\n")
                    }
                }
            }
            Files.writeString(repo.resolve("large.txt"), changed)
            Files.writeString(repo.resolve("round-$round.txt"), "round $round\n")
            git(repo, "add", "-A")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "round $round")
        }
        git(repo, "tag", "-a", "v1", "-m", "release")
        git(repo, "checkout", "-q", "-b", "side", "HEAD~4")
        Files.writeString(repo.resolve("side.txt"), "side\n")
        git(repo, "add", "-A")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
        git(repo, "checkout", "-q", "main")
        return repo
    }

    private fun singleIndex(repo: Path): Path =
        Files.list(repo.resolve(".git/objects/pack")).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".idx") }.findFirst()
                .orElseThrow { AssertionError("no pack index found") }
        }

    private fun loosePath(repo: Path, id: ObjectId): Path {
        val name = id.name()
        return repo.resolve(".git/objects/${name.substring(0, 2)}/${name.substring(2)}")
    }

    private fun parseGitCounts(output: String): Map<String, String> =
        output.lineSequence()
            .filter { it.contains(':') }
            .associate { line ->
                val key = line.substringBefore(':').trim()
                key to line.substringAfter(':').trim()
            }

    private fun git(repo: Path, vararg args: String, input: ByteArray? = null): String =
        gitBytes(repo, *args, input = input).decodeToString()

    private fun gitBytes(repo: Path, vararg args: String, input: ByteArray? = null): ByteArray {
        val result = runGit(repo, *args, input = input)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdout
    }

    private data class GitRun(val exitCode: Int, val stdout: ByteArray, val stderr: String) {
        fun stdoutText(): String = stdout.decodeToString()
    }

    private fun runGit(
        repo: Path,
        vararg args: String,
        input: ByteArray? = null
    ): GitRun {
        val builder = ProcessBuilder(listOf("git") + args)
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
        return GitRun(process.waitFor(), stdout, stderr)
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
        val directory = Files.createTempDirectory("kgit-stage4b-")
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
