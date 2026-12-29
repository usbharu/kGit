package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class FsckServiceTest {
    @Test
    fun reportsDanglingSymbolicRefsUnderRefsButAllowsUnbornHead() {
        val gitDir = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, MemoryFileStore()) }

        val unborn = runUnderTest { FsckService(repository).check(FsckOptions()) }
        assertEquals(0, unborn.exitCode, unborn.stderr.joinToString("\n"))
        assertTrue(unborn.stderr.isEmpty(), "unborn HEAD must not be an fsck error")

        runUnderTest { repository.refDatabase.link("refs/heads/dangling", "refs/heads/missing") }
        runUnderTest { repository.refDatabase.link("refs/heads/chain", "refs/heads/dangling") }

        val result = runUnderTest { FsckService(repository).check(FsckOptions()) }
        assertEquals(2, result.exitCode)
        val zero = ObjectId.ZERO.name()
        assertTrue(
            "error: refs/heads/dangling: invalid sha1 pointer $zero" in result.stderr,
            result.stderr.joinToString("\n")
        )
        assertTrue(
            "error: refs/heads/chain: invalid sha1 pointer $zero" in result.stderr,
            result.stderr.joinToString("\n")
        )
        assertTrue(
            result.stderr.none { it.startsWith("error: HEAD:") },
            "unborn HEAD must stay allowed: ${result.stderr.joinToString("\n")}"
        )
    }
}
