package org.kgit.cli

import org.kgit.cli.wasm.WasmCliHost
import org.kgit.cli.wasm.nodeCommandLineArgs
import org.kgit.cli.wasm.nodeExit

/**
 * Wasm/Node process entry point.
 *
 * The executable is a Node ES module. Kotlin/Wasm does not always populate
 * `main` arguments from `process.argv`, so Node's command line is used when the
 * injected array is empty. `runCli` returns the process status, which is passed
 * to `process.exit` only after stdout/stderr were written synchronously.
 */
fun main(args: Array<String>) {
    val effectiveArgs = if (args.isNotEmpty()) {
        args.toList()
    } else {
        val raw = nodeCommandLineArgs()
        if (raw.isEmpty()) emptyList() else raw.split('\u0000')
    }
    nodeExit(runCli(effectiveArgs, WasmCliHost()))
}
