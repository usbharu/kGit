package org.kgit.cli.native

import okio.FileSystem
import okio.Path.Companion.toPath
import org.kgit.cli.fs.exerciseOkioFileStore
import org.kgit.cli.fs.exerciseOkioRepositoryLocator
import org.kgit.cli.fs.okioTestTempDirectory
import org.kgit.cli.runPlatformCliSmoke
import kotlin.test.Test

/**
 * macOS Native host smoke test. Linux uses the same `NativeCliHost`, so the
 * file store/discovery contract in `okioTest` also compiles and runs there when
 * a Linux test machine is available.
 */
class MacosNativeCliHostTest {
    @Test
    fun nativeHostRunsTheCoreCliFlow() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-cli-")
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
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-store-")
        try {
            exerciseOkioFileStore(
                fileSystem = FileSystem.SYSTEM,
                scratch = root,
                symlinksSupported = true,
                executableSupported = true
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun repositoryDiscoveryUsesRealNativeFiles() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-locator-")
        try {
            exerciseOkioRepositoryLocator(
                fileSystem = FileSystem.SYSTEM,
                scratch = root,
                windows = false
            )
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }
}
