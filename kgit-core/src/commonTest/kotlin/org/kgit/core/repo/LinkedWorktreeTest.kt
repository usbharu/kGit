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
    fun resolvesUncPathsWithoutCollapsingTheSharePrefix() {
        assertEquals(
            "//server/share/repo/.git",
            runUnderTest {
                LinkedWorktree.resolveHostPath(
                    "//server/share/repo/.git/worktrees/linked",
                    "../.."
                )
            }
        )
        assertEquals(
            "//server/share/repo/.git",
            runUnderTest {
                LinkedWorktree.resolveHostPath(
                    "\\\\server\\share\\repo\\.git\\worktrees\\linked",
                    "..\\.."
                )
            }
        )
        assertEquals(
            "//server/share",
            runUnderTest { LinkedWorktree.resolveHostPath("//server/share", "../../..") }
        )
        assertEquals(
            "//server/other/.git",
            runUnderTest { LinkedWorktree.resolveHostPath(gitDir, "//server/other/.git") }
        )
    }

    @Test
    fun listsBranchesCheckedOutAcrossMainAndLinkedWorktrees() {
        val common = MemoryFileStore()
        common.write("HEAD", "ref: refs/heads/main\n".encodeToByteArray())
        common.write("worktrees/one/HEAD", "ref: refs/heads/topic\n".encodeToByteArray())
        common.write("worktrees/two/HEAD", "${"a".repeat(40)}\n".encodeToByteArray())
        common.write("worktrees/three/HEAD", "ref: refs/heads/other\n".encodeToByteArray())

        val uses = runUnderTest { LinkedWorktree.branchUses(common) }
        assertEquals(listOf("main", "topic", "other"), uses.map { it.branch })
        assertTrue(uses[0].isMain)
        assertTrue(uses.drop(1).none { it.isMain })
        assertTrue(uses.none { it.isCurrent })
    }

    @Test
    fun retargetsEveryHeadPointingAtTheRenamedBranch() {
        val common = MemoryFileStore()
        common.write("HEAD", "ref: refs/heads/main\n".encodeToByteArray())
        common.write("worktrees/one/HEAD", "ref: refs/heads/main\n".encodeToByteArray())
        common.write("worktrees/two/HEAD", "ref: refs/heads/other\n".encodeToByteArray())
        val detached = "${"b".repeat(40)}\n"
        common.write("worktrees/three/HEAD", detached.encodeToByteArray())

        val updated = runUnderTest {
            LinkedWorktree.retargetBranchHead(
                common,
                "refs/heads/main",
                "refs/heads/trunk"
            )
        }
        assertEquals(2, updated)
        assertEquals("ref: refs/heads/trunk\n", common.read("HEAD").decodeToString())
        assertEquals(
            "ref: refs/heads/trunk\n",
            common.read("worktrees/one/HEAD").decodeToString()
        )
        assertEquals(
            "ref: refs/heads/other\n",
            common.read("worktrees/two/HEAD").decodeToString()
        )
        assertEquals(detached, common.read("worktrees/three/HEAD").decodeToString())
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
