@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package org.kgit.cli.native

import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.FileSystem
import okio.IOException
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
    fun atomicMovePreservesDestinationOnNonConflictFailure() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-move-failure-")
        try {
            val host = NativeCliHost(cwd = root.toString())
            val target = (root / "target.txt").toString()
            val missing = (root / "missing.txt").toString()
            host.writeText(target, "keep")
            assertFailsWith<IOException> {
                host.atomicMove(missing, target, replaceExisting = true)
            }
            assertEquals("keep", host.readText(target))

            val source = (root / "source.txt").toString()
            host.writeText(source, "new")
            val directory = (root / "destination-dir").toString()
            host.createDirectories(directory)
            assertFailsWith<IOException> {
                host.atomicMove(source, directory, replaceExisting = true)
            }
            assertTrue(host.isDirectory(directory))
            assertTrue(host.pathExists(source))
            assertEquals("new", host.readText(source))

            host.atomicMove(source, target, replaceExisting = true)
            assertFalse(host.pathExists(source))
            assertEquals("new", host.readText(target))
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
