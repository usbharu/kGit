package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.PersonIdent
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class ReflogWriterTest {
    private val old = ObjectId(ByteArray(20) { 1 })
    private val new = ObjectId(ByteArray(20) { 2 })
    private val ident = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)

    @Test
    fun writesCanonicalLinesForHeadAndBranches() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        runUnderTest { writer.append("refs/heads/main", old, new, ident, "commit: first") }
        runUnderTest { writer.append("HEAD", old, new, ident, "commit: first") }

        val expected = "${old.name()} ${new.name()} ${ident.toGitString()}\tcommit: first\n"
        assertEquals(expected, runUnderTest { writer.read("refs/heads/main") })
        assertEquals(expected, runUnderTest { writer.read("HEAD") })
        assertEquals(expected, gitDir.read("logs/refs/heads/main").decodeToString())
        assertEquals(expected, gitDir.read("logs/HEAD").decodeToString())
        assertTrue(!gitDir.exists("logs/HEAD.lock"))
    }

    @Test
    fun appendsWithoutLosingExistingEntries() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        val third = ObjectId(ByteArray(20) { 3 })
        runUnderTest { writer.append("HEAD", old, new, ident, "one") }
        runUnderTest { writer.append("HEAD", new, third, ident, "two") }

        val lines = runUnderTest { writer.read("HEAD") }!!.lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("\tone"))
        assertTrue(lines[1].startsWith("${new.name()} ${third.name()} "))
        assertTrue(lines[1].endsWith("\ttwo"))
    }

    @Test
    fun anExistingLockIsNeverStolenAndContentIsUnchanged() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        runUnderTest { writer.append("HEAD", old, new, ident, "first") }
        val before = runUnderTest { writer.read("HEAD") }
        assertEquals(true, gitDir.createNew("logs/HEAD.lock", "other\n".encodeToByteArray()))

        assertFailsWith<RefUpdateException> {
            runUnderTest { writer.append("HEAD", new, old, ident, "second") }
        }
        assertEquals(before, runUnderTest { writer.read("HEAD") })
        assertEquals("other\n", gitDir.read("logs/HEAD.lock").decodeToString())
    }

    @Test
    fun falseSuppressesWritesAndAlwaysExtendsStandardNamespaces() {
        val gitDir = MemoryFileStore()
        val disabled = GitConfig().apply {
            setString("core", null, "logallrefupdates", "false")
        }
        val disabledWriter = ReflogWriter(gitDir, disabled)
        assertFalse(runUnderTest { disabledWriter.shouldLog("HEAD") })
        assertFalse(runUnderTest { disabledWriter.shouldLog("refs/heads/main") })
        runUnderTest { disabledWriter.append("HEAD", old, new, ident, "commit: first") }
        val transaction = runUnderTest { disabledWriter.open("HEAD") }
        runUnderTest { transaction.append(old, new, ident, "commit: first") }
        runUnderTest { transaction.commit() }
        assertNull(runUnderTest { disabledWriter.read("HEAD") })

        val enabled = ReflogWriter(gitDir, GitConfig())
        assertTrue(runUnderTest { enabled.shouldLog("HEAD") })
        assertTrue(runUnderTest { enabled.shouldLog("refs/heads/main") })
        assertTrue(runUnderTest { enabled.shouldLog("refs/remotes/origin/main") })
        assertTrue(runUnderTest { enabled.shouldLog("refs/notes/commits") })
        assertFalse(runUnderTest { enabled.shouldLog("refs/tags/v1") })

        val always = ReflogWriter(gitDir, GitConfig().apply {
            setString("core", null, "logallrefupdates", "always")
        })
        assertTrue(runUnderTest { always.shouldLog("refs/tags/v1") })
        assertTrue(runUnderTest { always.shouldLog("refs/custom/thing") })
        runUnderTest { always.append("refs/tags/v1", ObjectId.ZERO, new, ident, "tag: tagging") }
        assertTrue(runUnderTest { always.read("refs/tags/v1") }!!.endsWith("\ttag: tagging\n"))
    }

    @Test
    fun defaultsFollowCoreBareAndTheRepositoryConfigFile() {
        val gitDir = MemoryFileStore()
        val nonBare = ReflogWriter(gitDir)
        assertTrue(runUnderTest { nonBare.shouldLog("HEAD") })
        assertFalse(runUnderTest { nonBare.shouldLog("refs/tags/v1") })

        val bareDir = MemoryFileStore()
        GitConfig().apply { setString("core", null, "bare", "true") }
            .save(bareDir, "config")
        assertFalse(runUnderTest { ReflogWriter(bareDir).shouldLog("HEAD") })
        assertFalse(runUnderTest { ReflogWriter(bareDir).shouldLog("refs/heads/main") })

        val explicitlyEnabled = MemoryFileStore()
        GitConfig().apply {
            setString("core", null, "bare", "true")
            setString("core", null, "logallrefupdates", "true")
        }.save(explicitlyEnabled, "config")
        assertTrue(runUnderTest { ReflogWriter(explicitlyEnabled).shouldLog("HEAD") })
        assertTrue(runUnderTest { ReflogWriter(explicitlyEnabled).shouldLog("refs/heads/main") })
        assertFalse(runUnderTest { ReflogWriter(explicitlyEnabled).shouldLog("refs/tags/v1") })
    }

    @Test
    fun messagesAreKeptOnOneLineAndMissingLogsReadAsNull() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        assertNull(runUnderTest { writer.read("HEAD") })
        runUnderTest { writer.append("HEAD", old, new, ident, "line one\nline two\rline three") }
        val line = runUnderTest { writer.read("HEAD") }!!.trimEnd('\n')
        assertEquals("line one line two line three", line.substringAfter('\t'))
        assertEquals(1, runUnderTest { writer.read("HEAD") }!!.count { it == '\n' })
    }

    @Test
    fun disabledCreationStillAppendsToAnExistingLog() {
        val gitDir = MemoryFileStore()
        runUnderTest { ReflogWriter(gitDir).append("refs/heads/main", old, new, ident, "first") }
        val disabled = ReflogWriter(gitDir, GitConfig().apply {
            setString("core", null, "logallrefupdates", "false")
        })

        assertTrue(
            runUnderTest { disabled.shouldLog("refs/heads/main") },
            "an existing reflog must keep recording"
        )
        runUnderTest { disabled.append("refs/heads/main", new, old, ident, "second") }
        val lines = runUnderTest { disabled.read("refs/heads/main") }!!
            .lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(2, lines.size)
        assertTrue(lines[1].endsWith("\tsecond"))
    }
}
