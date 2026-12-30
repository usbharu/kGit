package org.kgit.cli

import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Regression coverage for issues found in review of the CLI compatibility
 * work.
 */
class ReviewCliFixesInteropTest {
    @Test
    fun runGitToleratesBrokenPipeWhenGitExitsBeforeReadingStdin() {
        requireGit()
        withTempDir { root ->
            git(root, "init", "-q", "-b", "main")
            val input = "HEAD\n".repeat(200_000).encodeToByteArray()
            val result = runGit(
                root,
                "cat-file",
                "--batch-check=%(bogus)",
                input = input
            )
            assertNotEquals(0, result.exitCode)
            assertTrue(result.stderr.contains("bogus"), result.stderr)
        }
    }
}
