package org.kgit.cli

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import kotlin.system.exitProcess

/** Process entry point used by the Gradle application distribution. */
fun main(args: Array<String>) {
    val exitCode = runCli(
        args = args.toList(),
        host = JvmCliHost(
            cwd = System.getProperty("user.dir")
                ?: Path.of("").toAbsolutePath().toString(),
            env = System.getenv(),
            stdin = System.`in`,
            stdout = System.out,
            stderr = System.err
        )
    )
    exitProcess(exitCode)
}

/**
 * JVM test and embedding API.
 *
 * Command logic itself lives in `commonMain`; this adapter only builds a
 * [JvmCliHost] around the supplied streams and paths. It is kept as an
 * extension on the common [Cli] object so existing callers continue to use
 * `Cli.execute(args, cwd, stdout, stderr, stdin, env)`.
 */
fun Cli.execute(
    args: List<String>,
    cwd: Path,
    stdout: OutputStream,
    stderr: OutputStream,
    stdin: InputStream = System.`in`,
    env: Map<String, String> = System.getenv()
): Int = runCli(
    args = args,
    host = JvmCliHost(
        cwd = cwd.toString(),
        env = env,
        stdin = stdin,
        stdout = stdout,
        stderr = stderr
    )
)

/** Top-level convenience alias for [Cli.execute] on the JVM. */
fun execute(
    args: List<String>,
    cwd: Path,
    stdout: OutputStream,
    stderr: OutputStream,
    stdin: InputStream = System.`in`,
    env: Map<String, String> = System.getenv()
): Int = Cli.execute(args, cwd, stdout, stderr, stdin, env)
