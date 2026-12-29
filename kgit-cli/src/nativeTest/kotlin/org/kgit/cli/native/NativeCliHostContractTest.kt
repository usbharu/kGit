@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package org.kgit.cli.native

import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.Test
import okio.FileSystem
import org.kgit.cli.fs.exerciseOkioFileStore
import org.kgit.cli.fs.exerciseOkioRepositoryLocator
import org.kgit.cli.fs.okioTestTempDirectory
import org.kgit.cli.runPlatformCliSmoke

/**
 * Shared Native host contract tests.
 *
 * This source set is compiled and run on macOS Arm64, Linux x64 and MinGW x64.
 * Behavior that genuinely differs between POSIX and Windows (symbolic links and
 * the executable bit) branches on [Platform.osFamily] instead of assuming a
 * single host, so each target executes the same suite.
 */
class NativeCliHostContractTest {
    private val windows: Boolean = Platform.osFamily == OsFamily.WINDOWS

    @Test
    fun nativeHostRunsTheCoreCliFlow() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-host-contract-")
        try {
            runPlatformCliSmoke { env, stdout, stderr ->
                NativeCliHost(
                    cwd = root.toString(),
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
    fun okioFileStoreBehavesLikeTheCommonContract() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-store-contract-")
        try {
            exerciseOkioFileStore(
                fileSystem = FileSystem.SYSTEM,
                scratch = root,
                symlinksSupported = !windows,
                executableSupported = !windows
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun repositoryDiscoveryUsesRealNativeFiles() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-locator-contract-")
        try {
            exerciseOkioRepositoryLocator(
                fileSystem = FileSystem.SYSTEM,
                scratch = root,
                windows = windows
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }
}
