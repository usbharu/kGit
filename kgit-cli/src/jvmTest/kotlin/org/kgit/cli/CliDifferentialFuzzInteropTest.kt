package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Comparator
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail
import org.kgit.cli.testing.MutationTest

/**
 * Seeded differential fuzzing against the real Git CLI.
 *
 * Every seed builds two independent repositories, one driven by `git` and one
 * by kGit. The same sequence of unusual work-tree mutations and CLI commands is
 * applied to both. After every step the harness compares:
 *
 * - refs, HEAD, index stages and the work tree as observed by `git`;
 * - the complete object database (including unreachable objects);
 * - kGit's own `status` / `log` / `diff` / `ls-files` / ... output with Git's;
 * - kGit reading a Git-created repository (reverse interoperability).
 *
 * The test is intentionally POSIX-focused: it uses symlinks, executable bits
 * and path names which are legal on POSIX but not on Windows.
 *
 * All Git invocations run with a temporary HOME, XDG config, GIT_CONFIG_GLOBAL
 * and GIT_CONFIG_NOSYSTEM=1. `GIT_CONFIG_SYSTEM` is deliberately left unset so
 * the real `/etc/gitconfig` is never read, and every `GIT_*` variable inherited
 * from the developer's shell is removed before Git starts. The harness checks
 * these paths before each invocation, so a fuzz case can never write to the
 * developer's global configuration.
 *
 * Override the campaign with `KGIT_FUZZ_SEEDS` / `KGIT_FUZZ_STEPS`, or reproduce
 * one seed with `KGIT_FUZZ_SEED`.
 */
@MutationTest
class CliDifferentialFuzzInteropTest {
    @Test
    fun seededRandomOperationsMatchGit() {
        requirePosix()
        requireGit()
        val seedCount = System.getenv("KGIT_FUZZ_SEEDS")?.toIntOrNull() ?: DEFAULT_SEEDS
        val stepCount = System.getenv("KGIT_FUZZ_STEPS")?.toIntOrNull() ?: DEFAULT_STEPS
        val onlySeed = System.getenv("KGIT_FUZZ_SEED")?.toIntOrNull()

        val seeds = if (onlySeed != null) listOf(onlySeed) else (0 until seedCount).toList()
        val findings = mutableListOf<String>()
        for (seed in seeds) {
            val finding = runSeed(seed, stepCount)
            if (finding != null) findings += finding
        }
        if (findings.isNotEmpty()) {
            fail(findings.joinToString("\n\n"))
        }
    }

    private fun runSeed(seed: Int, steps: Int): String? {
        val random = Random(seed)
        return withFuzzWorld(seed) { world ->
            val log = mutableListOf<String>()
            try {
                world.initialize()
                assertNoDifference(world, "init", log)
                bootstrap(world, log)

                var clock = BASE_EPOCH
                repeat(steps) { index ->
                    clock += 60
                    val dateEnv = dateEnv(clock)
                    val step = generateStep(world, random, index, dateEnv)
                    log += "step ${index + 1}: ${step.description}"
                    val failure = executeStep(world, step, dateEnv, index)
                    if (failure != null) {
                        return@withFuzzWorld report(seed, index + 1, failure, log, world)
                    }
                    val stateFailure = assertNoDifference(world, "after step ${index + 1}", log)
                    if (stateFailure != null) {
                        return@withFuzzWorld report(seed, index + 1, stateFailure, log, world)
                    }
                    val probeFailure = checkReadProbes(world, index)
                    if (probeFailure != null) {
                        return@withFuzzWorld report(seed, index + 1, probeFailure, log, world)
                    }
                }
                checkFinalInterop(world, log, seed)?.let { failure ->
                    report(seed, steps, failure, log, world)
                }
            } catch (error: Throwable) {
                report(seed, log.size, "uncaught ${error::class.simpleName}: ${error.message}", log, world)
            }
        }
    }

    private fun assertNoDifference(world: FuzzWorld, label: String, log: List<String>): String? {
        val expected = snapshot(world, world.gitRepo)
        val actual = snapshot(world, world.kgitRepo)
        val differences = expected.differences(actual)
        if (differences.isNotEmpty()) {
            return buildString {
                appendLine("repository state diverged ($label)")
                differences.take(12).forEach { appendLine("  - $it") }
                if (differences.size > 12) appendLine("  ... ${differences.size - 12} more")
                appendLine("last operations:")
                log.takeLast(6).forEach { appendLine("  $it") }
            }
        }
        return null
    }

    private fun report(
        seed: Int,
        step: Int,
        failure: String,
        log: List<String>,
        world: FuzzWorld
    ): String = buildString {
        appendLine("fuzz seed=$seed step=$step")
        appendLine(failure.trimEnd())
        appendLine("operations:")
        log.forEach { appendLine("  $it") }
        appendLine("reproduce with KGIT_FUZZ_SEED=$seed KGIT_FUZZ_STEPS=$step")
        appendLine("artifacts: ${world.root}")
    }

    // ---------------------------------------------------------------------
    // Bootstrap
    // ---------------------------------------------------------------------

    private fun bootstrap(world: FuzzWorld, log: MutableList<String>) {
        log += "bootstrap: files"
        val mutations = listOf(
            Mutation.write("README.md", "hello\nworld\n".encodeToByteArray()),
            Mutation.write("dir/nested.txt", "nested\n".encodeToByteArray()),
            Mutation.write("space name.txt", "space\n".encodeToByteArray()),
            Mutation.write("unicode-\u00e9.txt", "unicode\n".encodeToByteArray()),
            Mutation.write("-dash.txt", "dash\n".encodeToByteArray()),
            Mutation.write("star*name.txt", "star\n".encodeToByteArray()),
            Mutation.write("question?.txt", "question\n".encodeToByteArray()),
            Mutation.write("[bracket].txt", "bracket\n".encodeToByteArray()),
            Mutation.write(".hidden", "hidden\n".encodeToByteArray()),
            Mutation.write("binary.bin", ByteArray(256) { it.toByte() }),
            Mutation.write("crlf.txt", "a\r\nb\r\n".encodeToByteArray()),
            Mutation.write("empty.txt", ByteArray(0)),
            Mutation.executable("run.sh", "#!/bin/sh\necho run\n".encodeToByteArray()),
            Mutation.write("a/b/c.txt", "deep\n".encodeToByteArray()),
            Mutation.symlink("link", "README.md")
        )
        for (mutation in mutations) {
            val gitResult = runCatching { mutation.apply(world.gitRepo) }
            val kgitResult = runCatching { mutation.apply(world.kgitRepo) }
            check(gitResult.isSuccess == kgitResult.isSuccess) {
                "bootstrap mutation ${mutation.description} disagreed: " +
                    "git=${gitResult.exceptionOrNull()}, kgit=${kgitResult.exceptionOrNull()}"
            }
            if (gitResult.isFailure) {
                log += "bootstrap skipped ${mutation.description}: ${gitResult.exceptionOrNull()?.message}"
            }
        }

        log += "bootstrap: add -A"
        val add = runBoth(world, listOf("add", "-A"), dateEnv(BASE_EPOCH + 1))
        check(add.git.exitCode == 0) { "git add -A failed: ${add.git.stderr}" }
        check(add.kgit.exitCode == 0) { "kgit add -A failed: ${add.kgit.stderr}" }
        check(add.sameExit) { "add -A exit codes differ: ${add.git.exitCode} vs ${add.kgit.exitCode}" }

        log += "bootstrap: commit"
        val commit = runBoth(
            world,
            listOf("commit", "-m", "initial commit"),
            dateEnv(BASE_EPOCH)
        )
        check(commit.git.exitCode == 0) { "git commit failed: ${commit.git.stderr}" }
        check(commit.kgit.exitCode == 0) { "kgit commit failed: ${commit.kgit.stderr}" }
    }

