package org.kgit.cli

import org.kgit.cli.host.CliHost
import org.kgit.cli.host.CliOutput

/**
 * In-memory [CliOutput] used by the platform smoke tests.
 *
 * It stores the exact bytes commands write, so binary payload checks work the
 * same way they do on the JVM.
 */
internal class RecordingOutput : CliOutput {
    private val chunks = ArrayList<ByteArray>()

    override fun writeBytes(data: ByteArray) {
        if (data.isNotEmpty()) chunks.add(data.copyOf())
    }

    override fun flush() {
        // Nothing buffered outside the chunks list.
    }

    fun bytes(): ByteArray {
        val total = chunks.sumOf { it.size }
        val result = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    fun text(): String = bytes().decodeToString()

    fun clear() {
        chunks.clear()
    }
}

/**
 * Exercises the same init -> add -> commit -> log -> status flow on every
 * platform host. The host factory installs the platform's `CliHost`; the test
 * itself stays close to user-visible Git behavior rather than implementation
 * details.
 */
internal fun runPlatformCliSmoke(
    hostFactory: (env: Map<String, String>, stdout: CliOutput, stderr: CliOutput) -> CliHost
) {
    val stdout = RecordingOutput()
    val stderr = RecordingOutput()
    val identity = mapOf(
        "GIT_AUTHOR_NAME" to "Platform Tester",
        "GIT_AUTHOR_EMAIL" to "platform@example.com",
        "GIT_COMMITTER_NAME" to "Platform Tester",
        "GIT_COMMITTER_EMAIL" to "platform@example.com",
        "GIT_AUTHOR_DATE" to "@1700000000 +0000",
        "GIT_COMMITTER_DATE" to "@1700000000 +0000"
    )
    val host = hostFactory(identity, stdout, stderr)

    fun run(vararg args: String): Pair<Int, String> {
        stdout.clear()
        stderr.clear()
        val code = runCli(args.toList(), host)
        return code to stdout.text()
    }

    val init = run("init", "-q")
    check(init.first == 0) { "init failed: ${stderr.text()}" }
    check(host.isRegularFile(host.resolvePath(host.cwd, ".git/HEAD"))) {
        "init did not create .git/HEAD"
    }

    host.writeFile(host.resolvePath(host.cwd, "hello.txt"), "hello\n".encodeToByteArray())
    val add = run("add", "hello.txt")
    check(add.first == 0) { "add failed: ${stderr.text()}" }

    val commit = run("commit", "-m", "initial commit")
    check(commit.first == 0) { "commit failed: ${stderr.text()}" }

    val log = run("log", "--oneline")
    check(log.first == 0) { "log failed: ${stderr.text()}" }
    check(log.second.contains("initial commit")) { "log output was: ${log.second}" }

    val status = run("status", "--porcelain")
    check(status.first == 0) { "status failed: ${stderr.text()}" }
    check(status.second.isEmpty()) { "working tree was not clean: ${status.second}" }

    val show = run("show", "--stat", "HEAD")
    check(show.first == 0) { "show failed: ${stderr.text()}" }
    check(show.second.contains("hello.txt")) { "show output was: ${show.second}" }
}
