package org.kgit.core.storage

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.pack.PackBuilder
import org.kgit.core.pack.PackTestData
import org.kgit.core.repo.GcService
import org.kgit.core.repo.JvmRepository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * JVM interop for `objects/info/alternates`.
 *
 * Git uses alternate object directories for `git clone --shared`, so a repository
 * created that way must be fully readable, gc-able and clone-able through kGit
 * without copying or modifying the source repository's objects.
 */
@MutationTest
class AlternatesInteropTest {
    @Test
    fun readsLooseObjectsFromAGitSharedClone() {
        requireGit()
        withTempDirectory { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, "one.txt", "one\n", "first")
            commitFile(source, "two.txt", "two\n", "second")
            val shared = root.resolve("shared")
            git(root, "clone", "-q", "--shared", source.toString(), shared.toString())

            assertTrue(
                Files.isRegularFile(shared.resolve(".git/objects/info/alternates")),
                "git clone --shared did not create an alternates file"
            )
            val repository = runUnderTest { JvmRepository.open(shared) }
            assertEquals(1, runUnderTest { repository.alternateObjectDirectories.size })
            assertTrue(runUnderTest { repository.alternateObjectDiagnostics.isEmpty() })

            val head = requireNotNull(runUnderTest { repository.headCommitId() })
            val commit = runUnderTest { repository.objectDatabase.readRaw(head) }
            assertEquals(ObjectType.COMMIT, commit.type)
            assertContentEquals(gitBytes(shared, "cat-file", "commit", head.name()), commit.data)

            val treeId = ObjectId.fromString(
                git(shared, "rev-parse", "HEAD^{tree}").trim()
            )
            assertEquals(ObjectType.TREE, runUnderTest { repository.objectDatabase.readRaw(treeId).type })
            assertTrue(runUnderTest { repository.objectDatabase.has(treeId) })
            assertEquals(
                listOf(head),
                runUnderTest { repository.objectDatabase.resolveAbbrev(head.name().substring(0, 10)) }
            )

            val status = runUnderTest { repository.indexFile.read() }
            assertTrue(status.entries.isNotEmpty(), "clone should have an index")
            assertTrue(
                status.entries.all { runUnderTest { repository.objectDatabase.has(it.objectId) } },
                "every indexed object must resolve through the alternate"
            )
        }
    }

    @Test
    fun readsAPackedSourceThroughAlternates() {
        requireGit()
        withTempDirectory { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, "one.txt", "one\n", "first")
            commitFile(source, "two.txt", "two\n", "second")
            // Git's pack names are arbitrary and its delta chains exercise the
            // regular pack reader through the alternate directory.
            git(source, "gc", "--aggressive", "--prune=now")

            val shared = root.resolve("shared")
            git(root, "clone", "-q", "--shared", source.toString(), shared.toString())
            val repository = runUnderTest { JvmRepository.open(shared) }
            assertEquals(1, runUnderTest { repository.alternateObjectDirectories.size })
            assertTrue(runUnderTest { repository.alternateObjectDiagnostics.isEmpty() })

            val head = requireNotNull(runUnderTest { repository.headCommitId() })
            assertEquals(ObjectType.COMMIT, runUnderTest { repository.objectDatabase.readRaw(head).type })
            val treeId = ObjectId.fromString(
                git(shared, "rev-parse", "HEAD^{tree}").trim()
            )
            assertTrue(runUnderTest { repository.objectDatabase.has(treeId) })
            val packPaths = runUnderTest { repository.objectDatabase.packRegistry.packPaths() }
            assertTrue(
                packPaths.any {
                    it.contains("/objects/pack/pack-") && it.endsWith(".pack")
                },
                packPaths.joinToString("\n")
            )
            assertTrue(
                runUnderTest {
                    repository.objectDatabase.resolveAbbrev(head.name().substring(0, 8))
                }.contains(head)
            )
        }
    }

    @Test
    fun readsPackedAlternateObjectsAndIgnoresPackMetadata() {
        withTempDirectory { root ->
            val sourceObjects = root.resolve("source/.git/objects")
            Files.createDirectories(sourceObjects.resolve("pack"))

            val base = "delta base in the primary database\n".encodeToByteArray()
            val result = "delta result stored only in the alternate pack\n".encodeToByteArray()
            val baseId = PackTestData.objectId(ObjectType.BLOB, base)
            val resultId = PackTestData.objectId(ObjectType.BLOB, result)
            val fixture = PackBuilder().apply {
                addRefDeltaById(baseId, ObjectType.BLOB, base.size, result)
            }.build()
            Files.write(sourceObjects.resolve("pack/alternate-custom.pack"), fixture.pack)
            Files.write(sourceObjects.resolve("pack/alternate-custom.idx"), fixture.index)
            for (name in listOf(
                "alternate-custom.keep",
                "alternate-custom.rev",
                "alternate-custom.bitmap",
                "alternate-custom.mtimes",
                "multi-pack-index"
            )) {
                Files.write(sourceObjects.resolve("pack/$name"), ByteArray(4))
            }

            val workTree = root.resolve("target")
            Files.createDirectories(workTree)
            val initial = JvmRepository.init(workTree)
            assertEquals(baseId, initial.objectDatabase.insert(ObjectType.BLOB, base))
            writeAlternates(workTree, sourceObjects)

            val repository = runUnderTest { JvmRepository.open(workTree) }
            assertEquals(1, runUnderTest { repository.alternateObjectDirectories.size })
            assertTrue(runUnderTest { repository.alternateObjectDiagnostics.isEmpty() })
            assertContentEquals(base, runUnderTest { repository.objectDatabase.readRaw(baseId).data })
            assertContentEquals(result, runUnderTest { repository.objectDatabase.readRaw(resultId).data })
            assertEquals(1, runUnderTest { repository.objectDatabase.packRegistry.packCount() })
            assertEquals(
                listOf(
                    "${sourceObjects.toRealPath()}/pack/alternate-custom.pack"
                        .replace('\\', '/')
                ),
                runUnderTest { repository.objectDatabase.packRegistry.packPaths() }
                    .map { it.replace('\\', '/') }
            )
            assertEquals(
                listOf(resultId),
                runUnderTest { repository.objectDatabase.resolveAbbrev(resultId.name().substring(0, 10)) }
            )
        }
    }

    @Test
    fun resolvesCQuotedAlternatePathsLikeGit() {
        requireGit()
        withTempDirectory { root ->
            val sourceRoot = root.resolve("source \"quoted\" back\\slash")
            val sourceObjects = sourceRoot.resolve("objects")
            val payload = "quoted alternate\n".encodeToByteArray()
            val id = writeLooseObject(sourceObjects, ObjectType.BLOB, payload)

            val workTree = root.resolve("target")
            Files.createDirectories(workTree)
            JvmRepository.init(workTree)
            val info = workTree.resolve(".git/objects/info")
            Files.createDirectories(info)
            Files.writeString(
                info.resolve("alternates"),
                cQuote(sourceObjects.toAbsolutePath().toString()) + "\n"
            )

            val repository = runUnderTest { JvmRepository.open(workTree) }
            assertTrue(runUnderTest { repository.alternateObjectDiagnostics.isEmpty() })
            assertEquals(1, runUnderTest { repository.alternateObjectDirectories.size })
            assertContentEquals(payload, runUnderTest { repository.objectDatabase.readRaw(id).data })
            assertEquals(
                "blob\n",
                git(workTree, "cat-file", "-t", id.name()),
                "Git must decode the same C-quoted alternates line"
            )
        }
    }

    @Test
    fun resolvesRelativePathsAgainstTheObjectDirectory() {
        withTempDirectory { root ->
            val sourceObjects = root.resolve("source/.git/objects")
            val payload = "relative alternate\n".encodeToByteArray()
            val id = writeLooseObject(sourceObjects, ObjectType.BLOB, payload)

            val workTree = root.resolve("target")
            Files.createDirectories(workTree)
            JvmRepository.init(workTree)
            val targetObjects = workTree.resolve(".git/objects")
            val relative = targetObjects.relativize(sourceObjects).joinToString("/")
            assertTrue(relative.startsWith(".."))
            Files.createDirectories(targetObjects.resolve("info"))
            Files.writeString(
                targetObjects.resolve("info/alternates"),
                "# a relative path is resolved against objects/, like Git\n$relative\n"
            )

            val repository = runUnderTest { JvmRepository.open(workTree) }
            assertTrue(runUnderTest { repository.alternateObjectDiagnostics.isEmpty() })
            assertContentEquals(payload, runUnderTest { repository.objectDatabase.readRaw(id).data })
        }
    }

    @Test
    fun resolvesDotDotAfterASymbolicLinkLikeTheFilesystem() {
        withTempDirectory { root ->
            val realNested = root.resolve("real/nested")
            val realObjects = root.resolve("real/objects")
            Files.createDirectories(realNested)
            val payload = "symlinked alternate path\n".encodeToByteArray()
            val id = writeLooseObject(realObjects, ObjectType.BLOB, payload)

            val alias = root.resolve("alias")
            try {
                Files.createSymbolicLink(alias, realNested)
            } catch (exception: Exception) {
                assumeTrue(false, "symbolic links are unavailable: ${exception.message}")
            }

            val workTree = root.resolve("target")
            Files.createDirectories(workTree)
            JvmRepository.init(workTree)
            // `alias/..` means the parent of the link target, not root/.
            val alternate = alias.resolve("..").resolve("objects")
            writeAlternates(workTree, alternate)

            val repository = runUnderTest { JvmRepository.open(workTree) }
            assertTrue(runUnderTest { repository.alternateObjectDiagnostics.isEmpty() })
            assertContentEquals(payload, runUnderTest { repository.objectDatabase.readRaw(id).data })
        }
    }

    @Test
    fun nestedAlternatesHandleCyclesAndBrokenEntries() {
        withTempDirectory { root ->
            val alternateA = root.resolve("alternate-a")
            val alternateB = root.resolve("alternate-b")
            Files.createDirectories(alternateA.resolve("info"))
            Files.createDirectories(alternateB.resolve("info"))

            val payload = "reachable through two alternates\n".encodeToByteArray()
            val id = writeLooseObject(alternateB, ObjectType.BLOB, payload)

            // A points at B and back at the primary object directory. B points
            // back at A. Neither loop may prevent the object from being read.
            Files.writeString(
                alternateA.resolve("info/alternates"),
                "${alternateB.toAbsolutePath()}\n" +
                    "${root.resolve("target/.git/objects").toAbsolutePath()}\n"
            )
            Files.writeString(
                alternateB.resolve("info/alternates"),
                "${alternateA.toAbsolutePath()}\n"
            )

            val workTree = root.resolve("target")
            Files.createDirectories(workTree)
            JvmRepository.init(workTree)
            val missing = root.resolve("does-not-exist/.git/objects")
            writeAlternates(
                workTree,
                alternateA,
                missing,
                root.resolve("invalid")
            )
            // A NUL byte makes a line invalid but must not break the other lines.
            Files.write(
                workTree.resolve(".git/objects/info/alternates"),
                Files.readAllBytes(workTree.resolve(".git/objects/info/alternates")) +
                    byteArrayOf('x'.code.toByte(), 0, '\n'.code.toByte())
            )

            val repository = runUnderTest { JvmRepository.open(workTree) }
            assertContentEquals(payload, runUnderTest { repository.objectDatabase.readRaw(id).data })
            assertEquals(2, runUnderTest { repository.alternateObjectDirectories.size })
            val diagnostics = runUnderTest { repository.alternateObjectDiagnostics }
            assertTrue(
                diagnostics.any { "missing or unreadable" in it },
                diagnostics.joinToString("\n")
            )
            assertTrue(
                diagnostics.any { "invalid alternate path" in it },
                diagnostics.joinToString("\n")
            )
        }
    }

    @Test
    fun stopsAtTheAlternateDepthLimit() {
        withTempDirectory { root ->
            val levelPayload = "deep alternate object\n".encodeToByteArray()
            val levelObjectId = writeLooseObject(
                root.resolve("level-5"),
                ObjectType.BLOB,
                levelPayload
            )
            val tooDeepId = writeLooseObject(
                root.resolve("level-6"),
                ObjectType.BLOB,
                "unreachable depth\n".encodeToByteArray()
            )
            for (level in 1..6) {
                val directory = root.resolve("level-$level")
                Files.createDirectories(directory.resolve("info"))
                if (level < 6) {
                    Files.writeString(
                        directory.resolve("info/alternates"),
                        "${root.resolve("level-${level + 1}").toAbsolutePath()}\n"
                    )
                }
            }

            val workTree = root.resolve("target")
            Files.createDirectories(workTree)
            JvmRepository.init(workTree)
            writeAlternates(workTree, root.resolve("level-1"))

            val repository = runUnderTest { JvmRepository.open(workTree) }
            assertContentEquals(
                levelPayload,
                runUnderTest { repository.objectDatabase.readRaw(levelObjectId).data }
            )
            assertFalse(runUnderTest { repository.objectDatabase.has(tooDeepId) })
            val diagnostics = runUnderTest { repository.alternateObjectDiagnostics }
            assertTrue(
                diagnostics.any { "maximum depth" in it },
                diagnostics.joinToString("\n")
            )
        }
    }

    @Test
    fun gcPacksAlternateOnlyObjectsWithoutDeletingTheAlternate() {
        requireGit()
        withTempDirectory { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, "one.txt", "one\n", "first")
            commitFile(source, "two.txt", "two\n", "second")
            val shared = root.resolve("shared")
            git(root, "clone", "-q", "--shared", source.toString(), shared.toString())
            val sourceObjects = source.resolve(".git/objects")
            val looseBefore = looseObjectNames(sourceObjects)

            val repository = runUnderTest { JvmRepository.open(shared) }
            val result = runUnderTest { GcService(repository).gc() }
            assertTrue(result.reachableObjects > 0, "gc should see the shared history")
            assertTrue(
                result.warnings.any { "alternate object directories are read-only" in it },
                result.warnings.joinToString("\n")
            )
            assertEquals(
                looseBefore,
                looseObjectNames(sourceObjects),
                "gc must never delete objects from the alternate"
            )

            // Once gc has packed every reachable object, the repository must be
            // self-contained even without its alternates file.
            val alternates = shared.resolve(".git/objects/info/alternates")
            Files.move(alternates, alternates.resolveSibling("alternates.off"))
            val reopened = runUnderTest { JvmRepository.open(shared) }
            assertTrue(runUnderTest { reopened.alternateObjectDirectories.isEmpty() })
            val head = requireNotNull(runUnderTest { reopened.headCommitId() })
            assertEquals(ObjectType.COMMIT, runUnderTest { reopened.objectDatabase.readRaw(head).type })
            assertEquals(0, runGit(shared, "fsck", "--strict", "--no-progress").exitCode)
            assertEquals(looseBefore, looseObjectNames(sourceObjects))
        }
    }

    private fun cQuote(path: String): String = buildString {
        append('"')
        for (character in path) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                ' ' -> append("\\040")
                else -> append(character)
            }
        }
        append('"')
    }

    private fun writeAlternates(workTree: Path, vararg objectDirectories: Path) {
        val info = workTree.resolve(".git/objects/info")
        Files.createDirectories(info)
        Files.writeString(
            info.resolve("alternates"),
            objectDirectories.joinToString("\n") { it.toAbsolutePath().toString() } + "\n"
        )
    }

    private fun writeLooseObject(
        objects: Path,
        type: ObjectType,
        payload: ByteArray
    ): ObjectId {
        val header = "${type.label} ${payload.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, payload))
        val path = objects.resolve("${id.name().substring(0, 2)}/${id.name().substring(2)}")
        Files.createDirectories(path.parent)
        Files.write(path, Zlib.deflate(header + payload))
        return id
    }

    private fun looseObjectNames(objects: Path): List<String> {
        if (!Files.isDirectory(objects)) return emptyList()
        Files.walk(objects).use { stream ->
            return stream.filter { Files.isRegularFile(it) }
                .map { objects.relativize(it).joinToString("/") }
                .filter { name ->
                    val parts = name.split('/')
                    parts.size == 2 && parts[0].length == 2 &&
                        parts[0].all { it in "0123456789abcdef" }
                }
                .sorted()
                .toList()
        }
    }

    private fun initGitRepository(directory: Path) {
        Files.createDirectories(directory)
        git(directory, "init", "-q", "-b", "main")
        git(directory, "config", "user.name", "Alice")
        git(directory, "config", "user.email", "alice@example.com")
    }

    private fun commitFile(
        directory: Path,
        fileName: String,
        contents: String,
        message: String
    ) {
        Files.writeString(directory.resolve(fileName), contents)
        git(directory, "add", fileName)
        git(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

    private fun git(directory: Path, vararg args: String): String =
        gitBytes(directory, *args).decodeToString()

    private fun gitBytes(directory: Path, vararg args: String): ByteArray {
        val result = runGit(directory, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdout
    }

    private data class GitRun(
        val exitCode: Int,
        val stdout: ByteArray,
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
        val directory = Files.createTempDirectory("kgit-alternates-").toRealPath()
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
