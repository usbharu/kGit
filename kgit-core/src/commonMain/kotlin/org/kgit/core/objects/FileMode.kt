package org.kgit.core.objects

import kotlin.jvm.JvmInline

/**
 * A Git tree entry mode.
 *
 * Git stores modes as octal ASCII in trees (without a leading zero for directories:
 * `40000`, `100644`, ...). Only the modes that Git actually writes are accepted;
 * unknown mode bits are rejected during parsing rather than silently preserved.
 *
 * @property bits the numeric mode value.
 */
@JvmInline
value class FileMode private constructor(val bits: Int) {
    /** True for directory (tree) entries. */
    val isTree: Boolean
        get() = bits == TREE_BITS

    /** True for regular, non-executable files. */
    val isRegularFile: Boolean
        get() = bits == REGULAR_FILE_BITS

    /** True for executable regular files. */
    val isExecutableFile: Boolean
        get() = bits == EXECUTABLE_FILE_BITS

    /** True for symbolic links. */
    val isSymlink: Boolean
        get() = bits == SYMLINK_BITS

    /** True for submodule (gitlink) entries. */
    val isGitlink: Boolean
        get() = bits == GITLINK_BITS

    /** True for a regular file, executable file, or symlink (blob entries). */
    val isBlob: Boolean
        get() = isRegularFile || isExecutableFile || isSymlink

    /**
     * The canonical octal representation used in a Git tree object:
     * `40000`, `100644`, `100755`, `120000` or `160000`.
     */
    override fun toString(): String = bits.toString(8)

    companion object {
        private const val TREE_BITS = 0x4000 // 040000
        private const val REGULAR_FILE_BITS = 0x81A4 // 0100644
        private const val EXECUTABLE_FILE_BITS = 0x81ED // 0100755
        private const val SYMLINK_BITS = 0xA000 // 0120000
        private const val GITLINK_BITS = 0xE000 // 0160000

        /** Directory entry (`040000`). */
        val TREE: FileMode = FileMode(TREE_BITS)

        /** Non-executable regular file (`0100644`). */
        val REGULAR_FILE: FileMode = FileMode(REGULAR_FILE_BITS)

        /** Executable regular file (`0100755`). */
        val EXECUTABLE_FILE: FileMode = FileMode(EXECUTABLE_FILE_BITS)

        /** Symbolic link (`0120000`). */
        val SYMLINK: FileMode = FileMode(SYMLINK_BITS)

        /** Submodule / gitlink entry (`0160000`). */
        val GITLINK: FileMode = FileMode(GITLINK_BITS)

        private val ALL = listOf(TREE, REGULAR_FILE, EXECUTABLE_FILE, SYMLINK, GITLINK)

        /** Returns the mode for [bits], rejecting unknown values. */
        fun fromBits(bits: Int): FileMode = when (bits) {
            TREE_BITS -> TREE
            REGULAR_FILE_BITS -> REGULAR_FILE
            EXECUTABLE_FILE_BITS -> EXECUTABLE_FILE
            SYMLINK_BITS -> SYMLINK
            GITLINK_BITS -> GITLINK
            else -> throw IllegalArgumentException("unknown Git file mode: ${bits.toString(8)}")
        }

        /**
         * Parses the octal ASCII form found in tree objects. Leading zeroes are
         * tolerated, but the value must correspond to a known Git mode.
         */
        fun parse(text: String): FileMode {
            require(text.isNotEmpty()) { "empty file mode" }
            for (character in text) {
                require(character in '0'..'7') { "invalid octal file mode: $text" }
            }
            val bits = text.toIntOrNull(8)
                ?: throw IllegalArgumentException("file mode is out of range: $text")
            return fromBits(bits)
        }

        /** Returns all supported modes in canonical order. */
        fun values(): List<FileMode> = ALL
    }
}
