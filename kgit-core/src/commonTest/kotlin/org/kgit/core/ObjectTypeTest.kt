package org.kgit.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class ObjectTypeTest {
    @Test
    fun codesAndLabels() {
        // Git's pack type numbering: commit=1, tree=2, blob=3, tag=4.
        assertEquals(3, runUnderTest { ObjectType.BLOB.code })
        assertEquals(2, runUnderTest { ObjectType.TREE.code })
        assertEquals(1, runUnderTest { ObjectType.COMMIT.code })
        assertEquals(4, runUnderTest { ObjectType.TAG.code })

        assertEquals("blob", runUnderTest { ObjectType.BLOB.label })
        assertEquals("tree", runUnderTest { ObjectType.TREE.label })
        assertEquals("commit", runUnderTest { ObjectType.COMMIT.label })
        assertEquals("tag", runUnderTest { ObjectType.TAG.label })
        assertEquals("blob", runUnderTest { ObjectType.BLOB.toString() })
    }

    @Test
    fun fromCode() {
        assertEquals(ObjectType.COMMIT, runUnderTest { ObjectType.fromCode(1) })
        assertEquals(ObjectType.TREE, runUnderTest { ObjectType.fromCode(2) })
        assertEquals(ObjectType.BLOB, runUnderTest { ObjectType.fromCode(3) })
        assertEquals(ObjectType.TAG, runUnderTest { ObjectType.fromCode(4) })
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectType.fromCode(0) } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectType.fromCode(5) } }
    }

    @Test
    fun fromStringIsExact() {
        for (type in ObjectType.entries) {
            assertEquals(type, runUnderTest { ObjectType.fromString(type.label) })
        }
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectType.fromString("BLOB") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { ObjectType.fromString("") } }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { ObjectType.fromString("ofs-delta") }
        }
    }
}