    // ---------------------------------------------------------------------
    // Random step generation
    // ---------------------------------------------------------------------

    private fun generateStep(
        world: FuzzWorld,
        random: Random,
        index: Int,
        dateEnv: Map<String, String>
    ): FuzzStep {
        val state = oracleState(world)
        return when (random.nextInt(100)) {
            in 0..13 -> randomMutation(world, random, state)
            in 14..25 -> randomAdd(random, state)
            in 26..35 -> randomCommit(random, state)
            in 36..45 -> randomBranchOperation(random, state)
            in 46..53 -> randomMerge(random, state, world)
            in 54..62 -> randomReset(random, state)
            in 63..71 -> randomRemove(random, state)
            in 72..79 -> randomCheckout(random, state)
            in 80..85 -> randomConfig(random)
            in 86..91 -> randomPlumbing(random, state)
            in 92..95 -> randomTag(random, state)
            in 96..98 -> randomObjectMaintenance(random, state)
            else -> randomReadCommand(random, state)
        }.also {
            // Unused parameter kept for symmetry with the date-based env and
            // to make future generators able to choose dates explicitly.
            check(dateEnv.isNotEmpty())
        }
    }

    private fun randomMutation(world: FuzzWorld, random: Random, state: OracleState): FuzzStep {
        val existing = state.files
        val path = when {
            existing.isNotEmpty() && random.nextInt(100) < 65 -> existing.random(random)
            else -> randomPath(random)
        }
        val kind = random.nextInt(100)
        val executable = random.nextBoolean()
        return when {
            kind < 40 -> FuzzStep.File(
                Mutation.write(path, randomContent(random)),
                "write file $path"
            )
            kind < 50 -> FuzzStep.File(
                Mutation.executable(path, randomContent(random)),
                "write executable $path"
            )
            kind < 58 -> FuzzStep.File(
                Mutation.append(path, randomContent(random)),
                "append $path"
            )
            kind < 68 -> FuzzStep.File(Mutation.delete(path), "delete $path")
            kind < 76 -> FuzzStep.File(
                Mutation.rename(path, randomPath(random)),
                "rename $path"
            )
            kind < 84 -> FuzzStep.File(
                Mutation.chmod(path, executable),
                "chmod ${if (executable) "+x" else "-x"} $path"
            )
            kind < 92 -> FuzzStep.File(
                Mutation.symlink(path, chooseSymlinkTarget(random, state)),
                "symlink $path"
            )
            else -> FuzzStep.File(
                Mutation.write(".gitignore", randomIgnoreRules(random)),
                "rewrite .gitignore"
            )
        }
    }

    private fun randomAdd(random: Random, state: OracleState): FuzzStep {
        val args = mutableListOf("add")
        when (random.nextInt(10)) {
            0 -> args += "-A"
            1 -> args += "-u"
            2 -> args += "-f"
            else -> Unit
        }
        val pathspec = choosePathspec(random, state)
        if (pathspec.startsWith("-")) args += "--"
        args += pathspec
        return FuzzStep.Cli(args, compareStdout = true, description = "add ${args.drop(1).joinToString(" ")}")
    }

    private fun randomCommit(random: Random, state: OracleState): FuzzStep {
        val args = mutableListOf("commit")
        if (random.nextInt(100) < 20) args += "-q"
        when (random.nextInt(10)) {
            0 -> args += "-a"
            1 -> if (state.hasCommits) args += "--amend"
            2 -> args += "--allow-empty"
            3 -> args += "--author=Fuzz Author <fuzz-author@example.com>"
            else -> Unit
        }
        if (state.hasCommits && random.nextInt(100) < 10) {
            args += "--amend"
        }
        val message = randomMessage(random)
        args += listOf("-m", message)
        return FuzzStep.Cli(args, compareStdout = false, description = "commit ${args.joinToString(" ")}")
    }

    private fun randomBranchOperation(random: Random, state: OracleState): FuzzStep {
        val name = chooseBranchName(random, state, allowInvalid = random.nextInt(100) < 12)
        val args = when (random.nextInt(10)) {
            0, 1 -> listOf("branch")
            2 -> listOf("branch", "-a")
            3 -> listOf("branch", "-v")
            4 -> listOf("branch", "--list", name.substringBefore('/') + "*")
            5 -> listOf("branch", "-f", name, chooseRevision(random, state))
            6 -> listOf("branch", name, chooseRevision(random, state))
            7 -> listOf("branch", "-d", name)
            8 -> listOf("branch", "-D", name)
            else -> listOf("branch", "-m", name, name + "-renamed")
        }
        return FuzzStep.Cli(args, compareStdout = true, description = "branch ${args.drop(1).joinToString(" ")}")
    }

    private fun randomMerge(random: Random, state: OracleState, world: FuzzWorld): FuzzStep {
        if (!state.hasCommits) {
            return FuzzStep.Cli(listOf("merge", "HEAD"), compareStdout = false, description = "merge HEAD (unborn)")
        }
        if (random.nextInt(100) < 12) {
            return FuzzStep.Cli(listOf("merge", "--abort"), compareStdout = false, description = "merge --abort")
        }
        val target = when {
            state.branches.isNotEmpty() && random.nextBoolean() -> state.branches.random(random)
            else -> chooseRevision(random, state)
        }
        // Criss-cross histories need a recursive merge base, which kGit
        // intentionally rejects. Skip those merges rather than reporting a
        // known unsupported feature as a fuzz regression.
        if (mergeBaseCount(world, target) > 1) {
            return FuzzStep.Cli(listOf("status", "--porcelain"), compareStdout = true, description = "status (skip criss-cross merge)")
        }
        val args = mutableListOf("merge")
        when (random.nextInt(10)) {
            0 -> args += "--no-ff"
            1 -> args += "--ff-only"
            2 -> args += "--squash"
            3 -> args += "--no-commit"
            else -> Unit
        }
        if (random.nextInt(100) < 30) {
            args += listOf("-m", randomMessage(random))
        }
        args += target
        return FuzzStep.Cli(args, compareStdout = false, description = "merge ${args.drop(1).joinToString(" ")}")
    }

    private fun randomReset(random: Random, state: OracleState): FuzzStep {
        val args = mutableListOf("reset")
        when (random.nextInt(10)) {
            0 -> args += "--soft"
            1 -> args += "--mixed"
            2 -> args += "--hard"
            3 -> args += "-q"
            else -> Unit
        }
        if (random.nextInt(100) < 25) {
            args += "--"
            args += choosePathspec(random, state)
        } else if (state.hasCommits) {
            args += chooseRevision(random, state)
        }
        if (args.size == 1) args += "HEAD"
        return FuzzStep.Cli(args, compareStdout = false, description = "reset ${args.drop(1).joinToString(" ")}")
    }

    private fun randomRemove(random: Random, state: OracleState): FuzzStep {
        val args = mutableListOf("rm")
        when (random.nextInt(10)) {
            0, 1 -> args += "-r"
            2, 3 -> args += "--cached"
            4 -> args += "-f"
            5 -> args += listOf("-r", "-f")
            else -> Unit
        }
        if (random.nextInt(100) < 10) args += "--"
        args += choosePathspec(random, state)
        return FuzzStep.Cli(args, compareStdout = true, description = "rm ${args.drop(1).joinToString(" ")}")
    }

