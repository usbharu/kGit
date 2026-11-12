package org.kgit.cli

import org.kgit.cli.native.NativeCliHost
import kotlin.system.exitProcess

/**
 * Native process entry point shared by the macOS, Linux and MinGW executables.
 * Gradle pins `entryPoint = "org.kgit.cli.main"` so every target links this
 * function.
 */
fun main(args: Array<String>) {
    exitProcess(runCli(args.toList(), NativeCliHost()))
}
