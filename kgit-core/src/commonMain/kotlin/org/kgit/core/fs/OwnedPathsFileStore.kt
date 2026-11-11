package org.kgit.core.fs

/**
 * A [FileStore] decorator that records exactly which paths a short-lived
 * operation created.
 *
 * Clone uses it so failure cleanup cannot delete a file another process created
 * in the destination after the emptiness check. Overwriting or moving an
 * unowned existing path is refused rather than silently replacing concurrent
 * data.
 */
internal class OwnedPathsFileStore(private val delegate: FileStore) : FileStore {
    private val owned = LinkedHashSet<String>()

    /** Paths this store created; exposed for diagnostics/tests. */
    val ownedPaths: Set<String> get() = owned.toSet()

    override fun exists(path: String): Boolean = delegate.exists(canonical(path))

    override fun isDirectory(path: String): Boolean = delegate.isDirectory(canonical(path))

    override fun isFile(path: String): Boolean = delegate.isFile(canonical(path))

    override fun isSymbolicLink(path: String): Boolean = delegate.isSymbolicLink(canonical(path))

    override fun readSymbolicLink(path: String): String =
        delegate.readSymbolicLink(canonical(path))

    override fun writeSymbolicLink(path: String, target: String) {
        val key = canonical(path)
        val parents = missingParents(key)
        if (delegate.exists(key) && key !in owned) {
            throw ConcurrentCloneWriteException(key)
        }
        delegate.writeSymbolicLink(key, target)
        owned.addAll(parents)
        owned.add(key)
    }

    override fun isExecutable(path: String): Boolean = delegate.isExecutable(canonical(path))

    override fun read(path: String): ByteArray = delegate.read(canonical(path))

    override fun readRange(path: String, offset: Long, length: Int): ByteArray =
        delegate.readRange(canonical(path), offset, length)

    override fun readLimited(path: String, maxBytes: Long): ByteArray =
        delegate.readLimited(canonical(path), maxBytes)

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        val key = canonical(path)
        val parents = missingParents(key)
        if (delegate.exists(key) && key !in owned) {
            throw ConcurrentCloneWriteException(key)
        }
        delegate.write(key, data, executable)
        owned.addAll(parents)
        owned.add(key)
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        val key = canonical(path)
        val parents = missingParents(key)
        val created = delegate.createNew(key, data, executable)
        if (created) {
            owned.addAll(parents)
            owned.add(key)
        }
        return created
    }

    override fun mkdirs(path: String) {
        val key = canonical(path)
        val parents = missingParents(key)
        val existed = delegate.exists(key)
        delegate.mkdirs(key)
        if (!existed) {
            owned.addAll(parents)
            owned.add(key)
        }
    }

    override fun list(path: String): List<FileInfo> = delegate.list(canonical(path))

    override fun delete(path: String) {
        val key = canonical(path)
        if (delegate.exists(key) && key !in owned) {
            throw ConcurrentCloneWriteException(key)
        }
        delegate.delete(key)
        owned.remove(key)
    }

    override fun deleteRecursively(path: String) {
        val key = canonical(path)
        if (!delegate.exists(key)) return
        if (key !in owned && !hasOwnedDescendant(key)) {
            throw ConcurrentCloneWriteException(key)
        }
        deleteOwnedTree(key)
    }

    override fun move(from: String, to: String) {
        val source = canonical(from)
        val target = canonical(to)
        if (delegate.exists(source) && source !in owned) {
            throw ConcurrentCloneWriteException(source)
        }
        if (delegate.exists(target) && target !in owned) {
            throw ConcurrentCloneWriteException(target)
        }
        val parents = missingParents(target)
        delegate.move(source, target)
        owned.remove(source)
        owned.addAll(parents)
        owned.add(target)
    }

    override fun size(path: String): Long = delegate.size(canonical(path))

    override fun lastModified(path: String): Long = delegate.lastModified(canonical(path))

    override fun setExecutable(path: String, executable: Boolean) =
        delegate.setExecutable(canonical(path), executable)

    /**
     * Removes only paths recorded as owned. Directories that gained unowned
     * (concurrent) children are left in place, so cleanup never deletes data
     * this operation did not create.
     *
     * @return human-readable paths/errors that could not be removed.
     */
    fun cleanupOwned(): List<String> {
        val errors = ArrayList<String>()
        val files = owned
            .filter { !delegate.isDirectory(it) }
            .sortedByDescending { depth(it) }
        for (path in files) {
            try {
                if (delegate.exists(path) && !delegate.isDirectory(path)) {
                    delegate.delete(path)
                }
                owned.remove(path)
            } catch (exception: Throwable) {
                errors.add("$path: ${describe(exception)}")
            }
        }

        val directories = owned
            .filter { delegate.isDirectory(it) }
            .sortedByDescending { depth(it) }
        for (path in directories) {
            try {
                if (!delegate.isDirectory(path)) {
                    owned.remove(path)
                    continue
                }
                if (delegate.list(path).isEmpty()) {
                    delegate.delete(path)
                    owned.remove(path)
                }
                // A non-empty directory contains concurrent data; preserving it
                // is the point of ownership tracking, not an error.
            } catch (exception: Throwable) {
                errors.add("$path: ${describe(exception)}")
            }
        }
        return errors
    }

    private fun deleteOwnedTree(path: String) {
        if (!delegate.isDirectory(path)) {
            if (path in owned) {
                delegate.delete(path)
                owned.remove(path)
            }
            return
        }
        for (entry in delegate.list(path)) {
            val child = if (path.isEmpty()) entry.name else "$path/${entry.name}"
            if (child in owned || hasOwnedDescendant(child)) {
                deleteOwnedTree(child)
            }
        }
        if (delegate.isDirectory(path) && delegate.list(path).isEmpty()) {
            delegate.delete(path)
            owned.remove(path)
        }
    }

    private fun missingParents(path: String): List<String> {
        val result = ArrayList<String>()
        var parent = FileStorePaths.parent(path)
        while (parent.isNotEmpty()) {
            if (delegate.exists(parent)) break
            result.add(parent)
            parent = FileStorePaths.parent(parent)
        }
        return result
    }

    private fun hasOwnedDescendant(path: String): Boolean {
        val prefix = "$path/"
        return owned.any { it.startsWith(prefix) }
    }

    private fun depth(path: String): Int = path.count { it == '/' } + 1

    private fun describe(exception: Throwable): String =
        exception.message ?: exception::class.simpleName ?: "unknown error"

    private fun canonical(path: String): String = FileStorePaths.normalize(path)
}

/** Refuses to replace a path this clone did not create. */
internal class ConcurrentCloneWriteException(path: String) :
    IllegalStateException(
        "refusing to overwrite or delete a concurrent change in the clone " +
            "destination: $path"
    )
