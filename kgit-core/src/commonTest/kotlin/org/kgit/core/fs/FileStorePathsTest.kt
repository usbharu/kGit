package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FileStorePathsTest {
    @Test
    fun backslashIsAnOrdinaryFileNameCharacter() {
        assertEquals("back\\slash.txt", FileStorePaths.normalize("back\\slash.txt"))
        assertEquals("dir/back\\slash.txt", FileStorePaths.normalize("dir/back\\slash.txt"))
        assertEquals("\\leading.txt", FileStorePaths.normalize("\\leading.txt"))
        // Parent traversal remains rejected even when it uses the canonical
        // separator, and a component merely containing dots is not special.
        assertEquals("..hidden", FileStorePaths.normalize("..hidden"))
    }

    @Test
    fun absolutePathsAndParentTraversalAreStillRejected() {
        assertFailsWith<IllegalArgumentException> { FileStorePaths.normalize("/absolute") }
        assertFailsWith<IllegalArgumentException> { FileStorePaths.normalize("../outside") }
        assertFailsWith<IllegalArgumentException> { FileStorePaths.normalize("a/../..") }
        assertFailsWith<IllegalArgumentException> { FileStorePaths.normalize("C:/windows") }
        assertFailsWith<IllegalArgumentException> { FileStorePaths.normalize("C:\\windows") }
    }
}
