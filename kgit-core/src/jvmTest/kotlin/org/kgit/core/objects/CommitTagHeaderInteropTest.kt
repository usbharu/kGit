package org.kgit.core.objects

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectType
import org.kgit.core.repo.FsckOptions
import org.kgit.core.repo.FsckService
import org.kgit.core.repo.JvmRepository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

@MutationTest
class CommitTagHeaderInteropTest {
    @Test
    fun gitAcceptableDuplicateAndPreTaggerHeadersParseAndRoundTrip() {
        requireGit()
        withTempDirectory { workTree ->
            val repository = runUnderTest { JvmRepository.init(workTree) }
            val objects = repository.objectDatabase
            val blobId = runUnderTest {
                objects.insert(ObjectType.BLOB, "content\n".encodeToByteArray())
            }
            val treePayload = buildString {
                append("100644 file.txt")
            }.encodeToByteArray() + byteArrayOf(0) + blobId.toByteArray()
            val treeId = runUnderTest { objects.insert(ObjectType.TREE, treePayload) }
            val identity = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 0)
            val secondIdentity = PersonIdent("Bob", "bob@example.com", 1_700_000_100, 0)

            val commitPayload = buildString {
                append("tree ${treeId.name()}\n")
                append("author ${identity.toGitString()}\n")
                append("committer ${identity.toGitString()}\n")
                append("encoding UTF-8\n")
                append("encoding ISO-8859-1\n")
                append("\n")
                append("message\n")
            }.encodeToByteArray()
            val commitId = runUnderTest { objects.insert(ObjectType.COMMIT, commitPayload) }
            val commit = runUnderTest { objects.read(commitId) } as Commit
            assertContentEquals(commitPayload, runUnderTest { commit.encode() })

            val duplicateTaggerPayload = buildString {
                append("object ${commitId.name()}\n")
                append("type commit\n")
                append("tag v1\n")
                append("tagger ${identity.toGitString()}\n")
                append("tagger ${secondIdentity.toGitString()}\n")
                append("\n")
                append("duplicate tagger\n")
            }.encodeToByteArray()
            val duplicateTaggerId = runUnderTest {
                objects.insert(ObjectType.TAG, duplicateTaggerPayload)
            }
            val duplicateTagger = runUnderTest { objects.read(duplicateTaggerId) } as Tag
            assertContentEquals(duplicateTaggerPayload, runUnderTest { duplicateTagger.encode() })
            assertEquals(secondIdentity, duplicateTagger.tagger)

            val unknownBeforeTaggerPayload = buildString {
                append("object ${commitId.name()}\n")
                append("type commit\n")
                append("tag v2\n")
                append("custom-header value\n")
                append("tagger ${identity.toGitString()}\n")
                append("\n")
                append("unknown header before tagger\n")
            }.encodeToByteArray()
            val unknownBeforeTaggerId = runUnderTest {
                objects.insert(ObjectType.TAG, unknownBeforeTaggerPayload)
            }
            val unknownTag = runUnderTest { objects.read(unknownBeforeTaggerId) } as Tag
            assertContentEquals(unknownBeforeTaggerPayload, runUnderTest { unknownTag.encode() })
            assertEquals(identity, unknownTag.tagger)

            val fsck = runUnderTest { FsckService(repository).check(FsckOptions()) }
            assertEquals(0, fsck.exitCode, fsck.stderr.joinToString("\n"))
            val gitRun = runGit(workTree, "fsck", "--strict", "--no-progress")
            assertEquals(0, gitRun.exitCode, gitRun.stdout + gitRun.stderr)
        }
    }

    private data class GitRun(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    private fun runGit(directory: Path, vararg args: String): GitRun {
        val builder = ProcessBuilder(listOf("git") + args)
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
        process.outputStream.close()
        val stdout = process.inputStream.readBytes().decodeToString()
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
        val directory = Files.createTempDirectory("kgit-commit-tag-headers-").toRealPath()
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
