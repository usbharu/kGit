@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package org.kgit.cli.wasm

import org.kgit.cli.exerciseGlobalConfigAndIncludeParity
import org.kgit.cli.exerciseHostFilesystemContractParity
import org.kgit.cli.exerciseIgnoreHostParity
import kotlin.test.Test

/** Wave 2 parity checks for the Node.js (Kotlin/Wasm) host. */
class Wave2CliHostParityTest {
    private val windows = nodePlatform() == "win32"

    @Test
    fun globalConfigAndIncludesMatchGitSemantics() {
        val root = wasmTestTempRoot("kgit-wasm-wave2-")
        try {
            exerciseGlobalConfigAndIncludeParity(root, windows) { cwd, env, stdout, stderr ->
                WasmCliHost(
                    cwd = cwd,
                    envOverrides = env,
                    stdout = stdout,
                    stderr = stderr
                )
            }
        } finally {
            wasmTestCleanup(root)
        }
    }

    @Test
    fun globalIgnoreSourcesReachTheHostFileReader() {
        val root = wasmTestTempRoot("kgit-wasm-ignore-")
        try {
            exerciseIgnoreHostParity(root, windows) { cwd, env, stdout, stderr ->
                WasmCliHost(
                    cwd = cwd,
                    envOverrides = env,
                    stdout = stdout,
                    stderr = stderr
                )
            }
        } finally {
            wasmTestCleanup(root)
        }
    }

    @Test
    fun hostFilesystemContractMatchesTheJvmHost() {
        val root = wasmTestTempRoot("kgit-wasm-contract-")
        try {
            exerciseHostFilesystemContractParity(
                root = root,
                windows = windows,
                hostFactory = { cwd, env, stdout, stderr ->
                    WasmCliHost(
                        cwd = cwd,
                        envOverrides = env,
                        stdout = stdout,
                        stderr = stderr
                    )
                },
                modeOf = { path ->
                    decodeNodeMetadata(path, nodeStat(path)).mode and 0x1FF
                },
                setMode = { path, mode -> wasmTestSetMode(path, mode) }
            )
        } finally {
            wasmTestCleanup(root)
        }
    }
}

@JsFun(
    """(path, mode) => {
        const fs = process.getBuiltinModule('fs');
        fs.chmodSync(path, mode);
        return 'K';
    }"""
)
private external fun wasmTestSetMode(path: String, mode: Int): String
