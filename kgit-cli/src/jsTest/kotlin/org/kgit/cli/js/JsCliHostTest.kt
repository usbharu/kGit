package org.kgit.cli.js

import okio.NodeJsFileSystem
import okio.Path.Companion.toPath
import org.kgit.cli.fs.exerciseOkioFileStore
import org.kgit.cli.fs.exerciseOkioRepositoryLocator
import org.kgit.cli.runPlatformCliSmoke
import kotlin.test.Test

/** Node.js host smoke test: the full init/add/commit/log/status flow. */
class JsCliHostTest {
    @Test
    fun nodeHostRunsTheCoreCliFlow() {
        val root = createTempDirectory("kgit-js-cli-")
        try {
            runPlatformCliSmoke { env, stdout, stderr ->
                JsCliHost(
                    cwd = root,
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
    fun okioFileStoreBehavesLikeTheCommonContract() {
        val root = createTempDirectory("kgit-js-store-")
        try {
            exerciseOkioFileStore(
                fileSystem = NodeJsFileSystem,
                scratch = root.toPath(),
                symlinksSupported = NodeProcess.platform != "win32",
                executableSupported = NodeProcess.platform != "win32"
            )
        } finally {
            NodeJsFileSystem.deleteRecursively(root.toPath(), mustExist = false)
        }
    }

    @Test
    fun repositoryDiscoveryUsesRealNodeFiles() {
        val root = createTempDirectory("kgit-js-locator-")
        try {
            exerciseOkioRepositoryLocator(
                fileSystem = NodeJsFileSystem,
                scratch = root.toPath(),
                windows = NodeProcess.platform == "win32"
            )
        } finally {
            NodeJsFileSystem.deleteRecursively(root.toPath(), mustExist = false)
        }
    }

    private fun createTempDirectory(prefix: String): String {
        val base = HostPathForTest.tempDirectory()
        return NodeFs.mkdtempSync(HostPathForTest.join(base, prefix))
    }
}

private object HostPathForTest {
    fun tempDirectory(): String = NodeOs.tmpdir()

    fun join(base: String, name: String): String =
        if (base.endsWith("/") || base.endsWith("\\")) "$base$name" else "$base/$name"
}
