package org.kgit.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ObjectTypeTest {
    @Test
    fun codesAndLabels() {
        // Git's pack type numbering: commit=1, tree=2, blob=3, tag=4.
        assertEquals(3, ObjectType.BLOB.code)
        assertEquals(2, ObjectType.TREE.code)
        assertEquals(1, ObjectType.COMMIT.code)
        assertEquals(4, ObjectType.TAG.code)

        assertEquals("blob", ObjectType.BLOB.label)
        assertEquals("tree", ObjectType.TREE.label)
        assertEquals("commit", ObjectType.COMMIT.label)
        assertEquals("tag", ObjectType.TAG.label)
        assertEquals("blob", ObjectType.BLOB.toString())
    }

    @Test
    fun fromCode() {
        assertEquals(ObjectType.COMMIT, ObjectType.fromCode(1))
        assertEquals(ObjectType.TREE, ObjectType.fromCode(2))
        assertEquals(ObjectType.BLOB, ObjectType.fromCode(3))
        assertEquals(ObjectType.TAG, ObjectType.fromCode(4))
        assertFailsWith<IllegalArgumentException> { ObjectType.fromCode(0) }
        assertFailsWith<IllegalArgumentException> { ObjectType.fromCode(5) }
    }

    @Test
    fun fromStringIsExact() {
        for (type in ObjectType.entries) assertEquals(type, ObjectType.fromString(type.label))
        assertFailsWith<IllegalArgumentException> { ObjectType.fromString("BLOB") }
        assertFailsWith<IllegalArgumentException> { ObjectType.fromString("") }
        assertFailsWith<IllegalArgumentException> { ObjectType.fromString("ofs-delta") }
    }
}
