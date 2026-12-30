package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest
import org.kgit.core.repo.JvmHostEnvironment
import org.kgit.core.repo.JvmRepository

/**
 * Behavioural interoperability coverage for Wave 3 CLI compatibility fixes.
 */
@MutationTest
class Wave3CliPart1InteropTest {
    private fun initRepo(root: Path, name: String = "repo"): Path {
        val repo = Files.createDirectories(root.resolve(name))
        initGitRepository(repo)
        Files.writeString(repo.resolve("base.txt"), "base\n")
        git(repo, "add", "base.txt")
        git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "initial")
        return repo
    }

    private fun isolatedEnv(home: Path, xdg: Path): Map<String, String> = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to xdg.toString(),
        "GIT_CONFIG_NOSYSTEM" to "1"
    )

    @Test
    fun globalConfigOverridesAndEnvironmentMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)

            // -c accepts multiple values, repeated keys and values containing spaces.
            val cases = listOf(
                arrayOf("-c", "demo.one=1", "config", "--get", "demo.one"),
                arrayOf(
                    "-c", "demo.multi=first",
                    "-c", "demo.multi=second",
                    "config", "--get", "demo.multi"
                ),
                arrayOf(
                    "-c", "demo.multi=first",
                    "-c", "demo.multi=second",
                    "config", "--get-all", "demo.multi"
                ),
                arrayOf("-c", "demo.space=value with spaces", "config", "--get", "demo.space"),
                arrayOf("-c", "user.name=CLI Override", "config", "--get", "user.name"),
                arrayOf("--no-pager", "config", "--get", "user.name"),
                arrayOf(
                    "-C", repo.toString(),
                    "--no-pager",
                    "config", "--get", "user.name"
                )
            )
            for (args in cases) {
                val gitResult = runGit(root, *args, environment = env)
                val kgitResult = runKg(root, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertContentEquals(
                    gitResult.stdout,
                    kgitResult.stdout,
                    args.joinToString(" ")
                )
            }

            // Command-line values appear as command-scope layers last in --list.
            val listArgs = arrayOf(
                "-c", "demo.one=1",
                "-c", "user.name=CLI Override",
                "config", "--list", "--show-origin", "--show-scope"
            )
            val gitList = runGit(repo, *listArgs, environment = env)
            val kgitList = runKg(repo, *listArgs, env = env)
            assertEquals(gitList.exitCode, kgitList.exitCode, kgitList.stderr)
            assertContentEquals(gitList.stdout, kgitList.stdout)
            assertTrue(kgitList.stdoutText().contains("command\tcommand line:\tdemo.one=1"))

            val gitOrigin = runGit(
                repo,
                "-c", "user.name=CLI Override",
                "config", "--get", "--show-origin", "user.name",
                environment = env
            )
            val kgitOrigin = runKg(
                repo,
                "-c", "user.name=CLI Override",
                "config", "--get", "--show-origin", "user.name",
                env = env
            )
            assertEquals(gitOrigin.exitCode, kgitOrigin.exitCode)
            assertContentEquals(gitOrigin.stdout, kgitOrigin.stdout)

            // GIT_CONFIG_COUNT / KEY_* / VALUE_* behave like -c with lower precedence.
            val envOverrides = env + mapOf(
                "GIT_CONFIG_COUNT" to "2",
                "GIT_CONFIG_KEY_0" to "env.one",
                "GIT_CONFIG_VALUE_0" to "from-env",
                "GIT_CONFIG_KEY_1" to "env.two",
                "GIT_CONFIG_VALUE_1" to "second"
            )
            for (args in listOf(
                arrayOf("config", "--get", "env.one"),
                arrayOf("config", "--get", "env.two"),
                arrayOf("config", "--get-all", "env.one"),
                arrayOf(
                    "config", "--list", "--show-origin", "--show-scope"
                ),
                arrayOf("-c", "env.one=from-cli", "config", "--get-all", "env.one")
            )) {
                val gitResult = runGit(repo, *args, environment = envOverrides)
                val kgitResult = runKg(repo, *args, env = envOverrides)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertContentEquals(
                    gitResult.stdout,
                    kgitResult.stdout,
                    args.joinToString(" ")
                )
            }

            // Invalid environment counts fail with the same exit code.
            for (bad in listOf(
                mapOf("GIT_CONFIG_COUNT" to "not-a-number"),
                mapOf("GIT_CONFIG_COUNT" to "1"),
                mapOf(
                    "GIT_CONFIG_COUNT" to "1",
                    "GIT_CONFIG_KEY_0" to "env.one"
                ),
                mapOf(
                    "GIT_CONFIG_COUNT" to "1",
                    "GIT_CONFIG_VALUE_0" to "value"
                ),
                mapOf("GIT_CONFIG_COUNT" to "-1")
            )) {
                val gitResult = runGit(repo, "config", "--get", "env.one", environment = env + bad)
                val kgitResult = runKg(repo, "config", "--get", "env.one", env = env + bad)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    "bad environment $bad: ${kgitResult.stderr}"
                )
            }

            // The override reaches commands, not only config reads.
            Files.writeString(repo.resolve("override.txt"), "override\n")
            assertEquals(0, runKg(repo, "add", "override.txt", env = env).exitCode)
            val commit = runKg(
                repo,
                "-c", "user.name=CLI Author",
                "-c", "user.email=cli-author@example.com",
                "commit", "-q", "-m", "with override",
                env = env
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            assertEquals(
                "CLI Author\u0000cli-author@example.com",
                git(repo, "log", "-1", "--format=%an%x00%ae").trim()
            )
        }
    }

    @Test
    fun configSubcommandFormsMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val kgitRepo = initRepo(root, "kgit-repo")
            val gitRepo = initRepo(root, "git-repo")

            fun both(vararg args: String) {
                val gitResult = runGit(gitRepo, *args, environment = env)
                val kgitResult = runKg(kgitRepo, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertContentEquals(
                    gitResult.stdout,
                    kgitResult.stdout,
                    args.joinToString(" ")
                )
            }

            both("config", "set", "demo.one", "value")
            both("config", "set", "demo.sub.nested", "nested")
            both("config", "set", "--type=int", "demo.num", "0x10")
            both("config", "set", "--type=bool", "demo.bool", "yes")
            both("config", "get", "demo.one")
            both("config", "get", "demo.sub.nested")
            both("config", "get", "--type=int", "demo.num")
            both("config", "get", "--bool", "demo.bool")
            both("config", "get", "--show-origin", "--show-scope", "demo.one")
            both("config", "get", "--default=fallback", "missing.key")
            both("config", "list")
            both("config", "list", "--name-only")
            both("config", "list", "--show-origin", "--show-scope")

            for (repo in listOf(gitRepo, kgitRepo)) {
                git(repo, "config", "--add", "demo.multi", "one")
                git(repo, "config", "--add", "demo.multi", "two")
            }
            both("config", "get", "--all", "demo.multi")
            both("config", "get", "--regexp", "^demo\\.")
            both("config", "unset", "demo.one")
            both("config", "get", "demo.one")
            both("config", "unset", "--all", "demo.multi")
            both("config", "get", "--all", "demo.multi")
            both("config", "unset", "--all", "missing.key")
            both("config", "set", "old.value", "kept")
            both("config", "rename-section", "old", "renamed")
            both("config", "get", "renamed.value")
            both("config", "remove-section", "renamed")
            both("config", "get", "renamed.value")
            both("config", "get", "missing.key")
            both("config", "set", "demo.one")
            both("config", "list", "--local")

            // The task also requires the hyphenated aliases to be accepted.
            // Compare each alias against the equivalent Git 2.56.1 option form
            // so exit code and stdout are verified strictly.
            for ((kgitArgs, gitArgs) in listOf(
                arrayOf("config", "get-all", "demo.sub.nested") to
                    arrayOf("config", "--get-all", "demo.sub.nested"),
                arrayOf("config", "get-regexp", "^demo\\.") to
                    arrayOf("config", "--get-regexp", "^demo\\."),
                arrayOf("config", "unset-all", "demo.none") to
                    arrayOf("config", "--unset-all", "demo.none")
            )) {
                val gitResult = runGit(gitRepo, *gitArgs, environment = env)
                val kgitResult = runKg(kgitRepo, *kgitArgs, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    kgitArgs.joinToString(" ") + ": ${kgitResult.stderr}"
                )
                assertContentEquals(
                    gitResult.stdout,
                    kgitResult.stdout,
                    kgitArgs.joinToString(" ")
                )
            }
            assertEquals(
                "nested\n",
                runKg(kgitRepo, "config", "get-all", "demo.sub.nested", env = env).stdoutText()
            )
        }
    }

    @Test
    fun statusBranchHeadersUpstreamAndDetachedMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val origin = Files.createDirectories(root.resolve("origin"))
            initGitRepository(origin)
            for (index in 1..3) {
                Files.writeString(origin.resolve("file$index.txt"), "content $index\n")
                git(origin, "add", ".")
                git(origin, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "commit $index")
            }
            val work = root.resolve("work")
            git(root, "clone", "-q", origin.toString(), work.toString())
            git(work, "config", "user.name", "Alice Ünïcode")
            git(work, "config", "user.email", "alice@example.com")

            fun assertStatusMatches(vararg args: String) {
                val expected = runGit(work, *args)
                val actual = runKg(work, *args, env = env)
                assertEquals(
                    expected.exitCode,
                    actual.exitCode,
                    args.joinToString(" ") + ": " + actual.stderr
                )
                assertEquals(
                    normalizeGitStatusHintsForKgit(expected.stdoutText()),
                    actual.stdoutText(),
                    args.joinToString(" ")
                )
            }

            fun checkAllFormats() {
                assertStatusMatches("status", "--short", "--branch")
                assertStatusMatches("status", "--porcelain", "--branch")
                assertStatusMatches("status", "--porcelain=v1", "-b")
                assertStatusMatches("status", "--long")
                assertStatusMatches("status")
                assertStatusMatches("status", "--short", "--long")
                assertStatusMatches("status", "--long", "--short")
            }

            // Up to date with the upstream.
            checkAllFormats()

            // Ahead by one and by two commits (singular and plural).
            Files.writeString(work.resolve("local.txt"), "one\n")
            git(work, "add", "local.txt")
            git(work, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "local one")
            checkAllFormats()
            Files.writeString(work.resolve("local.txt"), "two\n")
            git(work, "add", "local.txt")
            git(work, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "local two")
            checkAllFormats()

            // Behind by one commit.
            git(work, "reset", "-q", "--hard", "origin/main~1")
            checkAllFormats()

            // Diverged (ahead and behind).
            git(work, "reset", "-q", "--hard", "origin/main")
            git(work, "reset", "-q", "--hard", "HEAD~1")
            Files.writeString(work.resolve("diverge.txt"), "diverge\n")
            git(work, "add", "diverge.txt")
            git(work, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "diverge")
            checkAllFormats()

            // No upstream configured.
            git(work, "checkout", "-q", "-b", "topic")
            checkAllFormats()

            // Configured upstream that no longer exists.
            git(work, "config", "branch.topic.remote", "origin")
            git(work, "config", "branch.topic.merge", "refs/heads/gone")
            checkAllFormats()

            // Detached at a tag and detached from a moving branch.
            git(work, "config", "--unset", "branch.topic.remote")
            git(work, "config", "--unset", "branch.topic.merge")
            git(work, "tag", "v1", "origin/main~1")
            git(work, "checkout", "-q", "v1")
            checkAllFormats()
            git(work, "checkout", "-q", "origin/main")
            checkAllFormats()
            Files.writeString(work.resolve("detached.txt"), "detached\n")
            git(work, "add", "detached.txt")
            git(work, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "detached later")
            checkAllFormats()

            // Detached without a checkout reflog entry has no display name.
            Files.deleteIfExists(work.resolve(".git/logs/HEAD"))
            checkAllFormats()
        }
    }

    @Test
    fun forEachRefFiltersAcceptSpaceAndEqualsForms() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)
            git(repo, "checkout", "-q", "-b", "side")
            Files.writeString(repo.resolve("side.txt"), "side\n")
            git(repo, "add", "side.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "side")
            git(repo, "checkout", "-q", "main")
            git(repo, "branch", "merged", "HEAD")
            git(repo, "tag", "v1", "HEAD")

            val cases = listOf(
                arrayOf("--format=%(refname)", "--merged", "HEAD"),
                arrayOf("--format=%(refname)", "--merged=HEAD"),
                arrayOf("--format=%(refname)", "--no-merged", "HEAD"),
                arrayOf("--format=%(refname)", "--no-merged=HEAD"),
                arrayOf("--format=%(refname)", "--contains", "HEAD"),
                arrayOf("--format=%(refname)", "--contains=HEAD"),
                arrayOf("--format=%(refname)", "--no-contains", "HEAD"),
                arrayOf("--format=%(refname)", "--no-contains=HEAD"),
                arrayOf("--format=%(refname)", "--points-at", "HEAD"),
                arrayOf("--format=%(refname)", "--points-at=HEAD"),
                arrayOf("--merged", "HEAD", "--format=%(refname)", "refs/heads/main"),
                arrayOf("--format=%(refname)", "--merged", "HEAD", "--no-contains", "HEAD"),
                arrayOf("--format=%(refname)", "--merged"),
                arrayOf("--format=%(refname)", "--no-merged"),
                arrayOf("--format=%(refname)", "--contains"),
                arrayOf("--format=%(refname)", "--no-contains"),
                arrayOf("--points-at"),
                arrayOf("--format=%(refname)", "--merged", "--format=%(refname)"),
                arrayOf("--format=%(refname)", "--contains", "nope"),
                arrayOf("--format=%(refname)", "--merged", "nope")
            )
            for (args in cases) {
                val gitResult = runGit(repo, "for-each-ref", *args, environment = env)
                val kgitResult = runKg(repo, "for-each-ref", *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun forEachRefDateSortUsesNumericEpochs() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = Files.createDirectories(root.resolve("repo"))
            git(repo, "init", "-q", "-b", "main")
            git(repo, "config", "user.name", "Sort Tester")
            git(repo, "config", "user.email", "sort@example.com")

            fun commit(date: String, message: String) {
                val file = repo.resolve("$message.txt")
                Files.writeString(file, "$message\n")
                git(repo, "add", file.fileName.toString())
                runGit(
                    repo,
                    "-c", "commit.gpgsign=false",
                    "commit", "-q", "-m", message,
                    environment = env + mapOf(
                        "GIT_AUTHOR_DATE" to date,
                        "GIT_COMMITTER_DATE" to date
                    )
                ).also { assertEquals(0, it.exitCode, it.stderr) }
            }

            // Years and weekdays are ordered so formatted dates sort differently
            // from their epoch timestamps.
            commit("2001-01-01T00:00:00 +0000", "first")
            commit("2003-01-01T00:00:00 +0000", "third")
            commit("2002-01-01T00:00:00 +0000", "second")
            val tagResult = runGit(
                repo,
                "-c", "tag.gpgSign=false",
                "tag", "-a", "tag2002", "-m", "tag", "HEAD~1",
                environment = env + mapOf(
                    "GIT_AUTHOR_DATE" to "2004-01-01T00:00:00 +0000",
                    "GIT_COMMITTER_DATE" to "2004-01-01T00:00:00 +0000"
                )
            )
            assertEquals(0, tagResult.exitCode, tagResult.stderr)

            val cases = listOf(
                arrayOf("--sort=committerdate", "--format=%(refname)"),
                arrayOf("--sort=-committerdate", "--format=%(refname)"),
                arrayOf("--sort=authordate", "--format=%(refname)"),
                arrayOf("--sort=-authordate", "--format=%(refname)"),
                arrayOf("--sort=taggerdate", "--format=%(refname)"),
                arrayOf("--sort=-taggerdate", "--format=%(refname)"),
                arrayOf("--sort=creatordate", "--format=%(refname)"),
                arrayOf("--sort=-creatordate", "--format=%(refname)"),
                arrayOf(
                    "--sort=creatordate", "--sort=-refname",
                    "--format=%(refname) %(creatordate:unix)"
                )
            )
            for (args in cases) {
                val gitResult = runGit(repo, "for-each-ref", *args, environment = env)
                val kgitResult = runKg(repo, "for-each-ref", *args, env = env)
                assertEquals(gitResult.exitCode, kgitResult.exitCode, kgitResult.stderr)
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun forEachRefSubjectJoinsFirstParagraphLikeGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)

            val message = root.resolve("message.txt")
            Files.writeString(
                message,
                "first line  \nsecond line\n\nbody line\nthird paragraph\n"
            )
            Files.writeString(repo.resolve("multi.txt"), "multi\n")
            git(repo, "add", "multi.txt")
            val commit = runGit(
                repo,
                "-c", "commit.gpgsign=false",
                "commit", "-q", "--cleanup=verbatim", "-F", message.toString(),
                environment = env
            )
            assertEquals(0, commit.exitCode, commit.stderr)
            val tag = runGit(
                repo,
                "-c", "tag.gpgSign=false",
                "tag", "-a", "multi-tag", "--cleanup=verbatim",
                "-F", message.toString(),
                environment = env
            )
            assertEquals(0, tag.exitCode, tag.stderr)

            val args = arrayOf(
                "--format=%(refname) [%(subject)] %(body)",
                "refs/heads/main",
                "refs/tags/multi-tag"
            )
            val gitResult = runGit(repo, "for-each-ref", *args, environment = env)
            val kgitResult = runKg(repo, "for-each-ref", *args, env = env)
            assertEquals(gitResult.exitCode, kgitResult.exitCode, kgitResult.stderr)
            assertEquals(gitResult.stdoutText(), kgitResult.stdoutText())
            assertTrue(
                kgitResult.stdoutText().contains("[first line   second line]"),
                kgitResult.stdoutText()
            )
        }
    }

    @Test
    fun showNoPatchCombinesWithDiffFormattingLikeGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)
            Files.writeString(repo.resolve("changed.txt"), "changed\n")
            git(repo, "add", "changed.txt")
            git(repo, "-c", "commit.gpgsign=false", "commit", "-q", "-m", "second")

            val cases = listOf(
                arrayOf("show", "-s", "--stat", "--no-color"),
                arrayOf("show", "--no-patch", "--stat", "--no-color"),
                arrayOf("show", "-s", "--stat", "--oneline", "--no-color"),
                arrayOf("show", "-s", "--format=%s", "--stat", "--no-color"),
                arrayOf("show", "--stat", "-s", "--no-color"),
                arrayOf("show", "--name-only", "-s", "--no-color"),
                arrayOf("show", "--name-status", "-s", "--no-color"),
                arrayOf("show", "-s", "--name-only", "--no-color"),
                arrayOf("show", "-s", "--name-status", "--no-color"),
                arrayOf("show", "--stat", "-s", "--name-only", "--no-color"),
                arrayOf("show", "--stat", "--name-only", "--no-color"),
                arrayOf("show", "--name-only", "--stat", "--no-color"),
                arrayOf("show", "--stat", "--name-status", "--no-color"),
                arrayOf("show", "--name-status", "--stat", "--no-color")
            )
            for (args in cases) {
                val gitResult = runGit(repo, *args, environment = env)
                val kgitResult = runKg(repo, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    args.joinToString(" ")
                )
                assertEquals(
                    gitResult.stderr,
                    kgitResult.stderr,
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun showMaxCountOptionsPrintMultipleCommitsLikeGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)
            for (index in 1..2) {
                Files.writeString(repo.resolve("c$index.txt"), "content $index\n")
                git(repo, "add", "c$index.txt")
                runGit(
                    repo,
                    "-c", "commit.gpgsign=false",
                    "commit", "-q", "-m", "commit $index",
                    environment = env + mapOf(
                        "GIT_AUTHOR_DATE" to "${2001 + index}-01-01T00:00:00 +0000",
                        "GIT_COMMITTER_DATE" to "${2001 + index}-01-01T00:00:00 +0000"
                    )
                ).also { assertEquals(0, it.exitCode, it.stderr) }
            }

            val cases = listOf(
                arrayOf("show", "-2", "--no-patch", "--oneline"),
                arrayOf("show", "-n", "2", "--no-patch", "--oneline"),
                arrayOf("show", "-n2", "--no-patch", "--oneline"),
                arrayOf("show", "--max-count=2", "--no-patch", "--oneline"),
                arrayOf("show", "--max-count", "2", "--no-patch", "--oneline"),
                arrayOf("show", "-2", "--no-color"),
                arrayOf("show", "-2", "--stat", "--no-color"),
                arrayOf("show", "-2", "--oneline", "--no-color"),
                arrayOf("show", "-2", "--format=%s", "--no-color"),
                arrayOf("show", "-2", "--no-patch", "HEAD~1"),
                arrayOf("show", "-n", "0", "--no-patch", "--oneline"),
                arrayOf("show", "-5", "--no-patch", "--oneline")
            )
            for (args in cases) {
                val gitResult = runGit(repo, *args, environment = env)
                val kgitResult = runKg(repo, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun statusAcceptsLongOptionLikeGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)
            Files.writeString(repo.resolve("dirty.txt"), "dirty\n")

            val cases = listOf(
                arrayOf("status", "--long"),
                arrayOf("status", "--short", "--long"),
                arrayOf("status", "--porcelain", "--long"),
                arrayOf("status", "--long", "--short"),
                arrayOf("status", "--long", "--porcelain")
            )
            for (args in cases) {
                val expected = runGit(repo, *args, environment = env)
                val actual = runKg(repo, *args, env = env)
                assertEquals(expected.exitCode, actual.exitCode, args.joinToString(" "))
                assertEquals(
                    normalizeGitStatusHintsForKgit(expected.stdoutText()),
                    actual.stdoutText(),
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun symbolicRefQuietReasonAndNoRecurseMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)
            git(repo, "branch", "other")
            git(repo, "tag", "v1")

            fun assertReadMatches(vararg args: String) {
                val gitResult = runGit(repo, *args, environment = env)
                val kgitResult = runKg(repo, *args, env = env)
                assertEquals(gitResult.exitCode, kgitResult.exitCode, args.joinToString(" "))
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText(), args.joinToString(" "))
                assertEquals(gitResult.stderr, kgitResult.stderr, args.joinToString(" "))
            }

            git(repo, "symbolic-ref", "refs/heads/chain2", "refs/heads/main")
            git(repo, "symbolic-ref", "refs/heads/chain1", "refs/heads/chain2")
            assertReadMatches("symbolic-ref", "refs/heads/chain1")
            assertReadMatches("symbolic-ref", "--no-recurse", "refs/heads/chain1")
            assertReadMatches("symbolic-ref", "--short", "refs/heads/chain1")
            assertReadMatches("symbolic-ref", "--short", "--no-recurse", "refs/heads/chain1")

            // -q/--quiet is silent with exit 1 for non-symbolic refs.
            git(repo, "checkout", "-q", "--detach")
            assertReadMatches("symbolic-ref", "-q", "HEAD")
            assertReadMatches("symbolic-ref", "--quiet", "HEAD")
            assertReadMatches("symbolic-ref", "-q", "refs/heads/does-not-exist")
            assertReadMatches("symbolic-ref", "HEAD")
            assertReadMatches("symbolic-ref", "refs/tags/v1")

            // Updating a symbolic ref records the -m reason in its reflog.
            val mainId = git(repo, "rev-parse", "refs/heads/main").trim()
            val otherId = git(repo, "rev-parse", "refs/heads/other").trim()
            val update = runKg(
                repo,
                "symbolic-ref", "-m", "kgit alias reason",
                "refs/heads/kgit-alias", "refs/heads/main",
                env = env
            )
            assertEquals(0, update.exitCode, update.stderr)
            assertEquals(
                "$mainId kgit alias reason",
                git(repo, "reflog", "-1", "--format=%H %gs", "refs/heads/kgit-alias").trim()
            )
            val rawFirst = Files.readString(repo.resolve(".git/logs/refs/heads/kgit-alias"))
            assertTrue(rawFirst.startsWith("${"0".repeat(40)} $mainId "))

            val updateExisting = runKg(
                repo,
                "symbolic-ref", "-m", "second alias reason",
                "refs/heads/kgit-alias", "refs/heads/other",
                env = env
            )
            assertEquals(0, updateExisting.exitCode, updateExisting.stderr)
            assertEquals(
                "$otherId second alias reason",
                git(repo, "reflog", "-1", "--format=%H %gs", "refs/heads/kgit-alias").trim()
            )
            val rawSecond = Files.readString(repo.resolve(".git/logs/refs/heads/kgit-alias"))
                .lineSequence().filter { it.isNotEmpty() }.last()
            assertTrue(rawSecond.startsWith("$mainId $otherId "))

            val updateHead = runKg(
                repo,
                "symbolic-ref", "-m", "head switch reason",
                "HEAD", "refs/heads/other",
                env = env
            )
            assertEquals(0, updateHead.exitCode, updateHead.stderr)
            assertEquals(
                "head switch reason",
                git(repo, "reflog", "-1", "--format=%gs", "HEAD").trim()
            )
            assertReadMatches("symbolic-ref", "HEAD")

            val gitMissing = runGit(repo, "symbolic-ref", "-m", environment = env)
            val kgitMissing = runKg(repo, "symbolic-ref", "-m", env = env)
            assertEquals(gitMissing.exitCode, kgitMissing.exitCode)
        }
    }

    @Test
    fun branchForceMoveAndWorktreeDeletionMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val gitRepo = initRepo(root, "git-repo")
            val kgitRepo = initRepo(root, "kgit-repo")
            for (repo in listOf(gitRepo, kgitRepo)) {
                git(repo, "branch", "src")
                git(repo, "branch", "target")
            }

            // Without force the existing destination makes the rename fail.
            val gitNoForce = runGit(gitRepo, "branch", "-m", "src", "target", environment = env)
            val kgitNoForce = runKg(kgitRepo, "branch", "-m", "src", "target", env = env)
            assertEquals(128, gitNoForce.exitCode)
            assertEquals(gitNoForce.exitCode, kgitNoForce.exitCode)

            // Both orderings of -m and -f force-overwrite the destination.
            val gitFirst = runGit(gitRepo, "branch", "-m", "-f", "src", "target", environment = env)
            val kgitFirst = runKg(kgitRepo, "branch", "-m", "-f", "src", "target", env = env)
            assertEquals(gitFirst.exitCode, kgitFirst.exitCode, kgitFirst.stderr)
            assertEquals(0, kgitFirst.exitCode)
            assertEquals(
                git(gitRepo, "branch", "--list"),
                runKg(kgitRepo, "branch", "--list", env = env).stdoutText()
            )

            for (repo in listOf(gitRepo, kgitRepo)) git(repo, "branch", "src")
            val gitSecond = runGit(gitRepo, "branch", "-f", "-m", "src", "target", environment = env)
            val kgitSecond = runKg(kgitRepo, "branch", "-f", "-m", "src", "target", env = env)
            assertEquals(gitSecond.exitCode, kgitSecond.exitCode, kgitSecond.stderr)
            assertEquals(0, kgitSecond.exitCode)
            assertEquals(
                git(gitRepo, "branch", "--list"),
                runKg(kgitRepo, "branch", "--list", env = env).stdoutText()
            )

            // A branch checked out in another linked worktree reports that worktree.
            val worktree = root.resolve("linked")
            git(
                kgitRepo,
                "worktree", "add", "-q", worktree.toString(), "-b", "linked-branch"
            )
            for (flag in listOf("-d", "-D")) {
                val gitResult = runGit(kgitRepo, "branch", flag, "linked-branch", environment = env)
                val kgitResult = runKg(kgitRepo, "branch", flag, "linked-branch", env = env)
                assertEquals(1, gitResult.exitCode)
                assertEquals(gitResult.exitCode, kgitResult.exitCode)
                assertEquals(gitResult.stdoutText(), kgitResult.stdoutText())
                assertEquals(gitResult.stderr, kgitResult.stderr)
                assertTrue(
                    kgitResult.stderr.contains(
                        "used by worktree at '${worktree.toRealPath()}'"
                    ),
                    kgitResult.stderr
                )
            }
        }
    }

    @Test
    fun branchListAndTagListMultiplePatternsMatchGit() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val env = isolatedEnv(home, xdg)
            val repo = initRepo(root)
            for (branch in listOf("p1", "p2", "other", "alpha")) {
                git(repo, "branch", branch)
            }
            for (tag in listOf("t1", "t2", "t3", "zz")) {
                git(repo, "tag", tag)
            }
            val head = git(repo, "rev-parse", "HEAD").trim()
            git(repo, "update-ref", "refs/remotes/origin/main", head)
            git(repo, "update-ref", "refs/remotes/origin/topic", head)

            val cases = listOf(
                arrayOf("branch", "--list", "p1", "p2"),
                arrayOf("branch", "--list", "p*", "other"),
                arrayOf("branch", "-l", "p1", "p2"),
                arrayOf("branch", "--list", "p?", "alpha"),
                arrayOf("branch", "--list", "nomatch"),
                arrayOf("branch", "--list"),
                arrayOf("branch", "-a", "--list", "p*", "origin/*"),
                arrayOf("tag", "-l", "t1", "t2"),
                arrayOf("tag", "--list", "t*"),
                arrayOf("tag", "-l", "t*", "zz"),
                arrayOf("tag", "--list", "t2", "nomatch"),
                arrayOf("tag", "-l")
            )
            for (args in cases) {
                val gitResult = runGit(repo, *args, environment = env)
                val kgitResult = runKg(repo, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    args.joinToString(" ")
                )
            }
        }
    }

    @Test
    fun noSystemSuppressesExplicitSystemConfigLikeGitAndJvmRepository() {
        requireGit()
        withTempDir { root ->
            val home = Files.createDirectories(root.resolve("home"))
            val xdg = Files.createDirectories(root.resolve("xdg"))
            val system = root.resolve("system.gitconfig")
            Files.writeString(system, "[layer]\n\tkey = system\n\tsystemOnly = yes\n")
            val env = isolatedEnv(home, xdg) + mapOf(
                "GIT_CONFIG_NOSYSTEM" to "1",
                "GIT_CONFIG_SYSTEM" to system.toString()
            )
            val repo = initRepo(root)

            val cases = listOf(
                arrayOf("config", "--get", "layer.key"),
                arrayOf("config", "--get", "layer.systemOnly"),
                arrayOf("config", "--list"),
                arrayOf("config", "--list", "--show-origin", "--show-scope"),
                arrayOf("config", "--system", "--get", "layer.systemOnly"),
                arrayOf("config", "--system", "--list")
            )
            for (args in cases) {
                val gitResult = runGit(repo, *args, environment = env)
                val kgitResult = runKg(repo, *args, env = env)
                assertEquals(
                    gitResult.exitCode,
                    kgitResult.exitCode,
                    args.joinToString(" ") + ": " + kgitResult.stderr
                )
                assertEquals(
                    gitResult.stdoutText(),
                    kgitResult.stdoutText(),
                    args.joinToString(" ")
                )
            }

            // JvmRepository uses the same precedence as the CLI and Git.
            val jvmEnvironment = JvmHostEnvironment(
                environment = env + ("HOME" to home.toString())
            )
            val jvmRepo = JvmRepository.open(repo, host = jvmEnvironment)
            assertNull(jvmRepo.config.getString("layer", null, "key"))
        }
    }

    @Test
    fun versionAndBareGlobalOptionsMatchGit() {
        requireGit()
        withTempDir { root ->
            val shortVersion = runKg(root, "-v")
            val longVersion = runKg(root, "--version")
            assertEquals(0, shortVersion.exitCode)
            assertEquals(0, longVersion.exitCode)
            assertTrue(shortVersion.stdoutText().startsWith("kgit version "))
            assertEquals(longVersion.stdoutText(), shortVersion.stdoutText())

            val bare = root.resolve("bare.git")
            git(root, "init", "-q", "--bare", bare.toString())
            // From inside the bare repository.
            val gitInside = runGit(bare, "--bare", "rev-parse", "--is-bare-repository")
            val kgitInside = runKg(bare, "--bare", "rev-parse", "--is-bare-repository")
            assertEquals(gitInside.exitCode, kgitInside.exitCode, kgitInside.stderr)
            assertEquals(gitInside.stdoutText(), kgitInside.stdoutText())

            // --bare uses the -C-selected directory as the Git directory.
            val gitSelected = runGit(root, "-C", "bare.git", "--bare", "rev-parse", "--is-bare-repository")
            val kgitSelected = runKg(root, "-C", "bare.git", "--bare", "rev-parse", "--is-bare-repository")
            assertEquals(gitSelected.exitCode, kgitSelected.exitCode, kgitSelected.stderr)
            assertEquals(gitSelected.stdoutText(), kgitSelected.stdoutText())

            // A working tree root is not itself a Git directory.
            val repo = initRepo(root)
            val gitWrong = runGit(repo, "--bare", "rev-parse", "--is-bare-repository")
            val kgitWrong = runKg(repo, "--bare", "rev-parse", "--is-bare-repository")
            assertEquals(gitWrong.exitCode, kgitWrong.exitCode)
            assertEquals(gitWrong.exitCode, 128)

            // --no-pager is accepted even when no pager is involved.
            val gitNoPager = runGit(repo, "--no-pager", "rev-parse", "--git-dir")
            val kgitNoPager = runKg(repo, "--no-pager", "rev-parse", "--git-dir")
            assertEquals(gitNoPager.exitCode, kgitNoPager.exitCode, kgitNoPager.stderr)
            assertEquals(gitNoPager.stdoutText(), kgitNoPager.stdoutText())
        }
    }
}
