package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class FileModeTest {
    @Test
    fun canonicalOctalRepresentations() {
        assertEquals("40000", runUnderTest { FileMode.TREE.toString() })
        assertEquals("100644", runUnderTest { FileMode.REGULAR_FILE.toString() })
        assertEquals("100755", runUnderTest { FileMode.EXECUTABLE_FILE.toString() })
        assertEquals("120000", runUnderTest { FileMode.SYMLINK.toString() })
        assertEquals("160000", runUnderTest { FileMode.GITLINK.toString() })
    }

    @Test
    fun parsesEveryKnownMode() {
        assertEquals(FileMode.TREE, runUnderTest { FileMode.parse("40000") })
        assertEquals(FileMode.TREE, runUnderTest { FileMode.parse("040000") })
        assertEquals(FileMode.REGULAR_FILE, runUnderTest { FileMode.parse("100644") })
        assertEquals(FileMode.EXECUTABLE_FILE, runUnderTest { FileMode.parse("100755") })
        assertEquals(FileMode.SYMLINK, runUnderTest { FileMode.parse("120000") })
        assertEquals(FileMode.GITLINK, runUnderTest { FileMode.parse("160000") })
    }

    @Test
    fun roundTripsFromBits() {
        for (mode in FileMode.values()) {
            assertEquals(mode, runUnderTest { FileMode.fromBits(mode.bits) })
            assertEquals(mode, runUnderTest { FileMode.parse(mode.toString()) })
        }
    }

    @Test
    fun classification() {
        assertTrue(runUnderTest { FileMode.TREE.isTree })
        assertTrue(!runUnderTest { FileMode.TREE.isBlob })
        assertTrue(runUnderTest { FileMode.REGULAR_FILE.isBlob })
        assertTrue(runUnderTest { FileMode.EXECUTABLE_FILE.isBlob })
        assertTrue(runUnderTest { FileMode.SYMLINK.isBlob })
        assertTrue(runUnderTest { FileMode.GITLINK.isGitlink })
        assertTrue(runUnderTest { FileMode.EXECUTABLE_FILE.isExecutableFile })
    }

    @Test
    fun rejectsUnknownAndMalformedModes() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.parse("100664") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.parse("100600") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.parse("999999") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.parse("abc") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.parse("") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.parse("777777777777777777777") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileMode.fromBits(0) } }
    }
}
