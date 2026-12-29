package org.kgit.core.fs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class FileStorePathsTest {
    @Test
    fun backslashIsAnOrdinaryFileNameCharacter() {
        assertEquals("back\\slash.txt", runUnderTest { FileStorePaths.normalize("back\\slash.txt") })
        assertEquals("dir/back\\slash.txt", runUnderTest { FileStorePaths.normalize("dir/back\\slash.txt") })
        assertEquals("dir\\file", runUnderTest { FileStorePaths.normalize("dir\\file") })
        assertEquals("dir/B:c", runUnderTest { FileStorePaths.normalize("dir/B:c") })
        // Parent traversal remains rejected even when it uses the canonical
        // separator, and a component merely containing dots is not special.
        assertEquals("..hidden", runUnderTest { FileStorePaths.normalize("..hidden") })
    }

    @Test
    fun absolutePathsAndParentTraversalAreStillRejected() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("/absolute") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("../outside") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("a/../..") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("C:/windows") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("C:\\windows") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("\\foo") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("\\\\server\\share") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("C:") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { FileStorePaths.normalize("C:foo") } }
    }
}
