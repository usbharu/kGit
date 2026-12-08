package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class LinkedWorktreeTest {
    private val gitDir = "/work/project/.git/worktrees/linked"

    @Test
    fun resolvesRelativeCommonDirLexically() {
        assertEquals(
            "/work/project/.git",
            runUnderTest { LinkedWorktree.resolveHostPath(gitDir, "../..") }
        )
        assertEquals(
            "/work/project/.git",
            runUnderTest { LinkedWorktree.resolveHostPath(gitDir, "../../") }
        )
        assertEquals(
            "/work/project/linked/.git",
            runUnderTest { LinkedWorktree.resolveHostPath(gitDir, "../../../linked/.git") }
        )
    }

    @Test
    fun resolvesAbsoluteAndWindowsPaths() {
        assertEquals(
            "/other/repo/.git",
            runUnderTest { LinkedWorktree.resolveHostPath(gitDir, "/other/repo/.git") }
        )
        assertEquals(
            "/other/repo/.git",
            runUnderTest { LinkedWorktree.resolveHostPath(gitDir, "/other/repo/../repo/.git") }
        )
        assertEquals(
            "C:/repo/.git",
            runUnderTest {
                LinkedWorktree.resolveHostPath(
                    "C:\\repo\\.git\\worktrees\\linked",
                    "..\\.."
                )
            }
        )
    }

    @Test
    fun linkedGitDirNeedsHeadAndCommondir() {
        val store = MemoryFileStore()
        assertFalse(runUnderTest { Repository.isGitDir(store) })

        store.write("HEAD", "ref: refs/heads/linked\n".encodeToByteArray())
        assertFalse(runUnderTest { Repository.isGitDir(store) })

        store.write("commondir", "../..\n".encodeToByteArray())
        assertTrue(runUnderTest { Repository.isGitDir(store) })
    }
}
