package org.kgit.cli

import java.nio.file.Path
import kotlin.system.exitProcess

/** Process entry point used by the Gradle application distribution. */
fun main(args: Array<String>) {
    val exitCode = Cli.execute(
        args = args.toList(),
        cwd = Path.of("").toAbsolutePath(),
        stdout = System.out,
        stderr = System.err,
        stdin = System.`in`
    )
    exitProcess(exitCode)
}
