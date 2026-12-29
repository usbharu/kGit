package org.kgit.cli

import org.kgit.cli.fs.HostPath
import org.kgit.cli.host.CliHost
import org.kgit.cli.host.CliOutput
import org.kgit.core.objects.Commit
import org.kgit.core.worktree.IgnoreRules
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Shared behavior checks for the JS, Native and Wasm hosts.
 *
 * Each platform test supplies a temporary root and a factory for its host so
 * the same user-visible scenarios run against every non-JVM implementation.
 */
internal fun exerciseGlobalConfigAndIncludeParity(
    root: String,
    windows: Boolean,
    hostFactory: (cwd: String, env: Map<String, String>, stdout: CliOutput, stderr: CliOutput) -> CliHost
) {
    val home = HostPath.resolve(root, "home", windows)
    val xdg = HostPath.resolve(root, "xdg", windows)
    val repo = HostPath.resolve(root, "repo", windows)
    val stdout = RecordingOutput()
    val stderr = RecordingOutput()
    val env = mapOf(
        "HOME" to home,
        "XDG_CONFIG_HOME" to xdg,
        "GIT_CONFIG_GLOBAL" to "",
        "GIT_CONFIG_NOSYSTEM" to "1",
        "GIT_AUTHOR_DATE" to "@1700000000 +0000",
        "GIT_COMMITTER_DATE" to "@1700000000 +0000"
    )
    val host = hostFactory(repo, env, stdout, stderr)
    host.createDirectories(repo)

    fun run(vararg args: String): Int {
        stdout.clear()
        stderr.clear()
        return runCli(args.toList(), host)
    }

    host.createDirectories(home)
    host.createDirectories(HostPath.resolve(xdg, "git", windows))
    host.writeText(
        HostPath.resolve(xdg, "git/config", windows),
        "[user]\n\temail = xdg@example.com\n[init]\n\tdefaultBranch = trunk\n"
    )
    host.writeText(
        HostPath.resolve(home, "extra.inc", windows),
        "[user]\n\temail = included@example.com\n"
    )
    host.writeText(
        HostPath.resolve(home, ".gitconfig", windows),
        "[user]\n\tname = Global User\n[include]\n\tpath = extra.inc\n"
    )

    assertEquals(0, run("init", "-q"), "init failed: ${stderr.text()}")
    val initialized = host.openRepository(repo, null)
    assertEquals("trunk", initialized.headBranchName())
    assertEquals("Global User", initialized.config.getString("user", null, "name"))
    assertEquals("included@example.com", initialized.config.getString("user", null, "email"))

    host.writeText(HostPath.resolve(repo, "hello.txt", windows), "hello\n")
    assertEquals(0, run("add", "hello.txt"), "add failed: ${stderr.text()}")
    assertEquals(0, run("commit", "-m", "global identity"), "commit failed: ${stderr.text()}")
    val globalCommit = host.openRepository(repo, null).headCommitId()
    assertNotNull(globalCommit)
    val globalAuthor = (host.openRepository(repo, null).objectDatabase.read(globalCommit) as Commit).author
    assertEquals("Global User", globalAuthor.name)
    assertEquals("included@example.com", globalAuthor.email)

    // Repository-local include directives are evaluated inline from .git/config.
    val configPath = HostPath.resolve(repo, ".git/config", windows)
    host.writeText(
        HostPath.resolve(repo, ".git/local.inc", windows),
        "[user]\n\tname = Local Included\n[kgit]\n\tfromInclude = yes\n"
    )
    host.writeText(
        configPath,
        host.readText(configPath) + "[include]\n\tpath = local.inc\n"
    )
    val includedRepository = host.openRepository(repo, null)
    assertEquals(
        "Local Included",
        includedRepository.config.getString("user", null, "name")
    )
    assertEquals("yes", includedRepository.config.getString("kgit", null, "fromInclude"))
    assertEquals(
        "included@example.com",
        includedRepository.config.getString("user", null, "email")
    )
    val savedConfig = host.readText(configPath)
    assertTrue(savedConfig.contains("path = local.inc"))

    host.writeText(HostPath.resolve(repo, "second.txt", windows), "two\n")
    assertEquals(0, run("add", "second.txt"), "add failed: ${stderr.text()}")
    assertEquals(0, run("commit", "-m", "included identity"), "commit failed: ${stderr.text()}")
    val localRepository = host.openRepository(repo, null)
    val localCommit = localRepository.headCommitId()
    assertNotNull(localCommit)
    val localAuthor = (localRepository.objectDatabase.read(localCommit) as Commit).author
    assertEquals("Local Included", localAuthor.name)
    assertEquals("included@example.com", localAuthor.email)
}

