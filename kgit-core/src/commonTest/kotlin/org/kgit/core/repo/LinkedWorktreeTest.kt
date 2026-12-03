package org.kgit.core.repo

import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LinkedWorktreeTest {
    private val gitDir = "/work/project/.git/worktrees/linked"

    @Test
    fun resolvesRelativeCommonDirLexically() {
        assertEquals(
            "/work/project/.git",
            LinkedWorktree.resolveHostPath(gitDir, "../..")
        )
        assertEquals(
            "/work/project/.git",
            LinkedWorktree.resolveHostPath(gitDir, "../../")
        )
        assertEquals(
            "/work/project/linked/.git",
            LinkedWorktree.resolveHostPath(gitDir, "../../../linked/.git")
        )
    }

    @Test
    fun resolvesAbsoluteAndWindowsPaths() {
        assertEquals(
            "/other/repo/.git",
            LinkedWorktree.resolveHostPath(gitDir, "/other/repo/.git")
        )
        assertEquals(
            "/other/repo/.git",
            LinkedWorktree.resolveHostPath(gitDir, "/other/repo/../repo/.git")
        )
        assertEquals(
            "C:/repo/.git",
            LinkedWorktree.resolveHostPath(
                "C:\\repo\\.git\\worktrees\\linked",
                "..\\.."
            )
        )
    }

    @Test
    fun linkedGitDirNeedsHeadAndCommondir() {
        val store = MemoryFileStore()
        assertFalse(Repository.isGitDir(store))

        store.write("HEAD", "ref: refs/heads/linked\n".encodeToByteArray())
        assertFalse(Repository.isGitDir(store))

        store.write("commondir", "../..\n".encodeToByteArray())
        assertTrue(Repository.isGitDir(store))
    }
}
