package org.kgit.core

/**
 * The four object types stored in a Git object database.
 *
 * @property code the numeric type code used by pack files, following Git's
 * on-disk numbering rather than enum declaration order.
 * @property label the lowercase name used in loose object headers and on the wire.
 */
enum class ObjectType(val code: Int, val label: String) {
    BLOB(3, "blob"),
    TREE(2, "tree"),
    COMMIT(1, "commit"),
    TAG(4, "tag");

    override fun toString(): String = label

    companion object {
        /** Returns the type with the given pack-file [code]. */
        fun fromCode(code: Int): ObjectType =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("unknown object type code: $code")

        /** Parses an object type label such as `blob` or `commit`. */
        fun fromString(label: String): ObjectType =
            entries.firstOrNull { it.label == label }
                ?: throw IllegalArgumentException("unknown object type: $label")
    }
}
