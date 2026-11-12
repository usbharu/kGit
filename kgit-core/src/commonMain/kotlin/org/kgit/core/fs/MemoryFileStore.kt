package org.kgit.core.fs

import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException

/**
 * An in-memory [FileStore] used by common tests and by callers that need a
 * disposable repository without touching the host filesystem.
 *
 * The store has a deterministic, injectable clock. Tests can either supply a
 * mutable clock function, call [advanceTime] to move the store's internal clock
 * forward, or set a specific mtime with [setLastModified].
 */
class MemoryFileStore(private var clock: () -> Long = { 0L }) : FileStore {
    /** Non-regular entry kinds that tests can put in a [MemoryFileStore]. */
    enum class SpecialFileType {
        FIFO,
        SOCKET,
        DEVICE
    }

    private sealed interface Node {
        var lastModified: Long
    }

    private class FileNode(
        var data: ByteArray,
        override var lastModified: Long,
        var executable: Boolean
    ) : Node

    private class DirectoryNode(override var lastModified: Long) : Node

    private class SymlinkNode(
        var target: ByteArray,
        override var lastModified: Long
    ) : Node

    private class SpecialNode(
        val type: SpecialFileType,
        override var lastModified: Long
    ) : Node

    /** Canonical relative path to node. `""` is the root directory. */
    private val nodes = linkedMapOf<String, Node>()

    private val createLock = Any()

    private var clockOffset = 0L

    init {
        nodes[""] = DirectoryNode(now())
    }

    /** Replaces the clock function used for subsequent mutations. */
    fun setClock(clock: () -> Long) {
        this.clock = clock
    }

    /** Moves the store's clock forward by [millis] milliseconds. */
    fun advanceTime(millis: Long) {
        require(millis >= 0) { "time must not move backwards: $millis" }
        clockOffset += millis
    }

    /** Overrides the recorded modification time of [path]. */
    fun setLastModified(path: String, time: Long) {
        val key = canonical(path)
        val node = nodes[key] ?: throw NoSuchFileException(key)
        node.lastModified = time
    }

    override fun isExecutable(path: String): Boolean {
        val key = canonical(path)
        return (nodes[key] as? FileNode)?.executable ?: false
    }

    override fun exists(path: String): Boolean = canonical(path) in nodes

    override fun isDirectory(path: String): Boolean = nodes[canonical(path)] is DirectoryNode

    override fun isFile(path: String): Boolean = nodes[canonical(path)] is FileNode

    override fun isRegularFile(path: String): Boolean = nodes[canonical(path)] is FileNode

    override fun isSymbolicLink(path: String): Boolean = nodes[canonical(path)] is SymlinkNode

    override fun readSymbolicLink(path: String): String =
        decodeSymbolicLinkTarget(readSymbolicLinkBytes(path))

    override fun readSymbolicLinkBytes(path: String): ByteArray {
        val key = canonical(path)
        val node = nodes[key] ?: throw NoSuchFileException(key)
        if (node !is SymlinkNode) throw IllegalArgumentException("not a symbolic link: $key")
        return node.target.copyOf()
    }

    override fun writeSymbolicLink(path: String, target: String) {
        writeSymbolicLinkBytes(path, target.encodeToByteArray())
    }

    override fun writeSymbolicLinkBytes(path: String, target: ByteArray) {
        val key = canonical(path)
        require(key.isNotEmpty()) { "cannot create a symbolic link at the store root" }
        val parent = FileStorePaths.parent(key)
        ensureDirectory(parent)
        if (nodes[key] is DirectoryNode) {
            throw IllegalArgumentException("cannot replace directory with symbolic link: $key")
        }
        nodes[key] = SymlinkNode(target.copyOf(), now())
        touch(parent)
    }

    /**
     * Adds a FIFO, socket or device node at [path]. This exists so common tests
     * can exercise status/add/checkout behavior on entries that are not
     * regular files.
     */
    fun writeSpecialFile(path: String, type: SpecialFileType) {
        val key = canonical(path)
        require(key.isNotEmpty()) { "cannot create a special file at the store root" }
        val parent = FileStorePaths.parent(key)
        ensureDirectory(parent)
        if (nodes[key] is DirectoryNode) {
            throw IllegalArgumentException("cannot replace directory with special file: $key")
        }
        nodes[key] = SpecialNode(type, now())
        touch(parent)
    }

    override fun read(path: String): ByteArray {
        val key = canonical(path)
        val node = resolveForRead(key, path)
        if (node !is FileNode) throw IllegalArgumentException("not a file: $key")
        return node.data.copyOf()
    }

