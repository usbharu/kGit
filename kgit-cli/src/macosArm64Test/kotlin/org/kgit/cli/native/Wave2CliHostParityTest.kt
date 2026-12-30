package org.kgit.cli.native

import okio.FileSystem
import org.kgit.cli.exerciseGlobalConfigAndIncludeParity
import org.kgit.cli.exerciseHostFilesystemContractParity
import org.kgit.cli.exerciseIgnoreHostParity
import org.kgit.cli.fs.okioTestTempDirectory
import kotlin.test.Test

/** Wave 2 parity checks for the macOS Native host. */
class Wave2CliHostParityTest {
    @Test
    fun globalConfigAndIncludesMatchGitSemantics() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-wave2-")
        try {
            exerciseGlobalConfigAndIncludeParity(root.toString(), windows = false) {
                    cwd,
                    env,
                    stdout,
                    stderr ->
                NativeCliHost(
                    cwd = cwd,
                    envOverrides = env,
                    stdout = stdout,
                    stderr = stderr
                )
            }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun globalIgnoreSourcesReachTheHostFileReader() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-ignore-")
        try {
            exerciseIgnoreHostParity(root.toString(), windows = false) {
                    cwd,
                    env,
                    stdout,
                    stderr ->
                NativeCliHost(
                    cwd = cwd,
                    envOverrides = env,
                    stdout = stdout,
                    stderr = stderr
                )
            }
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun hostFilesystemContractMatchesTheJvmHost() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-contract-")
        try {
            exerciseHostFilesystemContractParity(
                root = root.toString(),
                windows = false,
                hostFactory = { cwd, env, stdout, stderr ->
                    NativeCliHost(
                        cwd = cwd,
                        envOverrides = env,
                        stdout = stdout,
                        stderr = stderr
                    )
                },
                modeOf = { path -> nativeHostPermissionBits(path) },
                setMode = { path, mode -> nativeHostSetPermissionBits(path, mode) }
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }
}