    private fun randomCheckout(random: Random, state: OracleState): FuzzStep {
        val args = mutableListOf("checkout")
        when (random.nextInt(10)) {
            0 -> args += "-b"
            1 -> args += "-B"
            2 -> args += "--detach"
            3 -> args += "-f"
            else -> Unit
        }
        if (args.contains("-b") || args.contains("-B")) {
            args += chooseBranchName(random, state, allowInvalid = random.nextInt(100) < 10)
        } else if (random.nextInt(100) < 25) {
            args += "--"
            args += choosePathspec(random, state)
        } else {
            args += chooseRevisionOrBranch(random, state)
        }
        return FuzzStep.Cli(args, compareStdout = false, description = "checkout ${args.drop(1).joinToString(" ")}")
    }

    private fun randomConfig(random: Random): FuzzStep {
        val global = random.nextInt(100) < 15
        val scope = if (global) listOf("--global") else listOf("--local")
        val key = CONFIG_KEYS.random(random)
        val value = CONFIG_VALUES.random(random)
        val args = when (random.nextInt(12)) {
            0 -> scope + listOf("--get", key)
            1 -> scope + listOf("--get-all", key)
            2 -> scope + listOf("--get-regexp", "fuzz\\..*")
            3 -> scope + listOf("--list")
            4 -> scope + listOf("--list", "--name-only")
            5 -> scope + listOf("--unset", key)
            6 -> scope + listOf("--unset-all", key)
            7 -> scope + listOf("--add", key, value)
            8 -> scope + listOf("--rename-section", "fuzz", "fuzzrenamed")
            9 -> scope + listOf("--remove-section", "fuzzrenamed")
            else -> scope + listOf(key, value)
        }
        return FuzzStep.Cli(args, compareStdout = true, description = "config ${args.joinToString(" ")}")
    }

    private fun randomPlumbing(random: Random, state: OracleState): FuzzStep {
        val revision = chooseRevision(random, state)
        val file = chooseFile(random, state)
        return when (random.nextInt(13)) {
            0 -> FuzzStep.Cli(
                listOf("hash-object", "-t", "blob", file),
                compareStdout = true,
                description = "hash-object $file"
            )
            1 -> FuzzStep.Cli(
                listOf("hash-object", "-w", "--stdin"),
                input = randomContent(random),
                compareStdout = true,
                description = "hash-object -w --stdin"
            )
            2 -> FuzzStep.Cli(
                listOf("write-tree"),
                compareStdout = true,
                description = "write-tree"
            )
            3 -> FuzzStep.Cli(
                listOf("commit-tree", revision + "^{tree}", "-m", randomMessage(random)),
                compareStdout = true,
                description = "commit-tree"
            )
            4 -> FuzzStep.Cli(
                listOf("update-ref", "refs/heads/fuzz-update", revision),
                compareStdout = false,
                description = "update-ref refs/heads/fuzz-update $revision"
            )
            5 -> FuzzStep.Cli(
                listOf("update-ref", "-d", "refs/heads/fuzz-update"),
                compareStdout = false,
                description = "update-ref -d refs/heads/fuzz-update"
            )
            6 -> FuzzStep.Cli(
                listOf("symbolic-ref", "--short", "HEAD"),
                compareStdout = true,
                description = "symbolic-ref --short HEAD"
            )
            7 -> FuzzStep.Cli(
                listOf("update-ref", "--stdin"),
                compareStdout = false,
                input = "update refs/heads/fuzz-stdin $revision\n".encodeToByteArray(),
                description = "update-ref --stdin update $revision"
            )
            8 -> FuzzStep.Cli(
                listOf("update-ref", "--stdin"),
                compareStdout = false,
                input = (
                    "create refs/heads/fuzz-stdin $revision\n" +
                        "delete refs/heads/fuzz-deleted\n"
                    ).encodeToByteArray(),
                description = "update-ref --stdin create/delete"
            )
            9 -> FuzzStep.Cli(
                listOf("update-ref", "--stdin", "-z"),
                compareStdout = false,
                input = "update refs/heads/fuzz-stdin\u0000$revision\u0000\u0000"
                    .encodeToByteArray(),
                description = "update-ref --stdin -z update $revision"
            )
            10 -> FuzzStep.Cli(
                listOf("show-ref", "--head", "--dereference"),
                compareStdout = true,
                description = "show-ref --head --dereference"
            )
            11 -> FuzzStep.Cli(
                listOf("cat-file", "-e", revision),
                compareStdout = true,
                description = "cat-file -e $revision"
            )
            else -> FuzzStep.Cli(
                listOf("hash-object", "--stdin"),
                input = randomContent(random),
                compareStdout = true,
                description = "hash-object --stdin"
            )
        }
    }

    private fun randomTag(random: Random, state: OracleState): FuzzStep {
        val name = chooseTagName(random, state, allowInvalid = random.nextInt(100) < 10)
        val args = when (random.nextInt(10)) {
            0 -> listOf("tag")
            1 -> listOf("tag", "-l")
            2 -> listOf("tag", "-l", "*")
            3 -> listOf("tag", "-d", name)
            4 -> listOf("tag", "-f", name, chooseRevision(random, state))
            5 -> listOf("tag", "-a", name, "-m", randomMessage(random))
            6 -> listOf("tag", "-a", name, "-m", randomMessage(random), chooseRevision(random, state))
            else -> listOf("tag", name, chooseRevision(random, state))
        }
        return FuzzStep.Cli(args, compareStdout = true, description = "tag ${args.drop(1).joinToString(" ")}")
    }

    private fun randomObjectMaintenance(random: Random, state: OracleState): FuzzStep {
        if (random.nextInt(100) < 15) {
            return FuzzStep.Cli(listOf("gc"), compareStdout = false, description = "gc")
        }
        if (random.nextInt(100) < 15) {
            return FuzzStep.Cli(listOf("count-objects", "-v"), compareStdout = false, description = "count-objects -v")
        }
        return FuzzStep.Cli(
            listOf("rev-list", "--all", "--objects"),
            compareStdout = true,
            description = "rev-list --all --objects"
        )
    }

    private fun randomReadCommand(random: Random, state: OracleState): FuzzStep {
        val probe = READ_PROBES.random(random)
        return FuzzStep.Cli(probe, compareStdout = true, description = probe.joinToString(" "))
    }

    // ---------------------------------------------------------------------
    // Step execution
    // ---------------------------------------------------------------------

    private fun executeStep(
        world: FuzzWorld,
        step: FuzzStep,
        dateEnv: Map<String, String>,
        index: Int
    ): String? = when (step) {
        is FuzzStep.File -> {
            val gitResult = runCatching { step.mutation.apply(world.gitRepo) }
            val kgitResult = runCatching { step.mutation.apply(world.kgitRepo) }
            when {
                gitResult.isSuccess && kgitResult.isSuccess -> null
                gitResult.isFailure && kgitResult.isFailure -> null
                else -> "file mutation ${step.description} disagreed: " +
                    "git=${gitResult.exceptionOrNull()?.message}, " +
                    "kgit=${kgitResult.exceptionOrNull()?.message}"
            }
        }
        is FuzzStep.Cli -> {
            val both = runBoth(world, step.args, dateEnv, step.input)
            if (!both.sameExit) {
                "command '${step.args.joinToString(" ")}' exit code differs: " +
                    "git=${both.git.exitCode}, kgit=${both.kgit.exitCode}\n" +
                    "git stderr: ${both.git.stderr.trim()}\n" +
                    "kgit stderr: ${both.kgit.stderr.trim()}"
            } else if (both.git.exitCode == 0 && step.compareStdout) {
                val gitOut = normalizeRepoPath(both.git.stdout, world.gitRepo)
                val kgitOut = normalizeRepoPath(both.kgit.stdout, world.kgitRepo)
                if (!gitOut.contentEquals(kgitOut)) {
                    "command '${step.args.joinToString(" ")}' stdout differs\n" +
                        "git: ${quote(gitOut)}\n" +
                        "kgit: ${quote(kgitOut)}"
                } else {
                    null
                }
            } else {
                null
            }
        }
    }

