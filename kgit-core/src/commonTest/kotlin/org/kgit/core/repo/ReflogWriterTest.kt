package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.PersonIdent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReflogWriterTest {
    private val old = ObjectId(ByteArray(20) { 1 })
    private val new = ObjectId(ByteArray(20) { 2 })
    private val ident = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)

    @Test
    fun writesCanonicalLinesForHeadAndBranches() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        writer.append("refs/heads/main", old, new, ident, "commit: first")
        writer.append("HEAD", old, new, ident, "commit: first")

        val expected = "${old.name()} ${new.name()} ${ident.toGitString()}\tcommit: first\n"
        assertEquals(expected, writer.read("refs/heads/main"))
        assertEquals(expected, writer.read("HEAD"))
        assertEquals(expected, gitDir.read("logs/refs/heads/main").decodeToString())
        assertEquals(expected, gitDir.read("logs/HEAD").decodeToString())
        assertTrue(!gitDir.exists("logs/HEAD.lock"))
    }

    @Test
    fun appendsWithoutLosingExistingEntries() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        val third = ObjectId(ByteArray(20) { 3 })
        writer.append("HEAD", old, new, ident, "one")
        writer.append("HEAD", new, third, ident, "two")

        val lines = writer.read("HEAD")!!.lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("\tone"))
        assertTrue(lines[1].startsWith("${new.name()} ${third.name()} "))
        assertTrue(lines[1].endsWith("\ttwo"))
    }

    @Test
    fun anExistingLockIsNeverStolenAndContentIsUnchanged() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        writer.append("HEAD", old, new, ident, "first")
        val before = writer.read("HEAD")
        assertEquals(true, gitDir.createNew("logs/HEAD.lock", "other\n".encodeToByteArray()))

        assertFailsWith<RefUpdateException> {
            writer.append("HEAD", new, old, ident, "second")
        }
        assertEquals(before, writer.read("HEAD"))
        assertEquals("other\n", gitDir.read("logs/HEAD.lock").decodeToString())
    }

    @Test
    fun falseSuppressesWritesAndAlwaysExtendsStandardNamespaces() {
        val gitDir = MemoryFileStore()
        val disabled = GitConfig().apply {
            setString("core", null, "logallrefupdates", "false")
        }
        val disabledWriter = ReflogWriter(gitDir, disabled)
        assertFalse(disabledWriter.shouldLog("HEAD"))
        assertFalse(disabledWriter.shouldLog("refs/heads/main"))
        disabledWriter.append("HEAD", old, new, ident, "commit: first")
        val transaction = disabledWriter.open("HEAD")
        transaction.append(old, new, ident, "commit: first")
        transaction.commit()
        assertNull(disabledWriter.read("HEAD"))

        val enabled = ReflogWriter(gitDir, GitConfig())
        assertTrue(enabled.shouldLog("HEAD"))
        assertTrue(enabled.shouldLog("refs/heads/main"))
        assertTrue(enabled.shouldLog("refs/remotes/origin/main"))
        assertTrue(enabled.shouldLog("refs/notes/commits"))
        assertFalse(enabled.shouldLog("refs/tags/v1"))

        val always = ReflogWriter(gitDir, GitConfig().apply {
            setString("core", null, "logallrefupdates", "always")
        })
        assertTrue(always.shouldLog("refs/tags/v1"))
        assertTrue(always.shouldLog("refs/custom/thing"))
        always.append("refs/tags/v1", ObjectId.ZERO, new, ident, "tag: tagging")
        assertTrue(always.read("refs/tags/v1")!!.endsWith("\ttag: tagging\n"))
    }

    @Test
    fun defaultsFollowCoreBareAndTheRepositoryConfigFile() {
        val gitDir = MemoryFileStore()
        val nonBare = ReflogWriter(gitDir)
        assertTrue(nonBare.shouldLog("HEAD"))
        assertFalse(nonBare.shouldLog("refs/tags/v1"))

        val bareDir = MemoryFileStore()
        GitConfig().apply { setString("core", null, "bare", "true") }
            .save(bareDir, "config")
        assertFalse(ReflogWriter(bareDir).shouldLog("HEAD"))
        assertFalse(ReflogWriter(bareDir).shouldLog("refs/heads/main"))

        val explicitlyEnabled = MemoryFileStore()
        GitConfig().apply {
            setString("core", null, "bare", "true")
            setString("core", null, "logallrefupdates", "true")
        }.save(explicitlyEnabled, "config")
        assertTrue(ReflogWriter(explicitlyEnabled).shouldLog("HEAD"))
        assertTrue(ReflogWriter(explicitlyEnabled).shouldLog("refs/heads/main"))
        assertFalse(ReflogWriter(explicitlyEnabled).shouldLog("refs/tags/v1"))
    }

    @Test
    fun messagesAreKeptOnOneLineAndMissingLogsReadAsNull() {
        val gitDir = MemoryFileStore()
        val writer = ReflogWriter(gitDir)
        assertNull(writer.read("HEAD"))
        writer.append("HEAD", old, new, ident, "line one\nline two\rline three")
        val line = writer.read("HEAD")!!.trimEnd('\n')
        assertEquals("line one line two line three", line.substringAfter('\t'))
        assertEquals(1, writer.read("HEAD")!!.count { it == '\n' })
    }

    @Test
    fun disabledCreationStillAppendsToAnExistingLog() {
        val gitDir = MemoryFileStore()
        ReflogWriter(gitDir).append("refs/heads/main", old, new, ident, "first")
        val disabled = ReflogWriter(gitDir, GitConfig().apply {
            setString("core", null, "logallrefupdates", "false")
        })

        assertTrue(disabled.shouldLog("refs/heads/main"), "an existing reflog must keep recording")
        disabled.append("refs/heads/main", new, old, ident, "second")
        val lines = disabled.read("refs/heads/main")!!.lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(2, lines.size)
        assertTrue(lines[1].endsWith("\tsecond"))
    }
}
