package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Git interoperability checks for clone branch/tag selection, custom fetch
 * refspec tracking resolution, push refspec handling and revwalk ordering.
 */
class Wave3TransferBranchInteropTest {
    private val env = mapOf(
        "GIT_AUTHOR_NAME" to "Wave User",
        "GIT_AUTHOR_EMAIL" to "wave@example.com",
        "GIT_COMMITTER_NAME" to "Wave User",
        "GIT_COMMITTER_EMAIL" to "wave@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0000",
        "GIT_COMMITTER_DATE" to "@1700000000 +0000"
    )

    private fun kg(repo: Path, vararg args: String): CliResult =
        runKg(repo, *args, env = env)

    private fun gitRun(repo: Path, vararg args: String): GitResult =
        runGit(repo, *args, environment = env)

    private fun gitOk(repo: Path, vararg args: String): String {
        val result = gitRun(repo, *args)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    private fun addCommit(directory: Path, file: String, contents: String, message: String) {
        Files.writeString(directory.resolve(file), contents)
        gitOk(directory, "add", "-A")
        gitOk(directory, "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
    }

    @Test
    fun cloneBranchOptionFallsBackToTagsAndDetachesHeadLikeGit() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            addCommit(source, "a.txt", "one\n", "one")
            gitOk(source, "tag", "light")
            addCommit(source, "a.txt", "two\n", "two")
            gitOk(source, "tag", "v1")
            gitOk(source, "-c", "tag.gpgSign=false", "tag", "-a", "annotated", "-m", "annotated")
            gitOk(source, "branch", "side", "HEAD~1")
            // A branch takes precedence when the name is both a branch and a tag.
            gitOk(source, "tag", "side", "HEAD")
            val blob = gitOk(source, "rev-parse", "HEAD:a.txt").trim()
            gitOk(source, "tag", "blobtag", blob)

            for (tag in listOf("light", "v1", "annotated")) {
                val gitClone = root.resolve("git-$tag")
                val kgitClone = root.resolve("kgit-$tag")
                assertEquals(
                    0,
                    gitRun(root, "clone", "-q", "-b", tag, source.toString(), gitClone.toString()).exitCode
                )
                val actual = kg(root, "clone", "-q", "-b", tag, source.toString(), kgitClone.toString())
                assertEquals(0, actual.exitCode, actual.stderr)

                assertEquals(
                    Files.readString(gitClone.resolve(".git/HEAD")),
                    Files.readString(kgitClone.resolve(".git/HEAD"))
                )
                assertEquals(
                    gitOk(gitClone, "for-each-ref", "--format=%(refname) %(objectname)"),
                    gitOk(kgitClone, "for-each-ref", "--format=%(refname) %(objectname)")
                )
                assertEquals(
                    gitOk(gitClone, "symbolic-ref", "refs/remotes/origin/HEAD"),
                    gitOk(kgitClone, "symbolic-ref", "refs/remotes/origin/HEAD")
                )
                assertEquals(
                    gitOk(gitClone, "rev-parse", "HEAD"),
                    gitOk(kgitClone, "rev-parse", "HEAD")
                )
                assertEquals(
                    gitOk(gitClone, "status", "--porcelain"),
                    gitOk(kgitClone, "status", "--porcelain")
                )
                assertEquals(
                    gitRun(gitClone, "config", "--get", "branch.$tag.remote").exitCode,
                    gitRun(kgitClone, "config", "--get", "branch.$tag.remote").exitCode
                )
            }

            val gitSide = root.resolve("git-side")
            val kgitSide = root.resolve("kgit-side")
            assertEquals(0, gitRun(root, "clone", "-q", "-b", "side", source.toString(), gitSide.toString()).exitCode)
            assertEquals(0, kg(root, "clone", "-q", "-b", "side", source.toString(), kgitSide.toString()).exitCode)
            assertEquals(
                Files.readString(gitSide.resolve(".git/HEAD")),
                Files.readString(kgitSide.resolve(".git/HEAD"))
            )
            assertEquals(
                gitOk(gitSide, "symbolic-ref", "refs/remotes/origin/HEAD"),
                gitOk(kgitSide, "symbolic-ref", "refs/remotes/origin/HEAD")
            )

            val gitMissing = gitRun(root, "clone", "-q", "-b", "missing", source.toString(), root.resolve("git-missing").toString())
            val kgitMissing = kg(root, "clone", "-q", "-b", "missing", source.toString(), root.resolve("kgit-missing").toString())
            assertEquals(128, gitMissing.exitCode)
            assertEquals(gitMissing.exitCode, kgitMissing.exitCode, kgitMissing.stderr)

            val gitBlob = gitRun(root, "clone", "-q", "-b", "blobtag", source.toString(), root.resolve("git-blob").toString())
            val kgitBlob = kg(root, "clone", "-q", "-b", "blobtag", source.toString(), root.resolve("kgit-blob").toString())
            assertEquals(128, gitBlob.exitCode)
            assertEquals(gitBlob.exitCode, kgitBlob.exitCode, kgitBlob.stderr)
            assertFalse(Files.exists(root.resolve("kgit-blob")))
            assertFalse(Files.exists(root.resolve("kgit-missing")))
            assertTrue(kgitBlob.stderr.isNotBlank())
        }
    }
}
