package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FileModeTest {
    @Test
    fun canonicalOctalRepresentations() {
        assertEquals("40000", FileMode.TREE.toString())
        assertEquals("100644", FileMode.REGULAR_FILE.toString())
        assertEquals("100755", FileMode.EXECUTABLE_FILE.toString())
        assertEquals("120000", FileMode.SYMLINK.toString())
        assertEquals("160000", FileMode.GITLINK.toString())
    }

    @Test
    fun parsesEveryKnownMode() {
        assertEquals(FileMode.TREE, FileMode.parse("40000"))
        assertEquals(FileMode.TREE, FileMode.parse("040000"))
        assertEquals(FileMode.REGULAR_FILE, FileMode.parse("100644"))
        assertEquals(FileMode.EXECUTABLE_FILE, FileMode.parse("100755"))
        assertEquals(FileMode.SYMLINK, FileMode.parse("120000"))
        assertEquals(FileMode.GITLINK, FileMode.parse("160000"))
    }

    @Test
    fun roundTripsFromBits() {
        for (mode in FileMode.values()) {
            assertEquals(mode, FileMode.fromBits(mode.bits))
            assertEquals(mode, FileMode.parse(mode.toString()))
        }
    }

    @Test
    fun classification() {
        assertTrue(FileMode.TREE.isTree)
        assertTrue(!FileMode.TREE.isBlob)
        assertTrue(FileMode.REGULAR_FILE.isBlob)
        assertTrue(FileMode.EXECUTABLE_FILE.isBlob)
        assertTrue(FileMode.SYMLINK.isBlob)
        assertTrue(FileMode.GITLINK.isGitlink)
        assertTrue(FileMode.EXECUTABLE_FILE.isExecutableFile)
    }

    @Test
    fun rejectsUnknownAndMalformedModes() {
        assertFailsWith<IllegalArgumentException> { FileMode.parse("100664") }
        assertFailsWith<IllegalArgumentException> { FileMode.parse("100600") }
        assertFailsWith<IllegalArgumentException> { FileMode.parse("999999") }
        assertFailsWith<IllegalArgumentException> { FileMode.parse("abc") }
        assertFailsWith<IllegalArgumentException> { FileMode.parse("") }
        assertFailsWith<IllegalArgumentException> { FileMode.parse("777777777777777777777") }
        assertFailsWith<IllegalArgumentException> { FileMode.fromBits(0) }
    }
}
