package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

/**
 * Interoperability for repositories produced by `git clone --depth=1`.
 *
 * A shallow clone has a `.git/shallow` boundary and omits every parent beyond
 * it. kGit must not treat those absent parents as corruption in log, gc or a
 * subsequent clone, and the result must remain valid for Git as well.
 */
@MutationTest
class CliShallowInteropTest {
    @Test
    fun kgitReadsGcAndClonesADepthOneRepository() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, "app.txt", "one\n", "first")
            commitFile(source, "app.txt", "one\ntwo\n", "second")
            commitFile(source, "app.txt", "one\ntwo\nthree\n", "third")

            val shallow = root.resolve("shallow")
            git(
                root,
                "clone", "-q", "--depth=1",
                source.toUri().toString(),
                shallow.toString()
            )
            val shallowFile = shallow.resolve(".git/shallow")
            assertTrue(Files.isRegularFile(shallowFile), "git did not create .git/shallow")
            val boundary = Files.readString(shallowFile).trim()
            assertEquals(git(shallow, "rev-parse", "HEAD").trim(), boundary)
            assertEquals("1", git(shallow, "rev-list", "--count", "HEAD").trim())

            // log: exactly the boundary commit, never its absent parent.
            val log = kgOk(shallow, "log", "--oneline")
            assertEquals(1, log.stdoutText().trim().lines().size, log.stdoutText())
            assertTrue(log.stdoutText().contains("third"), log.stdoutText())

            // status and diff work against the shallow working tree/index.
            assertEquals("", kgOk(shallow, "status", "--porcelain").stdoutText())
            Files.writeString(shallow.resolve("app.txt"), "one\ntwo\nthree\nchanged\n")
            val diff = kgOk(shallow, "diff")
            assertTrue(diff.stdoutText().contains("+changed"), diff.stdoutText())
            git(shallow, "checkout", "--", "app.txt")
            assertEquals("", kgOk(shallow, "status", "--porcelain").stdoutText())

            // cat-file only touches the requested object.
            val catFile = kgOk(shallow, "cat-file", "-p", "HEAD")
            assertTrue(catFile.stdoutText().contains("third"), catFile.stdoutText())

            // gc must stop at the boundary and must not duplicate the pack Git
            // already wrote for the depth-one clone.
            val packDirectory = shallow.resolve(".git/objects/pack")
            fun packEntries(): List<String> = Files.list(packDirectory).use { stream ->
                stream.map { it.fileName.toString() }.sorted().toList()
            }
            val packsBefore = packEntries()
            val gc = kgOk(shallow, "gc")
            assertTrue(
                gc.stdoutText().contains("Nothing new to pack."),
                gc.stdoutText()
            )
            assertEquals(packsBefore, packEntries())
            val sourceFsck = runGit(shallow, "fsck", "--strict", "--no-progress")
            assertEquals(0, sourceFsck.exitCode, sourceFsck.stderr)
            assertTrue(
                kgOk(shallow, "log", "--oneline").stdoutText().contains("third")
            )

            // Cloning the shallow repository must copy the boundary, not every
            // absent parent, and both tools must agree on the result.
            val destination = root.resolve("destination")
            kgOk(root, "clone", shallow.toString(), destination.toString())
            val destinationShallow = destination.resolve(".git/shallow")
            assertTrue(
                Files.isRegularFile(destinationShallow),
                "kGit clone dropped the shallow boundary"
            )
            assertEquals(boundary, Files.readString(destinationShallow).trim())
            assertEquals(
                1,
                kgOk(destination, "log", "--oneline").stdoutText().trim().lines().size
            )
            assertEquals("", kgOk(destination, "status", "--porcelain").stdoutText())
            val destinationGitLog = git(destination, "log", "--oneline").trim()
            assertEquals(1, destinationGitLog.lines().size, destinationGitLog)
            assertTrue(destinationGitLog.contains("third"), destinationGitLog)
            assertEquals(
                git(destination, "rev-parse", "HEAD").trim(),
                kgOk(destination, "rev-parse", "HEAD").stdoutText().trim()
            )
            val destinationFsck = runGit(destination, "fsck", "--strict", "--no-progress")
            assertEquals(0, destinationFsck.exitCode, destinationFsck.stderr)
        }
    }

    private fun kgOk(repo: Path, vararg args: String): CliResult {
        val result = runKg(repo, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }
}
