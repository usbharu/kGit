package org.kgit.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.kgit.cli.testing.runUnderTest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator

internal data class CliResult(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: String
) {
    fun stdoutText(): String = stdout.decodeToString()
}

/**
 * An empty HOME used by in-process CLI tests. Without it, a developer's real
 * global Git config would supply identities and ignore patterns that the tests
 * do not expect. Tests that exercise home-relative settings pass their own
 * HOME in [runKg]'s `env`, which overrides these defaults.
 */
private val isolatedHome: Path = Files.createTempDirectory("kgit-cli-home-").also {
    it.toFile().deleteOnExit()
}

internal fun runKg(
    cwd: Path,
    vararg args: String,
    stdin: ByteArray = ByteArray(0),
    env: Map<String, String> = emptyMap()
): CliResult {
    val stdout = ByteArrayOutputStream()
    val stderr = ByteArrayOutputStream()
    val environment = mapOf(
        "HOME" to isolatedHome.toString(),
        "XDG_CONFIG_HOME" to isolatedHome.resolve(".config").toString(),
        "GIT_CONFIG_NOSYSTEM" to "1"
    ) + env
    val exitCode = runUnderTest {
        Cli.execute(
            args = args.toList(),
            cwd = cwd,
            stdout = stdout,
            stderr = stderr,
            stdin = ByteArrayInputStream(stdin),
            env = environment
        )
    }
    return CliResult(exitCode, stdout.toByteArray(), stderr.toString(Charsets.UTF_8))
}

internal data class GitResult(
    val exitCode: Int,
    val stdout: ByteArray,
    val stderr: String
) {
    fun stdoutText(): String = stdout.decodeToString()
}

internal fun runGit(
    directory: Path,
    vararg args: String,
    input: ByteArray? = null,
    environment: Map<String, String> = emptyMap()
): GitResult {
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
        putAll(environment)
    }
    val process = builder.start()
    if (input != null) {
        process.outputStream.use { it.write(input) }
    } else {
        process.outputStream.close()
    }
    val stdout = process.inputStream.readBytes()
    val stderr = process.errorStream.readBytes().decodeToString()
    val exitCode = process.waitFor()
    return GitResult(exitCode, stdout, stderr)
}

internal fun git(directory: Path, vararg args: String, input: ByteArray? = null): String {
    val result = runGit(directory, *args, input = input)
    check(result.exitCode == 0) {
        "git ${args.joinToString(" ")} failed with ${result.exitCode}: ${result.stderr}"
    }
    return result.stdoutText()
}

internal fun <T> withTempDir(block: (Path) -> T): T {
    val directory = Files.createTempDirectory("kgit-cli-test-")
    try {
        return block(directory)
    } finally {
        if (Files.exists(directory)) {
            try {
                Files.walk(directory).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach {
                        try {
                            Files.deleteIfExists(it)
                        } catch (_: java.io.IOException) {
                            // Git's background maintenance can remove its lock
                            // between the directory listing and the deletion.
                        }
                    }
                }
            } catch (_: java.io.IOException) {
                // The directory is under the system temp root and can be
                // removed concurrently by Git's background maintenance.
            } catch (_: UncheckedIOException) {
                // Files.walk can discover an entry that background Git
                // maintenance removes before the visitor deletes it.
            }
        }
    }
}

internal fun requireGit() {
    val available = try {
        val process = ProcessBuilder("git", "--version").redirectErrorStream(true).start()
        process.inputStream.readBytes()
        process.waitFor() == 0
    } catch (_: Exception) {
        false
    }
    assumeTrue(available, "git CLI is not available")
}

internal fun initGitRepository(directory: Path) {
    Files.createDirectories(directory)
    git(directory, "init", "-q", "-b", "main")
    git(directory, "config", "user.name", "Alice Ünïcode")
    git(directory, "config", "user.email", "alice@example.com")
}

internal fun commitFile(
    directory: Path,
    fileName: String = "hello.txt",
    contents: String = "hello\n",
    message: String = "initial"
) {
    Files.writeString(directory.resolve(fileName), contents)
    git(directory, "add", fileName)
    git(
        directory,
        "-c", "commit.gpgsign=false",
        "commit", "-q", "-m", message
    )
}

private val emptyGlobalConfig: Path = Files.createTempFile("kgit-empty-gitconfig", ".conf").also {
    Files.writeString(it, "")
    it.toFile().deleteOnExit()
}
