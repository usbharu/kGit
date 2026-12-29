package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.pack.PackBuilder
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

    @Test
    fun repeatedChecksStartFromCleanState() {
        val gitDir = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, MemoryFileStore()) }
        runUnderTest {
            repository.objectDatabase.insert(ObjectType.BLOB, "unreachable\n".encodeToByteArray())
            repository.refDatabase.link("refs/heads/dangling", "refs/heads/missing")
        }

        val service = FsckService(repository)
        val first = runUnderTest { service.check(FsckOptions()) }
        val second = runUnderTest { service.check(FsckOptions()) }

        assertEquals(2, first.exitCode)
        assertTrue(first.stderr.isNotEmpty(), "first check should report the dangling ref")
        assertTrue(first.stdout.isNotEmpty(), "first check should report the dangling blob")
        assertEquals(first, second, "a second check must not accumulate state from the first")
    }

    @Test
    fun rejectsCorruptPacksBeforeWalkingObjects() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = runUnderTest { Repository.init(gitDir, workTree) }
        val fixture = PackBuilder().apply {
            addBase(ObjectType.BLOB, "packed content\n".encodeToByteArray())
        }.build()
        val corruptPack = fixture.pack.copyOf()
        corruptPack[corruptPack.size / 2] =
            (corruptPack[corruptPack.size / 2].toInt() xor 0xFF).toByte()
        gitDir.write("objects/pack/pack-corrupt.pack", corruptPack)
        gitDir.write("objects/pack/pack-corrupt.idx", fixture.index)

        assertFailsWith<CorruptPackException> {
            runUnderTest { FsckService(repository).check(FsckOptions()) }
        }
    }
}
