package org.kgit.cli

import org.kgit.core.pack.PackIndex
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest
import org.kgit.cli.testing.runUnderTest

/**
 * Stage 4B CLI interoperability: gc/count-objects/verify-pack outputs are
 * accepted by Git, and a kGit clone is a fully functional Git repository.
 */
@MutationTest
class CliStage4BInteropTest {
    private val fixedEnv = mapOf(
        "GIT_AUTHOR_NAME" to "Alice",
        "GIT_AUTHOR_EMAIL" to "alice@example.com",
        "GIT_COMMITTER_NAME" to "Alice",
        "GIT_COMMITTER_EMAIL" to "alice@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0900",
        "GIT_COMMITTER_DATE" to "@1700000000 +0900"
    )

    private fun kg(repo: Path, vararg args: String, stdin: ByteArray = ByteArray(0)): CliResult =
        runKg(repo, *args, stdin = stdin, env = fixedEnv)

    private fun kgOk(repo: Path, vararg args: String): CliResult {
        val result = kg(repo, *args)
        check(result.exitCode == 0) {
            "kgit ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result
    }

    private fun gitRun(repo: Path, vararg args: String, input: ByteArray? = null): GitResult =
        runGit(repo, *args, input = input, environment = fixedEnv)

    private fun gitOk(
        repo: Path,
        vararg args: String,
        input: ByteArray? = null
    ): String {
        val result = gitRun(repo, *args, input = input)
        check(result.exitCode == 0) {
            "git ${args.joinToString(" ")} failed (${result.exitCode}): ${result.stderr}"
        }
        return result.stdoutText()
    }

    @Test
    fun gcCreatesAGitAcceptedPackAndPreservesStagedAndUnreachableObjects() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            Files.writeString(repo.resolve("one.txt"), "one\n")
            Files.createDirectories(repo.resolve("dir"))
            Files.writeString(repo.resolve("dir/nested.txt"), "nested\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
            Files.writeString(repo.resolve("two.txt"), "two\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")
            gitOk(repo, "tag", "-a", "v1", "-m", "release")

            Files.writeString(repo.resolve("staged.txt"), "staged\n")
            gitOk(repo, "add", "staged.txt")
            val stagedId = gitOk(repo, "rev-parse", ":staged.txt").trim()
            val stagedList = gitOk(repo, "ls-files", "-s")
            val status = gitOk(repo, "status", "--porcelain")
            val unreachable = gitOk(
                repo,
                "hash-object", "-w", "--stdin",
                input = "unreachable\n".encodeToByteArray()
            ).trim()
            val unreachablePath = repo.resolve(
                ".git/objects/${unreachable.substring(0, 2)}/${unreachable.substring(2)}"
            )

            val gc = kgOk(repo, "gc", "--aggressive")
            assertTrue(gc.stderr.contains("Packed"), gc.stderr)
            assertEquals("", gc.stdoutText())
            assertEquals(stagedList, gitOk(repo, "ls-files", "-s"))
            assertEquals(status, gitOk(repo, "status", "--porcelain"))
            assertTrue(Files.isRegularFile(unreachablePath))
            assertTrue(packIndexes(repo).isNotEmpty())

            for (index in packIndexes(repo)) {
                val verify = gitRun(repo, "verify-pack", "-v", index.toString())
                assertEquals(0, verify.exitCode, verify.stderr)
                assertTrue(": ok" in verify.stdoutText(), verify.stdoutText())
            }
            assertEquals(0, gitRun(repo, "fsck", "--strict", "--no-dangling").exitCode)
            assertTrue(gitOk(repo, "cat-file", "-p", stagedId).contains("staged"))

            // Repeated gc is safe and leaves the staged index untouched.
            // Unreachable objects are never pruned by kGit, even when the caller
            // asks for --prune=now; the request fails before touching anything.
            val rejectedPrune = kg(repo, "gc", "--prune=now")
            assertEquals(128, rejectedPrune.exitCode)
            assertTrue("not supported" in rejectedPrune.stderr, rejectedPrune.stderr)
            assertEquals(stagedList, gitOk(repo, "ls-files", "-s"))
            assertTrue(Files.isRegularFile(unreachablePath))
            assertEquals(0, gitRun(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun gcHonorsTheConfiguredPackLimitAndFailsWithAnActionableError() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            val bytes = ByteArray(8_000)
            java.util.Random(42).nextBytes(bytes)
            Files.write(repo.resolve("large.bin"), bytes)
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "large")
            gitOk(repo, "config", "kgit.maxPackSizeBytes", "512")

            val failure = kg(repo, "gc")
            assertEquals(128, failure.exitCode)
            assertTrue("kgit.maxPackSizeBytes" in failure.stderr, failure.stderr)
            assertTrue(packIndexes(repo).isEmpty())
            assertEquals(0, gitRun(repo, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun countObjectsFieldsAgreeWithGitAndHumanFormattingWorks() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo, contents = "one\n")
            Files.writeString(repo.resolve("second.txt"), "second\n")
            gitOk(repo, "add", "-A")
            gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")

            val looseKg = parseKgCount(kgOk(repo, "count-objects", "-v").stdoutText())
            val looseGit = parseGitCount(gitOk(repo, "count-objects", "-v"))
            for (field in listOf("count", "in-pack", "packs", "prune-packable", "garbage")) {
                assertEquals(looseGit.getValue(field), looseKg.getValue(field), field)
            }
            assertEquals(looseGit.getValue("size-pack"), looseKg.getValue("size-pack"))

            val human = kgOk(repo, "count-objects", "-vH").stdoutText()
            assertTrue("size-pack: " in human)
            assertTrue("KiB" in human || "bytes" in human)
            val short = kgOk(repo, "count-objects", "-H").stdoutText()
            assertTrue(short.contains("objects") || short.contains("object"), short)

            kgOk(repo, "gc")
            val packedKg = parseKgCount(kgOk(repo, "count-objects", "-v").stdoutText())
            val packedGit = parseGitCount(gitOk(repo, "count-objects", "-v"))
            for (field in listOf("count", "in-pack", "packs", "prune-packable", "garbage")) {
                assertEquals(packedGit.getValue(field), packedKg.getValue(field), field)
            }
            assertEquals(packedGit.getValue("size-pack"), packedKg.getValue("size-pack"))

            val bad = kg(repo, "gc", "--prune=never")
            assertEquals(128, bad.exitCode)
            assertTrue("not supported" in bad.stderr, bad.stderr)
        }
    }

    @Test
    fun unrelatedDamagedPackDoesNotBreakReadsWritesOrLog() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            commitFile(repo, contents = "hello\n")
            gitOk(repo, "gc", "--prune=now")

            // Build an unrelated pack from a second repository, then damage its
            // trailer. Its index is still readable, so kGit knows which object
            // ids only that pack could provide.
            val other = root.resolve("other")
            initGitRepository(other)
            commitFile(other, contents = "only in the damaged pack\n")
            gitOk(other, "gc", "--prune=now")
            val otherIndex = packIndexes(other).single()
            val otherPack = otherIndex.resolveSibling(
                otherIndex.fileName.toString().removeSuffix(".idx") + ".pack"
            )
            val damagedBytes = Files.readAllBytes(otherPack)
            damagedBytes[damagedBytes.size - 1] =
                (damagedBytes[damagedBytes.size - 1].toInt() xor 1).toByte()
            val damagedBase = repo.resolve(".git/objects/pack/pack-damaged")
            Files.write(
                damagedBase.resolveSibling("pack-damaged.pack"),
                damagedBytes
            )
            Files.copy(
                otherIndex,
                damagedBase.resolveSibling("pack-damaged.idx")
            )
            val damagedObject = PackIndex.parse(
                Files.readAllBytes(damagedBase.resolveSibling("pack-damaged.idx"))
            ).entries.first().id

            assertEquals("6", kgOk(repo, "cat-file", "-s", "HEAD:hello.txt").stdoutText().trim())
            assertTrue("initial" in kgOk(repo, "log", "--oneline").stdoutText())

            val missing = kg(repo, "cat-file", "-p", damagedObject.name())
            assertEquals(128, missing.exitCode, missing.stderr)
            assertTrue("damaged pack" in missing.stderr, missing.stderr)

            Files.writeString(repo.resolve("after.txt"), "after\n")
            kgOk(repo, "add", "after.txt")
            kgOk(repo, "commit", "-m", "after the damaged pack")
            assertEquals(
                "after the damaged pack\n",
                kgOk(repo, "log", "--max-count=1", "--format=%s").stdoutText()
            )
            assertEquals("", gitOk(repo, "status", "--porcelain"))
        }
    }