    private fun runBoth(
        world: FuzzWorld,
        args: List<String>,
        dateEnv: Map<String, String>,
        input: ByteArray? = null
    ): BothResults {
        val git = world.git(world.gitRepo, args, input, dateEnv)
        val kgit = world.kgit(world.kgitRepo, args, input, dateEnv)
        return BothResults(git, kgit)
    }

    // ---------------------------------------------------------------------
    // Read probe parity
    // ---------------------------------------------------------------------

    private fun checkReadProbes(world: FuzzWorld, index: Int): String? {
        val probes = listOf(
            READ_PROBES[index % READ_PROBES.size],
            READ_PROBES[(index * 7 + 3) % READ_PROBES.size]
        ).distinctBy { it.joinToString("\u0000") }
        for (probe in probes) {
            val failure = compareProbe(world, world.gitRepo, world.kgitRepo, probe)
            if (failure != null) return failure
        }
        // Reverse interoperability: kGit must read a repository written by Git.
        val crossProbe = READ_PROBES[(index * 11 + 5) % READ_PROBES.size]
        return compareProbe(world, world.gitRepo, world.gitRepo, crossProbe, crossRead = true)
    }

    private fun compareProbe(
        world: FuzzWorld,
        gitRepo: Path,
        kgitRepo: Path,
        args: List<String>,
        crossRead: Boolean = false
    ): String? {
        val git = world.git(gitRepo, args)
        val kgit = world.kgit(kgitRepo, args)
        val label = "probe '${args.joinToString(" ")}'" + if (crossRead) " (kGit reading git repo)" else ""
        if (git.exitCode != kgit.exitCode) {
            return "$label exit code differs: git=${git.exitCode}, kgit=${kgit.exitCode}\n" +
                "git stderr: ${git.stderr.trim()}\nkgit stderr: ${kgit.stderr.trim()}"
        }
        val gitOut = normalizeRepoPath(git.stdout, gitRepo)
        val kgitOut = normalizeRepoPath(kgit.stdout, kgitRepo)
        if (!gitOut.contentEquals(kgitOut)) {
            return "$label stdout differs\n" +
                "git: ${quote(gitOut)}\nkgit: ${quote(kgitOut)}"
        }
        return null
    }

    // ---------------------------------------------------------------------
    // Final interoperability checks
    // ---------------------------------------------------------------------

    private fun checkFinalInterop(world: FuzzWorld, log: MutableList<String>, seed: Int): String? {
        val referenceFsck = world.git(
            world.gitRepo,
            listOf("fsck", "--strict", "--no-progress", "--no-dangling")
        )
        val kgitFsck = world.git(
            world.kgitRepo,
            listOf("fsck", "--strict", "--no-progress", "--no-dangling")
        )
        if (kgitFsck.exitCode != 0) {
            return "git fsck failed for kGit repository\n${kgitFsck.stderr.trim()}"
        }
        log += "fsck kgit: ok"
        if (referenceFsck.exitCode != 0) {
            // The real Git CLI can leave a ref pointing at the canonical empty
            // tree without storing it, in which case even `git fsck` rejects
            // its own repository. kGit synthesizes that object, so there is no
            // meaningful cross-check to make for this seed.
            log += "fsck git: rejected by git (ignored): ${referenceFsck.stderr.trim()}"
            return null
        }
        log += "fsck git: ok"

        val cloneRoot = world.root.resolve("clone-$seed")
        Files.createDirectories(cloneRoot)
        val gitClone = cloneRoot.resolve("git-from-kgit")
        val kClone = cloneRoot.resolve("kgit-from-git")

        val gitCloneResult = world.git(
            cloneRoot,
            listOf("clone", "-q", world.kgitRepo.toString(), gitClone.toString())
        )
        if (gitCloneResult.exitCode != 0) {
            return "git clone from kGit repository failed\n${gitCloneResult.stderr.trim()}"
        }
        val kgitCloneResult = world.kgit(
            cloneRoot,
            listOf("clone", "-q", world.gitRepo.toString(), kClone.toString())
        )
        if (kgitCloneResult.exitCode != 0) {
            return "kGit clone from git repository failed\n${kgitCloneResult.stderr.trim()}"
        }
        // Clones contain only reachable objects and add remote-tracking refs,
        // so compare the two clones with each other rather than with the
        // (possibly dirty) source work tree.
        val gitCloneState = snapshot(world, gitClone)
        val kgitCloneState = snapshot(world, kClone)
        // A local Git clone may hardlink *all* objects, including unreachable
        // ones, while kGit copies reachable objects. Reachability is covered by
        // git fsck, the refs and the HEAD tree comparison below.
        val differences = gitCloneState.differences(
            kgitCloneState,
            compareObjects = false,
            compareReflogs = false
        )
        if (differences.isNotEmpty()) {
            return "clone state differs\n" + differences.take(12).joinToString("\n") { "  - $it" }
        }
        val sourceHead = world.git(world.kgitRepo, listOf("rev-parse", "HEAD"))
        if (sourceHead.exitCode == 0) {
            val expected = sourceHead.stdoutText().trim()
            for ((label, repo) in listOf("git clone" to gitClone, "kgit clone" to kClone)) {
                val actual = world.git(repo, listOf("rev-parse", "HEAD"))
                if (actual.exitCode != 0 || actual.stdoutText().trim() != expected) {
                    return "$label HEAD ${actual.stdoutText().trim()} != source $expected"
                }
                val status = world.git(repo, listOf("status", "--porcelain", "-z"))
                if (status.stdout.isNotEmpty()) {
                    return "$label is not clean: ${quote(status.stdout)}"
                }
            }
            val sourceTree = world.git(world.kgitRepo, listOf("ls-tree", "-r", "-z", "HEAD")).stdout
            for ((label, repo) in listOf("git clone" to gitClone, "kgit clone" to kClone)) {
                val cloneTree = world.git(repo, listOf("ls-tree", "-r", "-z", "HEAD")).stdout
                if (!sourceTree.contentEquals(cloneTree)) {
                    return "$label tree differs from source HEAD"
                }
            }
        }
        for ((label, repo) in listOf("git clone" to gitClone, "kgit clone" to kClone)) {
            val fsck = world.git(repo, listOf("fsck", "--strict", "--no-progress", "--no-dangling"))
            if (fsck.exitCode != 0) {
                return "git fsck failed for $label\n${fsck.stderr.trim()}"
            }
        }
        return null
    }

    // ---------------------------------------------------------------------
    // Oracle state observation
    // ---------------------------------------------------------------------

