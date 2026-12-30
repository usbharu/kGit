@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.kgit.cli.fs

import kotlinx.cinterop.convert
import okio.FileSystem
import okio.Path.Companion.toPath
import org.kgit.cli.fs.okioTestTempDirectory
import platform.posix.chmod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformPermissionsNativeTest {
    @Test
    fun executableCheckUsesOwnerExecuteBitOnly() {
        val root = okioTestTempDirectory(FileSystem.SYSTEM, "kgit-native-permissions-")
        try {
            val file = root / "mode.sh"
            FileSystem.SYSTEM.write(file) { writeUtf8("#!/bin/sh\n") }
            val path = file.toString()

            // Group execute alone is not an executable file for git/kGit.
            assertEquals(0, chmod(path, 0x8.convert()))
            assertFalse(platformIsExecutable(path))

            // Owner execute is the single bit that counts.
            assertEquals(0, chmod(path, 0x40.convert()))
            assertTrue(platformIsExecutable(path))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }
}