internal fun exerciseIgnoreHostParity(
    root: String,
    windows: Boolean,
    hostFactory: (cwd: String, env: Map<String, String>, stdout: CliOutput, stderr: CliOutput) -> CliHost
) {
    val home = HostPath.resolve(root, "home", windows)
    val xdg = HostPath.resolve(root, "xdg", windows)
    val absoluteIgnore = HostPath.resolve(root, "absolute-ignore", windows)
    val stdout = RecordingOutput()
    val stderr = RecordingOutput()
    val env = mapOf(
        "HOME" to home,
        "XDG_CONFIG_HOME" to xdg,
        "GIT_CONFIG_GLOBAL" to "",
        "GIT_CONFIG_NOSYSTEM" to "1"
    )
    val setupHost = hostFactory(root, env, stdout, stderr)
    setupHost.createDirectories(home)
    setupHost.createDirectories(HostPath.resolve(xdg, "git", windows))
    setupHost.writeText(absoluteIgnore, "*.abs\n")
    setupHost.writeText(HostPath.resolve(home, "global-ignore", windows), "*.home\n")
    setupHost.writeText(HostPath.resolve(xdg, "git/ignore", windows), "*.xdg\n")

    data class Scenario(
        val name: String,
        val excludesFile: String?,
        val ignored: String,
        val kept: String
    )

    val scenarios = listOf(
        Scenario("absolute", absoluteIgnore, "ignored.abs", "kept-absolute.txt"),
        Scenario("home", "~/global-ignore", "ignored.home", "kept-home.txt"),
        Scenario("xdg", null, "ignored.xdg", "kept-xdg.txt")
    )

    for (scenario in scenarios) {
        val repo = HostPath.resolve(root, scenario.name, windows)
        val host = hostFactory(repo, env, stdout, stderr)
        host.createDirectories(repo)
        stdout.clear()
        stderr.clear()
        assertEquals(0, runCli(listOf("init", "-q"), host), "init failed: ${stderr.text()}")
        if (scenario.excludesFile != null) {
            val configPath = HostPath.resolve(repo, ".git/config", windows)
            host.writeText(
                configPath,
                host.readText(configPath) +
                    "[core]\n\texcludesFile = ${scenario.excludesFile}\n"
            )
        }
        host.writeText(HostPath.resolve(repo, scenario.ignored, windows), "ignored\n")
        host.writeText(HostPath.resolve(repo, scenario.kept, windows), "kept\n")

        stdout.clear()
        stderr.clear()
        val status = runCli(
            listOf("status", "--porcelain", "--untracked-files=all"),
            host
        )
        assertEquals(0, status, "status failed: ${stderr.text()}")
        val output = stdout.text()
        assertFalse(
            output.contains(scenario.ignored),
            "${scenario.name}: ignored file was reported untracked: $output"
        )
        assertTrue(
            output.contains(scenario.kept),
            "${scenario.name}: kept file was not reported: $output"
        )

        val repository = host.openRepository(repo, null)
        assertNotNull(repository.externalFileReader, "${scenario.name}: no host file reader")
        assertEquals(home, repository.homeDirectory)
        assertEquals(xdg, repository.xdgConfigHome)
        assertEquals(windows, repository.isWindows)
        val rules = IgnoreRules(
            repository.gitDir,
            repository.workTree!!,
            repository.config,
            repository.externalFileReader,
            repository.homeDirectory,
            repository.xdgConfigHome
        )
        assertTrue(
            rules.isIgnored(scenario.ignored, isDirectory = false),
            "${scenario.name}: IgnoreRules did not ignore ${scenario.ignored}"
        )
        assertFalse(
            rules.isIgnored(scenario.kept, isDirectory = false),
            "${scenario.name}: IgnoreRules ignored ${scenario.kept}"
        )
    }
}
