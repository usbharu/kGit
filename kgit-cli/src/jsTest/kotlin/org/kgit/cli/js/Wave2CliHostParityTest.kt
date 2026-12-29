package org.kgit.cli.js

import okio.NodeJsFileSystem
import okio.Path.Companion.toPath
import org.kgit.cli.exerciseGlobalConfigAndIncludeParity
import org.kgit.cli.exerciseHostFilesystemContractParity
import org.kgit.cli.exerciseIgnoreHostParity
import kotlin.test.Test

/** Wave 2 parity checks for the Node.js (Kotlin/JS) host. */
class Wave2CliHostParityTest {
    private val windows = NodeProcess.platform == "win32"

    @Test
    fun globalConfigAndIncludesMatchGitSemantics() {
        val root = NodeFs.mkdtempSync(HostPathTestSupport.join(NodeOs.tmpdir(), "kgit-js-wave2-"))
        try {
            exerciseGlobalConfigAndIncludeParity(root, windows) { cwd, env, stdout, stderr ->
                JsCliHost(
                    cwd = cwd,
                    envOverrides = env,
                    stdout = stdout,
                    stderr = stderr
                )
            }
        } finally {
            NodeJsFileSystem.deleteRecursively(root.toPath(), mustExist = false)
        }
    }

    @Test
    fun globalIgnoreSourcesReachTheHostFileReader() {
        val root = NodeFs.mkdtempSync(HostPathTestSupport.join(NodeOs.tmpdir(), "kgit-js-ignore-"))
        try {
            exerciseIgnoreHostParity(root, windows) { cwd, env, stdout, stderr ->
                JsCliHost(
                    cwd = cwd,
                    envOverrides = env,
                    stdout = stdout,
                    stderr = stderr
                )
            }
        } finally {
            NodeJsFileSystem.deleteRecursively(root.toPath(), mustExist = false)
        }
    }

    @Test
    fun hostFilesystemContractMatchesTheJvmHost() {
        val root = NodeFs.mkdtempSync(HostPathTestSupport.join(NodeOs.tmpdir(), "kgit-js-contract-"))
        try {
            exerciseHostFilesystemContractParity(
                root = root,
                windows = windows,
                hostFactory = { cwd, env, stdout, stderr ->
                    JsCliHost(
                        cwd = cwd,
                        envOverrides = env,
                        stdout = stdout,
                        stderr = stderr
                    )
                },
                modeOf = { path -> NodeFs.statSync(path).mode and 0x1FF },
                setMode = { path, mode -> NodeFs.chmodSync(path, mode) }
            )
        } finally {
            NodeJsFileSystem.deleteRecursively(root.toPath(), mustExist = false)
        }
    }
}

private object HostPathTestSupport {
    fun join(base: String, name: String): String =
        if (base.endsWith("/") || base.endsWith("\\")) "$base$name" else "$base/$name"
}
