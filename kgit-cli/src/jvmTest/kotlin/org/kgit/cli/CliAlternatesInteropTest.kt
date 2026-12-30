package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interoperability for repositories created by `git clone --shared`.
 *
 * Such a clone keeps its objects in the source repository and records it in
 * `.git/objects/info/alternates`. kGit must read that directory transparently
 * for log, status, cat-file, gc and clone, while never modifying the source.
 */
@MutationTest
class CliAlternatesInteropTest {
    @Test
    fun kgitReadsGcAndClonesAGitSharedClone() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, "hello.txt", "hello\n", "first")
            commitFile(source, "hello.txt", "hello\nworld\n", "second")

            val shared = root.resolve("shared")
            git(root, "clone", "-q", "--shared", source.toString(), shared.toString())
            assertTrue(
                Files.isRegularFile(shared.resolve(".git/objects/info/alternates")),
                "git clone --shared did not create an alternates file"
            )
            val sourceObjects = looseObjectNames(source.resolve(".git/objects"))

            val log = kgOk(shared, "log", "--oneline")
            assertEquals(2, log.stdoutText().trim().lines().size, log.stdoutText())
            assertTrue(log.stdoutText().contains("second"), log.stdoutText())
            assertEquals("", kgOk(shared, "status", "--porcelain").stdoutText())

            val catFile = kgOk(shared, "cat-file", "-p", "HEAD")
            assertTrue(catFile.stdoutText().contains("second"), catFile.stdoutText())

            val gc = kgOk(shared, "gc")
            assertTrue(gc.stderr.contains("Packed"), gc.stderr)
            assertEquals("", gc.stdoutText())
            assertEquals(0, runGit(shared, "fsck", "--strict", "--no-progress").exitCode)
            assertEquals(
                sourceObjects,
                looseObjectNames(source.resolve(".git/objects")),
                "kGit must not delete objects from the alternate"
            )

            // Cloning the shared repository must copy the objects it reads from
            // the alternate, not just the (almost empty) target object database.
            val copy = root.resolve("copy")
            kgOk(root, "clone", shared.toString(), copy.toString())
            assertEquals(2, kgOk(copy, "log", "--oneline").stdoutText().trim().lines().size)
            assertEquals("", kgOk(copy, "status", "--porcelain").stdoutText())
            assertEquals(0, runGit(copy, "fsck", "--strict", "--no-progress").exitCode)
            val copyAlternates = copy.resolve(".git/objects/info/alternates")
            assertTrue(
                !Files.exists(copyAlternates) ||
                    Files.readString(copyAlternates).isBlank(),
                "kGit clone must not depend on the source's alternates"
            )
            assertEquals(
                sourceObjects,
                looseObjectNames(source.resolve(".git/objects")),
                "kGit clone must not modify the source"
            )
        }
    }

    private fun kgOk(repo: Path, vararg args: String): CliResult {
        val result = runKg(repo, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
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
}