    @Test
    fun verifyPackReadsGitDeltaPacksAndRejectsCorruption() {
        requireGit()
        withTempDir { root ->
            val repo = root.resolve("repo")
            initGitRepository(repo)
            for (round in 1..10) {
                Files.writeString(repo.resolve("large.txt"), largeText(round))
                gitOk(repo, "add", "-A")
                gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "round $round")
            }
            gitOk(repo, "gc", "--aggressive", "--prune=now")
            val index = packIndexes(repo).single()

            val silent = kgOk(repo, "verify-pack", index.toString())
            assertEquals("", silent.stdoutText())
            assertEquals("", silent.stderr)

            val summary = kgOk(repo, "verify-pack", "-s", index.toString()).stdoutText()
            val gitSummary = gitOk(repo, "verify-pack", "-s", index.toString())
            assertEquals(gitSummary.lineSequence().filter { it.isNotBlank() }.toList(),
                summary.lineSequence().filter { it.isNotBlank() }.toList())
            assertTrue("non delta: " in summary)
            assertTrue("chain length = " in summary)

            val verbose = kgOk(repo, "verify-pack", "-v", index.toString()).stdoutText()
            assertTrue(": ok" in verbose)
            assertTrue("non delta: " in verbose)
            assertTrue(verbose.lineSequence().count { it.isNotBlank() } >= 10)
            assertTrue(
                "${index.toString().removeSuffix(".idx")}.pack: ok\n" in verbose,
                verbose
            )

            val corruptDir = root.resolve("corrupt")
            Files.createDirectories(corruptDir.resolve(".git/objects/pack"))
            val packFile = index.resolveSibling(index.fileName.toString().removeSuffix(".idx") + ".pack")
            val corruptPack = corruptDir.resolve(".git/objects/pack/pack-corrupt.pack")
            val corruptIndex = corruptDir.resolve(".git/objects/pack/pack-corrupt.idx")
            Files.copy(packFile, corruptPack)
            val indexBytes = Files.readAllBytes(index)
            indexBytes[indexBytes.size - 1] = (indexBytes[indexBytes.size - 1].toInt() xor 1).toByte()
            Files.write(corruptIndex, indexBytes)
            val failed = kg(corruptDir, "verify-pack", corruptIndex.toString())
            assertEquals(1, failed.exitCode)
            assertTrue("error:" in failed.stderr, failed.stderr)

            val missing = kg(repo, "verify-pack", root.resolve("missing.idx").toString())
            assertEquals(1, missing.exitCode)
            assertTrue("error:" in missing.stderr, missing.stderr)
        }
    }

    @Test
    fun verifyPackProcessesEveryIndexArgumentAndFailsIfAnyFails() {
        requireGit()
        withTempDir { root ->
            fun packedRepository(name: String): Path {
                val repo = root.resolve(name)
                initGitRepository(repo)
                Files.writeString(repo.resolve("file.txt"), "$name\n")
                gitOk(repo, "add", "-A")
                gitOk(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", name)
                gitOk(repo, "gc", "--aggressive", "--prune=now")
                return packIndexes(repo).single()
            }

            val first = packedRepository("first")
            val second = packedRepository("second")

            val summary = kgOk(root, "verify-pack", "-s", first.toString(), second.toString())
            val summaries = summary.stdoutText().lineSequence()
                .count { it.startsWith("non delta: ") }
            assertEquals(2, summaries, summary.stdoutText())

            val missing = root.resolve("missing.idx")
            val partial = kg(root, "verify-pack", "-s", first.toString(), missing.toString())
            assertEquals(1, partial.exitCode)
            assertTrue(partial.stdoutText().contains("non delta: "))
            assertTrue("error:" in partial.stderr, partial.stderr)
        }
    }

    @Test
    fun cloneCopiesHistoryRefsTagsAndProducingACleanGitRepository() {
        requireGit()
        withTempDir { root ->
            val sourceParent = root.resolve("source")
            Files.createDirectories(sourceParent)
            val source = sourceParent.resolve("repo")
            initGitRepository(source)
            Files.writeString(source.resolve("base.txt"), "base\n")
            Files.createDirectories(source.resolve("dir"))
            Files.writeString(source.resolve("dir/nested.txt"), "nested\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")

            gitOk(source, "checkout", "-q", "-b", "side")
            Files.writeString(source.resolve("side.txt"), "side\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side one")
            gitOk(source, "checkout", "-q", "main")
            Files.writeString(source.resolve("main.txt"), "main\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "main one")
            gitOk(source, "-c", "commit.gpgsign=false", "merge", "--no-ff", "-m", "merge side", "side")
            gitOk(source, "tag", "-a", "v1", "-m", "release")

            val sourceHead = gitOk(source, "rev-parse", "HEAD").trim()
            val sourceLog = gitOk(source, "log", "--all", "--oneline")
            val sourceTags = gitOk(source, "tag", "--list", "--format=%(refname:short) %(objectname)")

            // Packed-only source exercises the raw packed-object copy path.
            gitOk(source, "gc", "--aggressive", "--prune=now")
            val cloneResult = kgOk(root, "clone", "source/repo", "cloned")
            assertTrue(cloneResult.stderr.contains("Cloning into 'cloned'..."), cloneResult.stderr)

            val clone = root.resolve("cloned")
            assertEquals(sourceHead, gitOk(clone, "rev-parse", "HEAD").trim())
            assertEquals(sourceHead, kgOk(clone, "rev-parse", "HEAD").stdoutText().trim())
            assertEquals(sourceLog, gitOk(clone, "log", "--all", "--oneline"))
            assertEquals(sourceTags, gitOk(clone, "tag", "--list", "--format=%(refname:short) %(objectname)"))
            assertEquals("", gitOk(clone, "status", "--porcelain"))
            assertEquals(0, gitRun(clone, "fsck", "--strict", "--no-dangling").exitCode)
            assertTrue(gitOk(clone, "branch", "-a").contains("remotes/origin/main"))
            assertTrue(gitOk(clone, "branch", "-a").contains("remotes/origin/side"))
            assertEquals(
                gitOk(source, "rev-parse", "refs/heads/side").trim(),
                gitOk(clone, "rev-parse", "refs/remotes/origin/side").trim()
            )
            assertEquals(
                gitOk(source, "rev-parse", "refs/heads/main").trim(),
                gitOk(clone, "rev-parse", "refs/remotes/origin/main").trim()
            )
            assertEquals("base\n", Files.readString(clone.resolve("base.txt")))
            assertEquals("merge side\n", gitOk(clone, "log", "-1", "--format=%s"))
            assertEquals(
                "origin",
                gitOk(clone, "config", "--get", "branch.main.remote").trim()
            )
            assertEquals(
                "refs/heads/main",
                gitOk(clone, "config", "--get", "branch.main.merge").trim()
            )

            // The clone is a normal Git working repository.
            gitOk(clone, "config", "user.name", "Bob")
            gitOk(clone, "config", "user.email", "bob@example.com")
            Files.writeString(clone.resolve("after.txt"), "after clone\n")
            gitOk(clone, "add", "after.txt")
            gitOk(clone, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "after clone")
            assertEquals("after clone\n", gitOk(clone, "log", "-1", "--format=%s"))
            assertEquals("", gitOk(clone, "status", "--porcelain"))
            assertEquals(0, gitRun(clone, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun cloneRefLayoutMatchesRealGitForBranchesTagsRemotesAndDetachedHead() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, contents = "main\n")
            gitOk(source, "checkout", "-q", "-b", "side")
            commitFile(source, fileName = "side.txt", contents = "side\n", message = "side")
            val sideId = gitOk(source, "rev-parse", "HEAD").trim()
            gitOk(source, "checkout", "-q", "main")
            val mainId = gitOk(source, "rev-parse", "HEAD").trim()
            gitOk(source, "tag", "-a", "v1", "-m", "release")
            gitOk(source, "tag", "light")
            gitOk(source, "update-ref", "refs/remotes/origin/ghost", sideId)
            gitOk(source, "update-ref", "refs/custom/thing", mainId)
            gitOk(source, "checkout", "-q", "--detach", sideId)

            val gitClone = root.resolve("git-clone")
            val kgClone = root.resolve("kg-clone")
            gitOk(root, "clone", "-q", "source", "git-clone")
            kgOk(root, "clone", "-q", "source", "kg-clone")

            val refFormat = "--format=%(refname) %(objectname)"
            assertEquals(
                gitOk(gitClone, "for-each-ref", refFormat),
                gitOk(kgClone, "for-each-ref", refFormat)
            )
            assertEquals(
                gitOk(gitClone, "branch", "-a"),
                gitOk(kgClone, "branch", "-a")
            )
            assertEquals(
                Files.readString(gitClone.resolve(".git/HEAD")),
                Files.readString(kgClone.resolve(".git/HEAD"))
            )
            assertEquals(
                gitOk(gitClone, "tag", "--list", "--format=%(refname:short) %(objectname)"),
                gitOk(kgClone, "tag", "--list", "--format=%(refname:short) %(objectname)")
            )
            assertEquals(0, gitRun(kgClone, "fsck", "--strict", "--no-dangling").exitCode)
            assertEquals("", gitOk(kgClone, "status", "--porcelain"))
            assertNotEquals(
                0,
                gitRun(kgClone, "rev-parse", "--verify", "refs/remotes/origin/ghost").exitCode
            )
            assertNotEquals(
                0,
                gitRun(kgClone, "rev-parse", "--verify", "refs/custom/thing").exitCode
            )

            val gitBare = root.resolve("git-bare.git")
            val kgBare = root.resolve("kg-bare.git")
            gitOk(root, "clone", "-q", "--bare", "source", "git-bare.git")
            kgOk(root, "clone", "-q", "--bare", "source", "kg-bare.git")
            assertEquals(
                gitOk(gitBare, "for-each-ref", refFormat),
                gitOk(kgBare, "for-each-ref", refFormat)
            )
            assertEquals(
                Files.readString(gitBare.resolve("HEAD")),
                Files.readString(kgBare.resolve("HEAD"))
            )
            assertFalse(Files.exists(kgBare.resolve("index")))
            assertEquals(0, gitRun(kgBare, "fsck", "--strict", "--no-dangling").exitCode)
        }
    }

    @Test
    fun cloneFailureLeavesANewDestinationAbsentAndAnEmptyDestinationEmpty() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, contents = "one\n")
            // Remove the HEAD commit object so reachability fails after the
            // target has been initialized.
            val head = gitOk(source, "rev-parse", "HEAD").trim()
            Files.delete(
                source.resolve(".git/objects/${head.substring(0, 2)}/${head.substring(2)}")
            )

            val target = root.resolve("new-destination")
            val failure = kg(root, "clone", "source", "new-destination")
            assertEquals(128, failure.exitCode)
            assertFalse(Files.exists(target))
            val leftovers = Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().contains("kgit-clone-") }.toList()
            }
            assertTrue(leftovers.isEmpty(), leftovers.toString())

            val emptyDestination = root.resolve("existing-empty")
            Files.createDirectories(emptyDestination)
            val intoEmpty = kg(root, "clone", "source", "existing-empty")
            assertEquals(128, intoEmpty.exitCode)
            assertTrue(Files.isDirectory(emptyDestination))
            val entries = Files.list(emptyDestination).use { it.toList() }
            assertTrue(entries.isEmpty(), entries.toString())
            val emptyLeftovers = Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().contains("kgit-clone-") }.toList()
            }
            assertTrue(emptyLeftovers.isEmpty(), emptyLeftovers.toString())
        }
    }

    @Test
    fun cloneIntoAnExistingEmptyDirectoryPublishesAtomically() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, contents = "one\n")
            val destination = root.resolve("existing-empty")
            Files.createDirectories(destination)

            kgOk(root, "clone", "-q", "source", "existing-empty")

            assertEquals(
                gitOk(source, "rev-parse", "HEAD").trim(),
                gitOk(destination, "rev-parse", "HEAD").trim()
            )
            assertEquals("one\n", Files.readString(destination.resolve("hello.txt")))
            assertEquals("", gitOk(destination, "status", "--porcelain"))
            assertEquals(0, gitRun(destination, "fsck", "--strict", "--no-dangling").exitCode)
            val leftovers = Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().contains("kgit-clone-") }.toList()
            }
            assertTrue(leftovers.isEmpty(), leftovers.toString())
        }
    }

    @Test
    fun cloneBareQuietDetachedAndErrorCases() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, contents = "one\n")
            gitOk(source, "checkout", "-q", "-b", "side")
            Files.writeString(source.resolve("side.txt"), "side\n")
            gitOk(source, "add", "-A")
            gitOk(source, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
            gitOk(source, "checkout", "-q", "main")
            val sideId = gitOk(source, "rev-parse", "side").trim()
            gitOk(source, "checkout", "-q", "--detach", sideId)

            val bareTarget = root.resolve("bare.git")
            val quiet = kgOk(root, "clone", "-q", "--bare", "source", "bare.git")
            assertEquals("", quiet.stdoutText())
            assertEquals("", quiet.stderr)
            assertTrue(Files.isDirectory(bareTarget.resolve("refs")))
            assertFalse(Files.exists(bareTarget.resolve("index")))
            assertEquals("ref: refs/heads/side", Files.readString(bareTarget.resolve("HEAD")).trim())
            assertEquals(sideId, gitOk(bareTarget, "rev-parse", "HEAD").trim())
            assertEquals(
                gitOk(source, "rev-parse", "refs/heads/main").trim(),
                gitOk(bareTarget, "rev-parse", "refs/heads/main").trim()
            )
            assertEquals(0, gitRun(bareTarget, "fsck", "--strict", "--no-dangling").exitCode)
            assertTrue(gitOk(bareTarget, "log", "--all", "--oneline").isNotEmpty())

            // Detached non-bare source attaches to the matching branch.
            val detachedTarget = root.resolve("detached")
            kgOk(root, "clone", "source", "detached")
            assertEquals(
                "ref: refs/heads/side",
                Files.readString(detachedTarget.resolve(".git/HEAD")).trim()
            )
            assertEquals(sideId, gitOk(detachedTarget, "rev-parse", "HEAD").trim())
            assertEquals("", gitOk(detachedTarget, "status", "--porcelain"))

            val occupied = root.resolve("occupied")
            Files.createDirectories(occupied)
            Files.writeString(occupied.resolve("keep.txt"), "keep\n")
            val exists = kg(root, "clone", "source", "occupied")
            assertEquals(128, exists.exitCode)
            assertTrue(
                "already exists and is not an empty directory" in exists.stderr,
                exists.stderr
            )

            val emptyDestination = root.resolve("empty-destination")
            Files.createDirectories(emptyDestination)
            val intoEmpty = kgOk(root, "clone", "source", "empty-destination")
            assertTrue(
                intoEmpty.stderr.contains("Cloning into 'empty-destination'..."),
                intoEmpty.stderr
            )
            assertEquals(sideId, gitOk(emptyDestination, "rev-parse", "HEAD").trim())
            assertEquals("", gitOk(emptyDestination, "status", "--porcelain"))

            for (url in listOf("https://example.com/repo.git", "git@example.com:repo.git")) {
                val rejected = kg(root, "clone", url)
                assertEquals(128, rejected.exitCode)
                assertTrue("local filesystem paths only" in rejected.stderr, rejected.stderr)
            }

            val missing = kg(root, "clone", root.resolve("missing").toString())
            assertEquals(128, missing.exitCode)
            assertTrue("does not exist" in missing.stderr, missing.stderr)
        }
    }

    @Test
    fun cloneFailurePreservesAFileCreatedInTheDestinationAfterTheEmptyCheck() {
        requireGit()
        withTempDir { root ->
            val source = root.resolve("source")
            initGitRepository(source)
            commitFile(source, contents = "one\n")
            val head = gitOk(source, "rev-parse", "HEAD").trim()
            Files.delete(
                source.resolve(".git/objects/${head.substring(0, 2)}/${head.substring(2)}")
            )

            val destination = root.resolve("destination")
            Files.createDirectories(destination)
            var injected = false
            val captured = java.io.ByteArrayOutputStream()
            val stderr = object : java.io.OutputStream() {
                private fun injectConcurrentFile() {
                    if (injected) return
                    injected = true
                    // The CLI has already validated that the destination was
                    // empty and is now building in a private sibling directory.
                    Files.writeString(destination.resolve("concurrent.txt"), "keep\n")
                }

                override fun write(value: Int) {
                    injectConcurrentFile()
                    captured.write(value)
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    injectConcurrentFile()
                    captured.write(buffer, offset, length)
                }
            }

            val exitCode = runUnderTest {
                Cli.execute(
                    args = listOf("clone", "source", "destination"),
                    cwd = root,
                    stdout = java.io.ByteArrayOutputStream(),
                    stderr = stderr,
                    stdin = java.io.ByteArrayInputStream(ByteArray(0)),
                    env = fixedEnv
                )
            }

            assertEquals(128, exitCode)
            assertTrue(injected)
            assertTrue("fatal" in captured.toString(Charsets.UTF_8.name()))
            assertEquals("keep\n", Files.readString(destination.resolve("concurrent.txt")))
            val entries = Files.list(destination).use { stream ->
                stream.map { it.fileName.toString() }.sorted().toList()
            }
            assertEquals(listOf("concurrent.txt"), entries)
            val leftovers = Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().contains("kgit-clone-") }.toList()
            }
            assertTrue(leftovers.isEmpty(), leftovers.toString())
        }
    }

    @Test
    fun cloneDefaultDirectoryUsesTheSourceBasename() {
        requireGit()
        withTempDir { root ->
            val parent = root.resolve("projects")
            Files.createDirectories(parent)
            val source = parent.resolve("myrepo")
            initGitRepository(source)
            commitFile(source, contents = "hello\n")

            val result = kgOk(root, "clone", "projects/myrepo")
            assertTrue(result.stderr.contains("Cloning into 'myrepo'..."), result.stderr)
            val clone = root.resolve("myrepo")
            assertTrue(Files.isDirectory(clone))
            assertEquals("hello\n", Files.readString(clone.resolve("hello.txt")))
            assertEquals("", gitOk(clone, "status", "--porcelain"))
            assertNotEquals("", gitOk(clone, "log", "--oneline"))
        }
    }

    private fun parseKgCount(text: String): Map<String, String> =
        text.lineSequence().filter { it.contains(':') }.associate { line ->
            line.substringBefore(':').trim() to line.substringAfter(':').trim()
        }

    private fun parseGitCount(text: String): Map<String, String> =
        text.lineSequence().filter { it.contains(':') }.associate { line ->
            line.substringBefore(':').trim() to line.substringAfter(':').trim()
        }

    private fun packIndexes(repo: Path): List<Path> =
        Files.list(repo.resolve(".git/objects/pack")).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".idx") }.sorted().toList()
        }

    private fun largeText(round: Int): String = buildString {
        repeat(400) { line ->
            if (line == round * 17 % 400) {
                append("line ").append(line).append(": changed ").append(round).append('\n')
            } else {
                append("line ").append(line).append(": content for delta tests\n")
            }
        }
    }
}