    override fun readLimited(path: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0) { "maxBytes must not be negative: $maxBytes" }
        val key = canonical(path)
        val node = resolveForRead(key, path)
        if (node !is FileNode) throw IllegalArgumentException("not a file: $key")
        val size = node.data.size.toLong()
        if (size > maxBytes) throw FileTooLargeException(key, size, maxBytes)
        return node.data.copyOf()
    }

    override fun readRange(path: String, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "offset must not be negative: $offset" }
        require(length >= 0) { "length must not be negative: $length" }
        val key = canonical(path)
        val node = resolveForRead(key, path)
        if (node !is FileNode) throw IllegalArgumentException("not a file: $key")
        FileStorePaths.requireRange(key, offset, length, node.data.size.toLong())
        return node.data.copyOfRange(offset.toInt(), (offset + length).toInt())
    }

    override fun write(path: String, data: ByteArray, executable: Boolean) {
        val key = canonical(path)
        require(key.isNotEmpty()) { "cannot write to the store root" }
        val parent = FileStorePaths.parent(key)
        ensureDirectory(parent)

        val existing = nodes[key]
        if (existing is DirectoryNode) throw IllegalArgumentException("cannot write to directory: $key")
        if (existing is SymlinkNode) {
            throw IllegalArgumentException("refusing to write through symbolic link: $key")
        }
        nodes[key] = FileNode(data.copyOf(), now(), executable)
        touch(parent)
    }

    override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
        val key = canonical(path)
        require(key.isNotEmpty()) { "cannot create the store root" }
        val parent = FileStorePaths.parent(key)
        ensureDirectory(parent)

        // The existence check and insertion must be one atomic step so two
        // callers racing for the same lock path cannot both succeed.
        return withFileStoreLock(createLock) {
            if (key in nodes) {
                false
            } else {
                nodes[key] = FileNode(data.copyOf(), now(), executable)
                touch(parent)
                true
            }
        }
    }

    override fun mkdirs(path: String) {
        ensureDirectory(canonical(path))
    }

    override fun list(path: String): List<FileInfo> {
        val key = canonical(path)
        val node = nodes[key] ?: throw NoSuchFileException(key)
        if (node !is DirectoryNode) throw IllegalArgumentException("not a directory: $key")

        val prefix = if (key.isEmpty()) "" else "$key/"
        val result = ArrayList<FileInfo>()
        for ((childPath, child) in nodes) {
            if (childPath.isEmpty() || !childPath.startsWith(prefix)) continue
            val remainder = childPath.substring(prefix.length)
            if (remainder.isEmpty() || '/' in remainder) continue
            result.add(
                FileInfo(
                    name = remainder,
                    isDirectory = child is DirectoryNode,
                    size = when (child) {
                        is FileNode -> child.data.size.toLong()
                        is SymlinkNode -> child.target.size.toLong()
                        is DirectoryNode, is SpecialNode -> 0L
                    },
                    lastModified = child.lastModified,
                    isSymbolicLink = child is SymlinkNode,
                    isRegularFile = child is FileNode
                )
            )
        }
        result.sortBy { it.name }
        return result
    }

    override fun delete(path: String) {
        val key = canonical(path)
        require(key.isNotEmpty()) { "cannot delete the store root" }
        val node = nodes[key] ?: throw NoSuchFileException(key)
        if (node is DirectoryNode && hasChildren(key)) {
            throw IllegalArgumentException("directory not empty: $key")
        }
        nodes.remove(key)
        touch(FileStorePaths.parent(key))
    }

    override fun deleteRecursively(path: String) {
        val key = canonical(path)
        if (key.isEmpty()) {
            nodes.clear()
            nodes[""] = DirectoryNode(now())
            return
        }
        if (key !in nodes) return

        val prefix = "$key/"
        val iterator = nodes.keys.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (candidate == key || candidate.startsWith(prefix)) iterator.remove()
        }
        touch(FileStorePaths.parent(key))
    }

    override fun move(from: String, to: String) {
        val sourceKey = canonical(from)
        val targetKey = canonical(to)
        require(sourceKey.isNotEmpty() && targetKey.isNotEmpty()) { "cannot move the store root" }
        val source = nodes[sourceKey] ?: throw NoSuchFileException(sourceKey)
        if (sourceKey == targetKey) return
        if (source is DirectoryNode && targetKey.startsWith("$sourceKey/")) {
            throw IllegalArgumentException("cannot move a directory into itself: $sourceKey")
        }

        val target = nodes[targetKey]
        if (target != null) {
            when {
                source !is DirectoryNode && target is DirectoryNode ->
                    throw IllegalArgumentException("cannot replace directory with file: $targetKey")
                source is DirectoryNode && target !is DirectoryNode ->
                    throw IllegalArgumentException("cannot replace file with directory: $targetKey")
                source is DirectoryNode && target is DirectoryNode && hasChildren(targetKey) ->
                    throw IllegalArgumentException("cannot replace non-empty directory: $targetKey")
            }
        }

        val parent = FileStorePaths.parent(targetKey)
        ensureDirectory(parent)

        val moved = linkedMapOf<String, Node>()
        for ((candidate, node) in nodes) {
            if (candidate == sourceKey || candidate.startsWith("$sourceKey/")) {
                val suffix = candidate.substring(sourceKey.length)
                moved[targetKey + suffix] = node
            }
        }
        if (target != null) {
            val targetPrefix = "$targetKey/"
            val iterator = nodes.keys.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                if (candidate == targetKey || candidate.startsWith(targetPrefix)) iterator.remove()
            }
        }
        val sourcePrefix = "$sourceKey/"
        val sourceIterator = nodes.keys.iterator()
        while (sourceIterator.hasNext()) {
            val candidate = sourceIterator.next()
            if (candidate == sourceKey || candidate.startsWith(sourcePrefix)) sourceIterator.remove()
        }
        nodes.putAll(moved)
        touch(parent)
        touch(FileStorePaths.parent(sourceKey))
    }

    override fun size(path: String): Long {
        val key = canonical(path)
        return when (val node = nodes[key] ?: throw NoSuchFileException(key)) {
            is FileNode -> node.data.size.toLong()
            is SymlinkNode -> node.target.size.toLong()
            is DirectoryNode, is SpecialNode -> 0L
        }
    }

    override fun lastModified(path: String): Long {
        val key = canonical(path)
        return (nodes[key] ?: throw NoSuchFileException(key)).lastModified
    }

    override fun setExecutable(path: String, executable: Boolean) {
        val key = canonical(path)
        val node = nodes[key] ?: throw NoSuchFileException(key)
        if (node !is FileNode) throw IllegalArgumentException("not a regular file: $key")
        node.executable = executable
    }

    /**
     * Follows in-store symbolic links for reads, mirroring the NIO store's
     * "reads may follow links that stay inside the root" behavior. Cycles and
     * escaping targets are rejected.
     */
    private fun resolveForRead(key: String, displayPath: String): Node {
        var current = key
        var hops = 0
        while (true) {
            val node = nodes[current] ?: throw NoSuchFileException(displayPath)
            if (node !is SymlinkNode) return node
            if (hops++ >= MAX_SYMLINK_HOPS) {
                throw IllegalArgumentException("too many symbolic links: $displayPath")
            }
            current = resolveLinkTarget(current, node.target, displayPath)
        }
    }

    private fun resolveLinkTarget(
        linkKey: String,
        targetBytes: ByteArray,
        displayPath: String
    ): String {
        val target = targetBytes.decodeToString()
        val stack = if (target.startsWith("/") || target.startsWith("\\")) {
            mutableListOf()
        } else {
            val parent = FileStorePaths.parent(linkKey)
            if (parent.isEmpty()) mutableListOf() else parent.split('/').toMutableList()
        }
        for (component in target.replace('\\', '/').split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) {
                        throw IllegalArgumentException(
                            "symbolic link escapes the store root: $displayPath"
                        )
                    }
                    stack.removeAt(stack.lastIndex)
                }
                else -> stack.add(component)
            }
        }
        return stack.joinToString("/")
    }

    private fun canonical(path: String): String = FileStorePaths.normalize(path)

    private fun now(): Long = clock() + clockOffset

    private fun ensureDirectory(path: String) {
        if (path.isEmpty()) return
        var current = ""
        for (component in path.split('/')) {
            current = if (current.isEmpty()) component else "$current/$component"
            when (val node = nodes[current]) {
                null -> nodes[current] = DirectoryNode(now())
                is DirectoryNode -> Unit
                is FileNode, is SymlinkNode, is SpecialNode ->
                    throw IllegalArgumentException("not a directory: $current")
            }
        }
        nodes[path]?.lastModified = now()
    }

    private fun hasChildren(path: String): Boolean {
        val prefix = "$path/"
        return nodes.keys.any { it.startsWith(prefix) }
    }

    private fun touch(path: String) {
        (nodes[path] as? DirectoryNode)?.lastModified = now()
    }

    private companion object {
        const val MAX_SYMLINK_HOPS = 40
    }
}
