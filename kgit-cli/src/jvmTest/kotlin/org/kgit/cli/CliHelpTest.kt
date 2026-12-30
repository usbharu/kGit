package org.kgit.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.cli.testing.MutationTest

@MutationTest
class CliHelpTest {
    private val commands = listOf(
        "init",
        "config",
        "hash-object",
        "cat-file",
        "ls-tree",
        "rev-parse",
        "update-ref",
        "symbolic-ref",
        "show-ref",
        "write-tree",
        "commit-tree",
        "add",
        "rm",
        "ls-files",
        "status",
        "commit",
        "log",
        "diff",
        "show",
        "branch",
        "checkout",
        "switch",
        "reset",
        "merge",
        "tag",
        "gc",
        "count-objects",
        "verify-pack",
        "clone"
    )

    @Test
    fun everyCommandPrintsOneCleanUsageBlockToStdout() {
        withTempDir { directory ->
            for (command in commands) {
                for (flag in listOf("-h", "--help")) {
                    val result = runKg(directory, command, flag)
                    assertEquals(0, result.exitCode, "$command $flag: ${result.stderr}")
                    assertEquals("", result.stderr, "$command $flag wrote to stderr")
                    val output = result.stdoutText()
                    assertTrue(
                        output.startsWith("usage: kgit $command"),
                        "$command $flag: $output"
                    )
                    assertFalse(output.contains("fatal:"), "$command $flag: $output")
                    assertFalse(output.contains("error:"), "$command $flag: $output")
                    assertFalse(output.contains("usage: usage:"), "$command $flag: $output")
                    assertEquals(
                        1,
                        Regex("(?m)^usage:").findAll(output).count(),
                        "$command $flag has more than one usage line: $output"
                    )
                    assertTrue(output.endsWith("\n"), "$command $flag lacks a newline")
                }
            }
        }
    }

    @Test
    fun helpCommandMatchesTopLevelAndPerCommandHelp() {
        withTempDir { directory ->
            val topLevel = runKg(directory, "--help")
            val help = runKg(directory, "help")
            assertEquals(0, help.exitCode)
            assertEquals("", help.stderr)
            assertEquals(topLevel.stdoutText(), help.stdoutText())

            for (command in commands) {
                val direct = runKg(directory, command, "--help")
                val throughHelp = runKg(directory, "help", command)
                assertEquals(0, throughHelp.exitCode, "$command: ${throughHelp.stderr}")
                assertEquals("", throughHelp.stderr, "$command")
                assertEquals(
                    direct.stdoutText(),
                    throughHelp.stdoutText(),
                    "kgit help $command differs from $command --help"
                )
            }

            val helpHelp = runKg(directory, "help", "help")
            assertEquals(0, helpHelp.exitCode)
            assertEquals("usage: kgit help [<command>]\n", helpHelp.stdoutText())
            assertEquals("", helpHelp.stderr)
        }
    }

    @Test
    fun topLevelHelpListsEveryCommandInGroups() {
        withTempDir { directory ->
            val help = runKg(directory, "--help")
            assertEquals(0, help.exitCode)
            val output = help.stdoutText()
            for (group in listOf(
                "Repository",
                "Object inspection",
                "Working tree",
                "Commit history",
                "Branches & merging",
                "Maintenance",
                "Clone"
            )) {
                assertTrue(output.contains(group), "missing group $group: $output")
            }
            for (command in commands) {
                assertTrue(
                    Regex("(?m)^   ${Regex.escape(command)}\\s+\\S").containsMatchIn(output),
                    "missing command $command: $output"
                )
            }
        }
    }

    @Test
    fun unknownCommandUsesGitStyleMessageAndExitCode() {
        withTempDir { directory ->
            val result = runKg(directory, "frobnicate")
            assertEquals(1, result.exitCode)
            assertEquals(
                "kgit: 'frobnicate' is not a kgit command.\n",
                result.stderr
            )
            assertEquals("", result.stdoutText())

            val helpResult = runKg(directory, "help", "frobnicate")
            assertEquals(1, helpResult.exitCode)
            assertEquals(
                "kgit: 'frobnicate' is not a kgit command.\n",
                helpResult.stderr
            )
            assertEquals("", helpResult.stdoutText())
        }
    }

