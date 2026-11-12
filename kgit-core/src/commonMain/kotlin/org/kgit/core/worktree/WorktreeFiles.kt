package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.ObjectTooLargeException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.TreeItem
import org.kgit.core.storage.ObjectReader

/**
 * Reusable working-tree helpers shared by checkout, reset and path restore.
 *
 * Blob reads are type-checked and size-bounded before the bytes are handed to a
 * [FileStore], so a corrupt tree cannot make the process materialise an
 * arbitrarily large file or write a tree/commit payload as file content.
 */
object WorktreeFiles {
    /** Largest blob payload checkout will write to the working tree. */
    const val DEFAULT_MAX_BLOB_BYTES: Long = 256L * 1024 * 1024

    /** Reads and validates the blob [id], refusing payloads above [maxBytes]. */
    fun readBlob(
        objectReader: ObjectReader,
        id: ObjectId,
        maxBytes: Long = DEFAULT_MAX_BLOB_BYTES
    ): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val raw = objectReader.readRaw(id)
        if (raw.type != ObjectType.BLOB) {
            throw CorruptObjectException(
                "object ${id.name()} is a ${raw.type.label}, not a blob"
            )
        }
        if (raw.data.size.toLong() > maxBytes) {
            throw ObjectTooLargeException(
                minOf(maxBytes, Int.MAX_VALUE.toLong()).toInt(),
                "blob ${id.name()} is ${raw.data.size} bytes, exceeding the limit of $maxBytes"
            )
        }
        return raw.data
    }

    /**
     * Writes [data] as the entry described by [mode].
     *
     * Any existing file or symbolic link at [path] is replaced. A directory is
     * never removed here; callers resolve directory collisions explicitly so an
     * accidental untracked-file loss cannot happen in a helper.
     *
     * [data] is blob content. When [attributes] is supplied, regular files are
     * smudged (`LF` to `CRLF` for text paths) before writing; symlinks and
     * gitlinks are never converted.
     */
    fun writeFile(
        workTree: FileStore,
        path: String,
        mode: FileMode,
        data: ByteArray,
        attributes: GitAttributes? = null
    ) {
        val content = if (attributes != null &&
            (mode.isRegularFile || mode.isExecutableFile)
        ) {
            attributes.smudge(path, data)
        } else {
            data
        }
        when {
            mode.isSymlink -> {
                if (workTree.exists(path) && !workTree.isDirectory(path)) {
                    workTree.delete(path)
                }
                workTree.writeSymbolicLinkBytes(path, data)
            }
            mode.isExecutableFile -> {
                if (workTree.isSymbolicLink(path)) workTree.delete(path)
                workTree.write(path, content, executable = true)
            }
            mode.isRegularFile -> {
                if (workTree.isSymbolicLink(path)) workTree.delete(path)
                workTree.write(path, content, executable = false)
            }
            else -> throw IllegalArgumentException(
                "cannot write mode $mode entry to the working tree: $path"
            )
        }
    }

    /**
     * Deletes a file or symbolic link, or an empty directory.
     *
     * Returns true when something was deleted. A non-empty directory is left
     * untouched and reported as false so the caller can decide whether to warn
     * or refuse. Empty parent directories are pruned on a best-effort basis.
     */
    fun deletePath(workTree: FileStore, path: String, recursive: Boolean = false): Boolean {
        val existed = try {
            if (!workTree.exists(path)) {
                false
            } else if (workTree.isDirectory(path)) {
                when {
                    recursive -> {
                        workTree.deleteRecursively(path)
                        true
                    }
                    workTree.list(path).isEmpty() -> {
                        workTree.delete(path)
                        true
                    }
                    else -> false
                }
            } else {
                workTree.delete(path)
                true
            }
        } catch (_: NoSuchFileException) {
            false
        }
        if (existed) deleteEmptyParents(workTree, path)
        return existed
    }

    /** Removes empty ancestor directories of [path], stopping at the root. */
    fun deleteEmptyParents(workTree: FileStore, path: String) {
        var directory = FileStorePaths.parent(path)
        while (directory.isNotEmpty()) {
            val empty = try {
                workTree.isDirectory(directory) && workTree.list(directory).isEmpty()
            } catch (_: NoSuchFileException) {
                false
            }
            if (!empty) return
            try {
                workTree.delete(directory)
            } catch (_: Exception) {
                return
            }
            directory = FileStorePaths.parent(directory)
        }
    }

    /** Builds an index entry from tree data and freshly written stat data. */
    fun indexEntry(
        item: TreeItem,
        mtimeMillis: Long,
        size: Long
    ): DirCacheEntry = indexEntry(item.pathBytes, item.id, item.mode, mtimeMillis, size)

    /** Builds an index entry from raw path bytes, an object id and a mode. */
    fun indexEntry(
        pathBytes: ByteArray,
        objectId: ObjectId,
        mode: FileMode,
        mtimeMillis: Long,
        size: Long
    ): DirCacheEntry {
        val seconds = floorDiv(mtimeMillis, 1_000L)
        val nanos = ((mtimeMillis - seconds * 1_000L) * 1_000_000L).toInt()
        return DirCacheEntry(
            pathBytes = pathBytes,
            objectId = objectId,
            mode = mode,
            stage = 0,
            ctimeSeconds = seconds.toInt(),
            ctimeNanos = nanos,
            mtimeSeconds = seconds.toInt(),
            mtimeNanos = nanos,
            size = minOf(size, DirCacheEntry.MAX_SIZE)
        )
    }

    private fun floorDiv(value: Long, divisor: Long): Long {
        val quotient = value / divisor
        return if (value < 0 && quotient * divisor != value) quotient - 1 else quotient
    }
}