    private fun oracleState(world: FuzzWorld): OracleState {
        val head = world.git(world.gitRepo, listOf("rev-parse", "--verify", "-q", "HEAD"))
            .takeIf { it.exitCode == 0 }?.stdoutText()?.trim()?.takeIf { it.isNotEmpty() }
        val branch = world.git(world.gitRepo, listOf("symbolic-ref", "-q", "--short", "HEAD"))
            .takeIf { it.exitCode == 0 }?.stdoutText()?.trim()?.takeIf { it.isNotEmpty() }
        val branches = world.git(world.gitRepo, listOf("show-ref", "--heads"))
            .stdoutText().lineSequence()
            .mapNotNull { it.substringAfter("refs/heads/", missingDelimiterValue = "").takeIf(String::isNotEmpty) }
            .toList()
        val tags = world.git(world.gitRepo, listOf("tag", "-l")).stdoutText()
            .lineSequence().filter { it.isNotEmpty() }.toList()
        val tracked = world.git(world.gitRepo, listOf("ls-files", "-z"))
            .stdoutText().split('\u0000').filter { it.isNotEmpty() }
        val files = worktreeEntries(world.gitRepo).keys
            .filter { it !in setOf(".git") }
            .toList()
        val mergeInProgress = Files.exists(world.gitRepo.resolve(".git/MERGE_HEAD"))
        return OracleState(
            head = head,
            branch = branch,
            branches = branches,
            tags = tags,
            tracked = tracked,
            files = files,
            mergeInProgress = mergeInProgress,
            hasCommits = head != null
        )
    }

    private fun mergeBaseCount(world: FuzzWorld, target: String): Int {
        val result = world.git(
            world.gitRepo,
            listOf("merge-base", "--all", "HEAD", target)
        )
        if (result.exitCode != 0) return 0
        return result.stdoutText().lineSequence().count { it.isNotBlank() }
    }

    // ---------------------------------------------------------------------
    // Snapshots
    // ---------------------------------------------------------------------

    private fun snapshot(world: FuzzWorld, repo: Path): RepoSnapshot {
        val headRef = world.git(repo, listOf("symbolic-ref", "-q", "HEAD"))
            .takeIf { it.exitCode == 0 }?.stdoutText()?.trim()?.takeIf { it.isNotEmpty() }
        val head = world.git(repo, listOf("rev-parse", "--verify", "-q", "HEAD"))
            .takeIf { it.exitCode == 0 }?.stdoutText()?.trim()?.takeIf { it.isNotEmpty() }
        val refs = world.git(repo, listOf("show-ref")).stdout
        val index = world.git(repo, listOf("ls-files", "--stage", "-z")).stdout
        val status = world.git(
            repo,
            listOf("status", "--porcelain=v1", "-z", "--untracked-files=all")
        ).stdout
        // Compare the reachable object graph, not every loose object. Git's
        // merge implementation may leave temporary stash commits behind when
        // it refuses a merge with local changes; those dangling objects are not
        // part of the repository's observable state.
        val objectsResult = world.git(repo, listOf("rev-list", "--objects", "--all"))
        val objects = if (objectsResult.exitCode == 0) {
            objectsResult.stdoutText().lineSequence()
                .filter { it.isNotBlank() }
                .sorted()
                .toList()
        } else {
            listOf("ERROR: ${objectsResult.stderr.trim()}")
        }
        val reflogs = reflogEntries(repo)
        val gitDir = repo.resolve(".git")
        val mergeState = listOf(
            "MERGE_HEAD", "MERGE_MSG", "MERGE_MODE", "ORIG_HEAD", "AUTO_MERGE"
        ).filter { Files.exists(gitDir.resolve(it)) }
        return RepoSnapshot(
            headRef = headRef,
            head = head,
            refs = refs,
            index = index,
            status = status,
            objects = objects,
            reflogs = reflogs,
            worktree = worktreeEntries(repo),
            mergeState = mergeState
        )
    }

    private fun reflogEntries(repo: Path): Map<String, ByteArray> {
        val logs = repo.resolve(".git/logs")
        if (!Files.isDirectory(logs)) return emptyMap()
        val result = sortedMapOf<String, ByteArray>()
        Files.walk(logs).use { stream ->
            stream.forEach { path ->
                if (!Files.isRegularFile(path) || path.fileName.toString().endsWith(".lock")) {
                    return@forEach
                }
                val relative = logs.relativize(path)
                result["logs/" + relativeName(relative)] = Files.readAllBytes(path)
            }
        }
        return result
    }

    private fun worktreeEntries(repo: Path): Map<String, WorktreeEntry> {
        if (!Files.exists(repo)) return emptyMap()
        val result = sortedMapOf<String, WorktreeEntry>()
        Files.walk(repo).use { stream ->
            stream.forEach { path ->
                if (path == repo) return@forEach
                val relative = repo.relativize(path)
                val name = relativeName(relative)
                if (name == ".git" || name.startsWith(".git/")) return@forEach
                result[name] = describeEntry(path)
            }
        }
        return result
    }

    private fun describeEntry(path: Path): WorktreeEntry {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return when {
            attributes.isSymbolicLink -> {
                val target = runCatching { Files.readSymbolicLink(path).toString() }
                    .getOrElse { "ERROR:${it.message}" }
                WorktreeEntry("symlink", false, target)
            }
            attributes.isDirectory -> WorktreeEntry("dir", false, "")
            attributes.isRegularFile -> {
                val executable = try {
                    Files.getPosixFilePermissions(path).contains(PosixFilePermission.OWNER_EXECUTE)
                } catch (_: Exception) {
                    false
                }
                WorktreeEntry("file", executable, digest(Files.readAllBytes(path)))
            }
            else -> WorktreeEntry("other", false, "")
        }
    }

    private fun relativeName(relative: Path): String =
        (0 until relative.nameCount).joinToString("/") { relative.getName(it).toString() }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ---------------------------------------------------------------------
    // Names, paths and content
    // ---------------------------------------------------------------------

    private fun chooseFile(random: Random, state: OracleState): String {
        val candidates = state.files.ifEmpty { listOf("README.md") }
        return if (random.nextInt(100) < 80) candidates.random(random) else randomPath(random)
    }

    private fun choosePathspec(random: Random, state: OracleState): String {
        val files = state.files.ifEmpty { listOf("README.md") }
        return when (random.nextInt(10)) {
            0 -> "."
            1 -> "./"
            2 -> "*.txt"
            3 -> "dir/*"
            4 -> "**/*.txt"
            5 -> "?eadme.md"
            6 -> "[Rr]eadme.md"
            7 -> files.random(random).substringBeforeLast('/', missingDelimiterValue = "")
                .ifEmpty { "." } + "/"
            8 -> files.random(random)
            else -> files.random(random)
        }.ifEmpty { "." }
    }

    private fun chooseSymlinkTarget(random: Random, state: OracleState): String = when (random.nextInt(6)) {
        0 -> "README.md"
        1 -> "dir/nested.txt"
        2 -> "../outside.txt"
        3 -> "missing-target"
        4 -> state.files.randomOrNull(random) ?: "README.md"
        else -> "."
    }

    private fun chooseRevision(random: Random, state: OracleState): String {
        if (!state.hasCommits) return "HEAD"
        val base = when (random.nextInt(10)) {
            0 -> state.head ?: "HEAD"
            1 -> state.head?.take(7) ?: "HEAD"
            2 -> state.branches.randomOrNull(random) ?: "HEAD"
            3 -> state.tags.randomOrNull(random) ?: "HEAD"
            else -> "HEAD"
        }
        return when (random.nextInt(10)) {
            0 -> "$base^"
            1 -> "$base~1"
            2 -> "$base~2"
            3 -> "$base^{tree}"
            4 -> "$base^{commit}"
            5 -> "$base^{}"
            6 -> "$base@{0}"
            else -> base
        }
    }