    @Test
    fun unknownOptionPrintsErrorAndUsageForEveryCommand() {
        withTempDir { directory ->
            for (command in commands) {
                val result = runKg(directory, command, "--definitely-not-an-option")
                assertEquals(129, result.exitCode, "$command: ${result.stderr}")
                assertEquals("", result.stdoutText(), command)
                assertTrue(
                    result.stderr.startsWith("error: unknown option: --definitely-not-an-option"),
                    "$command: ${result.stderr}"
                )
                assertTrue(
                    result.stderr.contains("usage: kgit $command"),
                    "$command: ${result.stderr}"
                )
            }

            val helpOption = runKg(directory, "help", "--definitely-not-an-option")
            assertEquals(129, helpOption.exitCode)
            assertTrue(helpOption.stderr.contains("usage: kgit help"))
        }
    }

    @Test
    fun topLevelUnknownOptionPrintsTopLevelUsage() {
        withTempDir { directory ->
            val result = runKg(directory, "--definitely-not-an-option")
            assertEquals(129, result.exitCode)
            assertEquals("", result.stdoutText())
            assertTrue(result.stderr.startsWith("error: unknown option:"), result.stderr)
            assertTrue(result.stderr.contains("usage: kgit [-C <path>]"), result.stderr)
        }
    }
    @Test
    fun usageMentionsImplementedMajorOptions() {
        withTempDir { directory ->
            fun usage(command: String): String {
                val result = runKg(directory, command, "--help")
                assertEquals(0, result.exitCode, "$command: ${result.stderr}")
                assertEquals("", result.stderr, command)
                return result.stdoutText()
            }
            assertTrue(usage("cat-file").contains("--batch"), usage("cat-file"))
            assertTrue(usage("update-ref").contains("--stdin"), usage("update-ref"))
            assertTrue(usage("status").contains("--long"), usage("status"))
            assertTrue(usage("log").contains("--graph"), usage("log"))
            assertTrue(usage("log").contains("--author-date-order"), usage("log"))
            assertTrue(usage("rev-list").contains("--author-date-order"), usage("rev-list"))
            assertTrue(usage("worktree").contains("list [--porcelain] [-v|--verbose]"), usage("worktree"))
            assertTrue(usage("worktree").contains("--reason=<string>"), usage("worktree"))
            assertTrue(usage("reflog").contains("reflog delete"), usage("reflog"))
            assertTrue(usage("reflog").contains("reflog expire"), usage("reflog"))
            assertFalse(usage("reflog").contains("--rewrite"), usage("reflog"))
            assertTrue(usage("branch").contains("[-r|--remotes]"), usage("branch"))
            assertTrue(usage("merge").contains("--no-edit"), usage("merge"))
            assertTrue(usage("commit").contains("--reset-author"), usage("commit"))
            assertTrue(usage("rev-parse").contains("--is-shallow-repository"), usage("rev-parse"))
            assertTrue(usage("add").contains("--intent-to-add"), usage("add"))
            assertTrue(usage("push").contains("-n|--dry-run"), usage("push"))

            val topLevel = runKg(directory, "--help")
            assertEquals(0, topLevel.exitCode, topLevel.stderr)
            val helpText = topLevel.stdoutText()
            for (option in listOf(
                "-c <name>=<value>",
                "--bare",
                "--no-pager",
                "-v, --version"
            )) {
                assertTrue(helpText.contains(option), "top-level help missing $option: $helpText")
            }
        }
    }

    @Test
    fun additionalCommandHelpMatchesInsideRepository() {
        withTempDir { directory ->
            assertEquals(0, runKg(directory, "init", "-q").exitCode)
            for (command in listOf(
                "reflog",
                "worktree",
                "fetch",
                "push",
                "fsck",
                "describe",
                "clean",
                "for-each-ref",
                "remote"
            )) {
                val direct = runKg(directory, command, "--help")
                val throughHelp = runKg(directory, "help", command)
                assertEquals(0, direct.exitCode, "$command: ${direct.stderr}")
                assertEquals(0, throughHelp.exitCode, "$command: ${throughHelp.stderr}")
                assertEquals("", direct.stderr, command)
                assertEquals("", throughHelp.stderr, command)
                assertEquals(direct.stdoutText(), throughHelp.stdoutText(), command)
                assertTrue(
                    direct.stdoutText().startsWith("usage: kgit $command"),
                    direct.stdoutText()
                )
            }
        }
    }

}
