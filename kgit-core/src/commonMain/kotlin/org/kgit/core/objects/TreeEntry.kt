package org.kgit.core.objects

import org.kgit.core.ObjectId

/**
 * One entry in a Git tree object.
 *
 * @property mode the entry's file mode.
 * @property name the entry name. It must be non-empty and must not contain `/` or
 * NUL. Git itself also accepts `.`, `..` and `.git` as raw tree entry names; they
 * are not rejected here because tree objects are a storage format, not a path
 * validation layer.
 * @property id the object id of the referenced blob, tree or commit.
 */
data class TreeEntry(
    val mode: FileMode,
    val name: String,
    val id: ObjectId
) {
    init {
        require(name.isNotEmpty()) { "tree entry name must not be empty" }
        require('/' !in name) { "tree entry name must not contain '/': $name" }
        require('\u0000' !in name) { "tree entry name must not contain NUL: $name" }
    }

    internal fun sortKey(): ByteArray {
        val nameBytes = name.encodeToByteArray()
        if (!mode.isTree) return nameBytes
        return nameBytes + byteArrayOf('/'.code.toByte())
    }
}