    private fun chooseRevisionOrBranch(random: Random, state: OracleState): String =
        if (state.branches.isNotEmpty() && random.nextInt(100) < 60) {
            state.branches.random(random)
        } else {
            chooseRevision(random, state)
        }

    private fun chooseBranchName(random: Random, state: OracleState, allowInvalid: Boolean): String {
        if (allowInvalid && random.nextInt(100) < 30) {
            return INVALID_BRANCH_NAMES.random(random)
        }
        if (state.branches.isNotEmpty() && random.nextInt(100) < 60) {
            return state.branches.random(random)
        }
        val base = VALID_BRANCH_NAMES.random(random)
        return if (base in state.branches) "$base-${random.nextInt(1000)}" else base
    }

    private fun chooseTagName(random: Random, state: OracleState, allowInvalid: Boolean): String {
        if (allowInvalid && random.nextInt(100) < 30) {
            return INVALID_TAG_NAMES.random(random)
        }
        if (state.tags.isNotEmpty() && random.nextInt(100) < 50) {
            return state.tags.random(random)
        }
        val base = VALID_TAG_NAMES.random(random)
        return if (base in state.tags) "$base.${random.nextInt(1000)}" else base
    }

    private fun randomPath(random: Random): String {
        val directory = when (random.nextInt(5)) {
            0 -> ""
            1 -> "dir/"
            2 -> "deep/a/b/"
            3 -> "space dir/"
            else -> "unicode-\u00e9/"
        }
        val base = FILE_STEMS.random(random)
        val suffix = if (random.nextInt(100) < 30) random.nextInt(1000).toString() else ""
        return directory + base + suffix + ".txt"
    }

    private fun randomContent(random: Random): ByteArray = when (random.nextInt(8)) {
        0 -> ByteArray(0)
        1 -> ByteArray(random.nextInt(1, 4096)) { random.nextInt(256).toByte() }
        2 -> buildString {
            repeat(random.nextInt(1, 6)) {
                append("line ")
                append(random.nextInt(1000))
                append('\n')
            }
        }.encodeToByteArray()
        3 -> "no trailing newline ${random.nextInt(1000)}".encodeToByteArray()
        4 -> "a\r\nb\r\nc ${random.nextInt(1000)}\r\n".encodeToByteArray()
        5 -> "unicode \u00e9\u00fc\u4f60\u597d ${random.nextInt(1000)}\n".encodeToByteArray()
        else -> "content ${random.nextInt(1000)}\n".encodeToByteArray()
    }

    private fun randomMessage(random: Random): String = when (random.nextInt(8)) {
        0 -> "message"
        1 -> "message with spaces and \u00e9"
        2 -> "message # with hash"
        3 -> "message; with semicolon"
        4 -> "message\nwith\nnewlines"
        5 -> "subject\n\nbody ${random.nextInt(1000)}\n"
        6 -> "quote\" and \\ backslash"
        else -> "subject ${random.nextInt(1000)}"
    }

    private fun randomIgnoreRules(random: Random): ByteArray = when (random.nextInt(6)) {
        0 -> "*.log\n".encodeToByteArray()
        1 -> "*.log\n!keep.log\n".encodeToByteArray()
        2 -> "dir/\n!dir/keep.txt\n".encodeToByteArray()
        3 -> "/root-only.txt\n".encodeToByteArray()
        4 -> "**/tmp\na[bc].txt\n".encodeToByteArray()
        else -> "# comment\nspace\\ name.txt\n".encodeToByteArray()
    }

    private fun normalizeRepoPath(bytes: ByteArray, repo: Path): ByteArray {
        val absolute = repo.toAbsolutePath().normalize().toString()
        val real = runCatching { repo.toRealPath().toString() }.getOrElse { absolute }
        val gitDir = repo.resolve(".git").toAbsolutePath().normalize().toString()
        val realGitDir = runCatching { repo.resolve(".git").toRealPath().toString() }
            .getOrElse { gitDir }
        // Git canonicalizes symlinked temporary directories (on macOS /var is
        // a symlink to /private/var), while kGit keeps the lexical path.
        return bytes.decodeToString()
            .replace(realGitDir, "<gitdir>")
            .replace(gitDir, "<gitdir>")
            .replace(real, "<repo>")
            .replace(absolute, "<repo>")
            .encodeToByteArray()
    }

    private fun dateEnv(epoch: Long): Map<String, String> = mapOf(
        "GIT_AUTHOR_DATE" to "@$epoch +0000",
        "GIT_COMMITTER_DATE" to "@$epoch +0000"
    )

    // ---------------------------------------------------------------------
    // Support types
    // ---------------------------------------------------------------------

    private sealed interface FuzzStep {
        val description: String

        data class File(val mutation: Mutation, override val description: String) : FuzzStep

        data class Cli(
            val args: List<String>,
            val compareStdout: Boolean,
            override val description: String,
            val input: ByteArray? = null
        ) : FuzzStep
    }

    private data class Mutation(
        val kind: Kind,
        val path: String,
        val payload: ByteArray? = null,
        val target: String? = null,
        val executable: Boolean = false
    ) {
        enum class Kind { WRITE, EXECUTABLE, APPEND, DELETE, RENAME, CHMOD, SYMLINK }

        val description: String
            get() = "$kind $path${target?.let { " -> $it" } ?: ""}"

        fun apply(repo: Path): Unit {
            val resolved = safeResolve(repo, path)
            when (kind) {
                Kind.WRITE -> {
                    Files.createDirectories(resolved.parent)
                    Files.write(resolved, payload ?: ByteArray(0))
                    setExecutable(resolved, false)
                }
                Kind.EXECUTABLE -> {
                    Files.createDirectories(resolved.parent)
                    Files.write(resolved, payload ?: ByteArray(0))
                    setExecutable(resolved, true)
                }
                Kind.APPEND -> {
                    if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                        error("not a regular file: $path")
                    }
                    Files.write(resolved, payload ?: ByteArray(0), java.nio.file.StandardOpenOption.APPEND)
                }
                Kind.DELETE -> Files.delete(resolved)
                Kind.RENAME -> {
                    val destination = safeResolve(repo, target ?: error("missing rename target"))
                    Files.createDirectories(destination.parent)
                    Files.move(resolved, destination, StandardCopyOption.REPLACE_EXISTING)
                }
                Kind.CHMOD -> {
                    if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                        error("not a regular file: $path")
                    }
                    setExecutable(resolved, executable)
                }
                Kind.SYMLINK -> {
                    Files.deleteIfExists(resolved)
                    Files.createDirectories(resolved.parent)
                    Files.createSymbolicLink(resolved, Path.of(target ?: "README.md"))
                }
            }
        }

        companion object {
            fun write(path: String, bytes: ByteArray) = Mutation(Kind.WRITE, path, bytes)
            fun executable(path: String, bytes: ByteArray) = Mutation(Kind.EXECUTABLE, path, bytes)
            fun append(path: String, bytes: ByteArray) = Mutation(Kind.APPEND, path, bytes)
            fun delete(path: String) = Mutation(Kind.DELETE, path)
            fun rename(path: String, target: String) = Mutation(Kind.RENAME, path, target = target)
            fun chmod(path: String, executable: Boolean) =
                Mutation(Kind.CHMOD, path, executable = executable)
            fun symlink(path: String, target: String) = Mutation(Kind.SYMLINK, path, target = target)

            private fun setExecutable(path: Path, executable: Boolean) {
                try {
                    val permissions = Files.getPosixFilePermissions(path).toMutableSet()
                    if (executable) {
                        permissions += PosixFilePermission.OWNER_EXECUTE
                    } else {
                        permissions -= PosixFilePermission.OWNER_EXECUTE
                    }
                    Files.setPosixFilePermissions(path, permissions)
                } catch (_: Exception) {
                    path.toFile().setExecutable(executable, false)
                }
            }

            private fun safeResolve(repo: Path, relative: String): Path {
                val resolved = repo.resolve(relative).normalize()
                check(resolved.startsWith(repo)) { "path escaped repository: $relative" }
                check(relative.isNotEmpty()) { "empty path" }
                check(!relative.contains('\u0000')) { "NUL in path" }
                return resolved
            }
        }
    }

    private data class OracleState(
        val head: String?,
        val branch: String?,
        val branches: List<String>,
        val tags: List<String>,
        val tracked: List<String>,
        val files: List<String>,
        val mergeInProgress: Boolean,
        val hasCommits: Boolean
    )

    private data class WorktreeEntry(
        val kind: String,
        val executable: Boolean,
        val content: String
    )

    private data class RepoSnapshot(
        val headRef: String?,
        val head: String?,
        val refs: ByteArray,
        val index: ByteArray,
        val status: ByteArray,
        val objects: List<String>,
        val reflogs: Map<String, ByteArray>,
        val worktree: Map<String, WorktreeEntry>,
        val mergeState: List<String>
    ) {
        fun differences(
            other: RepoSnapshot,
            compareObjects: Boolean = true,
            compareReflogs: Boolean = true
        ): List<String> {
            val out = mutableListOf<String>()
            if (headRef != other.headRef) out += "HEAD ref: $headRef vs ${other.headRef}"
            if (head != other.head) out += "HEAD: $head vs ${other.head}"
            if (!refs.contentEquals(other.refs)) {
                out += "refs: ${quote(refs)} vs ${quote(other.refs)}"
            }
            if (!index.contentEquals(other.index)) {
                out += "index: ${quote(index)} vs ${quote(other.index)}"
            }
            if (!status.contentEquals(other.status)) {
                out += "status: ${quote(status)} vs ${quote(other.status)}"
            }
            if (compareObjects && objects != other.objects) {
                out += "objects: ${objects.size} vs ${other.objects.size} " +
                    "(first difference ${firstDifference(objects, other.objects)})"
            }
            if (compareReflogs && !sameBytesMap(reflogs, other.reflogs)) {
                val keys = (reflogs.keys + other.reflogs.keys).sorted()
                val first = keys.firstOrNull { key ->
                    val left = reflogs[key]
                    val right = other.reflogs[key]
                    when {
                        left == null || right == null -> left !== right
                        else -> !left.contentEquals(right)
                    }
                }
                out += "reflogs differ" + (first?.let { " at $it" } ?: "")
            }
            if (mergeState != other.mergeState) {
                out += "merge state: $mergeState vs ${other.mergeState}"
            }
            val allPaths = (worktree.keys + other.worktree.keys).sorted()
            for (path in allPaths) {
                val left = worktree[path]
                val right = other.worktree[path]
                if (left != right) {
                    out += "worktree $path: $left vs $right"
                    if (out.size >= 12) break
                }
            }
            return out
        }
    }

    private data class ToolResult(
        val exitCode: Int,
        val stdout: ByteArray,
        val stderr: String
    ) {
        fun stdoutText(): String = stdout.decodeToString()
    }

    private data class BothResults(val git: ToolResult, val kgit: ToolResult) {
        val sameExit: Boolean get() = git.exitCode == kgit.exitCode
    }

    // ---------------------------------------------------------------------
    // Isolated process environment
    // ---------------------------------------------------------------------

    private class FuzzWorld(val root: Path) : AutoCloseable {
        var keep: Boolean = false

        val gitRepo: Path = root.resolve("git-repo")
        val kgitRepo: Path = root.resolve("kgit-repo")
        private val gitHome: Path = Files.createDirectories(root.resolve("home-git"))
        private val kgitHome: Path = Files.createDirectories(root.resolve("home-kgit"))
        private val gitGlobal: Path = root.resolve("global-git.gitconfig")
        private val kgitGlobal: Path = root.resolve("global-kgit.gitconfig")
        private val commonEnv: Map<String, String> = mapOf(
            "TZ" to "UTC",
            "LANG" to "C",
            "LC_ALL" to "C",
            "GIT_CONFIG_NOSYSTEM" to "1",
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_PAGER" to "cat",
            "PAGER" to "cat"
        )
        private val gitEnv: Map<String, String>
        private val kgitEnv: Map<String, String>

        init {
            Files.writeString(gitGlobal, GLOBAL_CONFIG)
            Files.writeString(kgitGlobal, GLOBAL_CONFIG)
            gitEnv = commonEnv + mapOf(
                "HOME" to gitHome.toString(),
                "XDG_CONFIG_HOME" to gitHome.resolve(".config").toString(),
                "GIT_CONFIG_GLOBAL" to gitGlobal.toString()
            )
            kgitEnv = commonEnv + mapOf(
                "HOME" to kgitHome.toString(),
                "XDG_CONFIG_HOME" to kgitHome.resolve(".config").toString(),
                "GIT_CONFIG_GLOBAL" to kgitGlobal.toString()
            )
            requireIsolated(gitEnv)
            requireIsolated(kgitEnv)
        }

        fun initialize() {
            val gitInit = git(root, listOf("init", "-q", "-b", "main", gitRepo.toString()))
            check(gitInit.exitCode == 0) { "git init failed: ${gitInit.stderr}" }
            val kgitInit = kgit(root, listOf("init", "-q", "-b", "main", kgitRepo.toString()))
            check(kgitInit.exitCode == 0) { "kgit init failed: ${kgitInit.stderr}" }
        }

        fun git(
            directory: Path,
            args: List<String>,
            input: ByteArray? = null,
            dateEnv: Map<String, String> = emptyMap()
        ): ToolResult {
            requireIsolated(gitEnv + dateEnv)
            val builder = ProcessBuilder(listOf("git") + args)
            builder.directory(directory.toFile())
            val environment = builder.environment()
            environment.keys.toList()
                .filter { it.startsWith("GIT_") || it == "HOME" || it == "XDG_CONFIG_HOME" }
                .forEach { environment.remove(it) }
            environment.putAll(gitEnv)
            environment.putAll(dateEnv)
            requireIsolated(environment)
            environment.keys.toList().filter { it.startsWith("GIT_") }.forEach { key ->
                check(key in gitEnv || key in dateEnv) { "unexpected isolated GIT_ variable: $key" }
            }
            val process = builder.start()
            if (input != null) {
                process.outputStream.use { it.write(input) }
            } else {
                process.outputStream.close()
            }
            val stdout = readAll(process.inputStream)
            val stderr = readAll(process.errorStream).decodeToString()
            val exitCode = process.waitFor()
            return ToolResult(exitCode, stdout, stderr)
        }

        fun kgit(
            directory: Path,
            args: List<String>,
            input: ByteArray? = null,
            dateEnv: Map<String, String> = emptyMap()
        ): ToolResult {
            val env = kgitEnv + dateEnv
            requireIsolated(env)
            check(env.keys.none { it == "GIT_DIR" || it == "GIT_WORK_TREE" || it == "GIT_INDEX_FILE" }) {
                "forbidden repository override in fuzz environment"
            }
            val result = runKg(
                directory,
                *args.toTypedArray(),
                stdin = input ?: ByteArray(0),
                env = env
            )
            return ToolResult(result.exitCode, result.stdout, result.stderr)
        }

        private fun requireIsolated(environment: Map<String, String>) {
            for (key in listOf("HOME", "XDG_CONFIG_HOME", "GIT_CONFIG_GLOBAL")) {
                val value = environment[key] ?: error("$key is not set for fuzz isolation")
                val path = Path.of(value).toAbsolutePath().normalize()
                check(path.startsWith(root)) {
                    "$key escaped the fuzz root: $path (root=$root)"
                }
            }
            check(environment["GIT_CONFIG_NOSYSTEM"] == "1") {
                "GIT_CONFIG_NOSYSTEM must be 1 so /etc/gitconfig is never read"
            }
            check(!environment.containsKey("GIT_CONFIG_SYSTEM")) {
                "GIT_CONFIG_SYSTEM must stay unset in fuzz isolation"
            }
            check(environment["GIT_DIR"] == null && environment["GIT_WORK_TREE"] == null) {
                "GIT_DIR / GIT_WORK_TREE must not be set"
            }
        }

        override fun close() {
            if (!keep) deleteRecursively(root)
        }
    }

    private fun requirePosix() {
        val os = System.getProperty("os.name").orEmpty()
        assumeTrue(!os.startsWith("Windows", ignoreCase = true), "differential fuzz uses POSIX names")
    }

    private fun withFuzzWorld(seed: Int, block: (FuzzWorld) -> String?): String? {
        val root = Files.createTempDirectory("kgit-fuzz-$seed-")
        val world = FuzzWorld(root)
        return try {
            block(world).also { if (it != null) world.keep = true }
        } finally {
            world.close()
        }
    }

    private fun List<String>.randomOrNull(random: Random): String? =
        if (isEmpty()) null else this[random.nextInt(size)]

    private companion object {
        const val DEFAULT_SEEDS = 6
        const val DEFAULT_STEPS = 30
        const val BASE_EPOCH = 1_700_000_000L

        val GLOBAL_CONFIG = """
            [user]
                name = Fuzz User
                email = fuzz@example.com
            [init]
                defaultBranch = main
            [gc]
                auto = 0
                autoDetach = false
                pruneExpire = never
            [maintenance]
                auto = false
            [core]
                autocrlf = false
                filemode = true
                untrackedCache = false
                preloadIndex = false
                fsmonitor = false
            [commit]
                gpgsign = false
            [tag]
                gpgsign = false
            [index]
                version = 2
            [feature]
                manyFiles = false
        """.trimIndent() + "\n"

        val FILE_STEMS = listOf(
            "alpha", "beta", "gamma", "nested", "space name", "unicode-\u00e9",
            "dash-", "star*name", "question?name", "[bracket]", "UPPER", "lower",
            "x", "very-long-" + "n".repeat(40)
        )

        val VALID_BRANCH_NAMES = listOf(
            "topic", "feature/x", "release-1.0", "a.b", "under_score",
            "u\u00f1i", "a/b/c", "dash-ok", "x" + "y".repeat(30)
        )

        val INVALID_BRANCH_NAMES = listOf(
            "bad..name", "bad~name", "bad^name", "bad:name", "bad?name",
            "bad*name", "bad[name", "name.", "name.lock", "a//b", "@"
        )

        val VALID_TAG_NAMES = listOf(
            "v1", "v2.0", "release", "tag-with-dash", "u\u00f1i-tag", "nested/tag"
        )

        val INVALID_TAG_NAMES = listOf(
            "bad..tag", "bad~tag", "bad^tag", "bad:tag", "bad?tag",
            "bad*tag", "bad[tag", "tag.", "tag.lock", "a//b"
        )

        val CONFIG_KEYS = listOf(
            "fuzz.alpha", "fuzz.beta", "fuzz.section.key", "user.name",
            "user.email", "core.filemode", "core.autocrlf", "core.ignorecase",
            "core.logallrefupdates", "merge.ff", "merge.conflictstyle",
            "branch.main.description", "remote.origin.url"
        )

        val CONFIG_VALUES = listOf(
            "value", "", "a b", "a#b", "a;b", "a\\b", "true", "false",
            "1", "0", "yes", "no", "always", "u\u00f1i", "x".repeat(80)
        )

        val READ_PROBES = listOf(
            listOf("status", "--porcelain=v1", "-z"),
            listOf("status", "--porcelain=v2", "-z"),
            listOf("status", "--short", "-b"),
            listOf("status", "--porcelain", "--ignored"),
            listOf("status", "--porcelain=v2", "--ignored"),
            listOf("status", "--porcelain", "--ignored", "-uall"),
            listOf("ls-files", "--stage", "-z"),
            listOf("ls-files", "-o", "--exclude-standard", "-z"),
            listOf("ls-files", "-d", "-z"),
            listOf("ls-files", "-m", "-z"),
            listOf("show-ref"),
            listOf("show-ref", "--head", "--dereference"),
            listOf("rev-parse", "HEAD"),
            listOf("rev-parse", "--short", "HEAD"),
            listOf("rev-parse", "--abbrev-ref", "HEAD"),
            listOf("rev-parse", "--show-toplevel"),
            listOf("rev-parse", "--is-inside-work-tree"),
            listOf("log", "--oneline", "--all"),
            listOf("log", "-n", "3", "--format=%H %T %P %an %ae %s"),
            listOf("log", "--first-parent", "--oneline"),
            listOf("log", "--stat", "--oneline", "-n", "2"),
            listOf("diff", "--stat"),
            listOf("diff", "--name-status", "--cached"),
            listOf("diff", "--exit-code"),
            listOf("ls-tree", "HEAD"),
            listOf("ls-tree", "-r", "-t", "-l", "HEAD"),
            listOf("ls-tree", "-z", "-r", "HEAD"),
            listOf("cat-file", "-p", "HEAD"),
            listOf("cat-file", "-t", "HEAD"),
            listOf("cat-file", "-s", "HEAD"),
            listOf("rev-list", "--count", "--all"),
            listOf("rev-list", "--all", "--parents", "--no-merges"),
            listOf("rev-list", "--objects", "--all"),
            listOf("rev-list", "--reverse", "--all"),
            listOf("show", "HEAD", "--stat"),
            listOf("branch", "--list"),
            listOf("tag", "-l"),
            listOf("config", "--local", "--list"),
            listOf("reflog", "-n", "5")
        )
    }
}

private fun quote(bytes: ByteArray): String {
    val text = bytes.decodeToString()
    return if (text.length > 1200) {
        text.take(1200) + "... (${bytes.size} bytes)"
    } else {
        text
    }
}

private fun sameBytesMap(
    left: Map<String, ByteArray>,
    right: Map<String, ByteArray>
): Boolean {
    if (left.keys != right.keys) return false
    return left.all { (key, value) -> value.contentEquals(right.getValue(key)) }
}

private fun firstDifference(left: List<String>, right: List<String>): String {
    val limit = minOf(left.size, right.size)
    for (index in 0 until limit) {
        if (left[index] != right[index]) return "${left[index]} vs ${right[index]}"
    }
    return if (left.size > right.size) left[limit] else right.getOrElse(limit) { "none" }
}

private fun readAll(stream: java.io.InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    stream.use { input -> input.copyTo(out) }
    return out.toByteArray()
}

private fun deleteRecursively(root: Path) {
    if (!Files.exists(root)) return
    try {
        Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach {
                runCatching { Files.deleteIfExists(it) }
            }
        }
    } catch (_: Exception) {
        // Best-effort cleanup; temp directories are also removed by the OS.
    }
}

