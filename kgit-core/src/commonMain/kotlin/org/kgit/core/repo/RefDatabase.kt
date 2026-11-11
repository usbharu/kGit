package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore

/**
 * Reads and updates refs stored in a Git directory.
 *
 * Loose refs under `refs/` and the `packed-refs` file are both supported. Loose
 * refs take precedence over packed entries. Updates always create a loose ref
 * through a `<name>.lock` file so readers never observe a partially written ref.
 *
 * `HEAD` is a pseudo-ref: it can be read and written through the explicit
 * [head], [setHeadSymbolic], [setHeadDetached] and [link] methods, but it is not
 * considered a normal ref name by [isValidRefName] and is not returned by the
 * default [list].
 */
class RefDatabase(private val gitDir: FileStore) {
    /** Returns the ref stored exactly at [name], or `null` when it does not exist. */
    fun get(name: String): Ref? {
        if (!isStorageRefName(name)) return null
        if (gitDir.isFile(name)) {
            val loose = parseLooseRef(name)
            if (loose != null) return loose
        }
        return readPackedRefs().lastOrNull { it.name == name }
    }

    /**
     * Resolves [name] to an object id, following symbolic refs.
     *
     * Returns `null` when the ref or one of its symbolic targets is missing.
     *
     * @throws IllegalStateException when a symbolic ref cycle or a chain longer
     * than [MAX_SYMBOLIC_DEPTH] is detected.
     */
    fun resolve(name: String): ObjectId? {
        var current = name
        val visited = HashSet<String>()
        var symbolicHops = 0
        while (symbolicHops <= MAX_SYMBOLIC_DEPTH) {
            if (!visited.add(current)) {
                throw IllegalStateException("symbolic ref cycle detected at $current")
            }
            when (val ref = get(current)) {
                null -> return null
                is DirectRef -> return ref.objectId
                is SymbolicRef -> {
                    current = ref.target
                    symbolicHops++
                }
            }
        }
        throw IllegalStateException("symbolic ref chain is too deep at $current")
    }

    /**
     * Lists refs whose names start with [prefix], sorted by name.
     *
     * Loose refs override packed refs. Peeled ids from `packed-refs` are exposed
     * through [DirectRef.peeledObjectId]. `HEAD` is included only when [prefix]
     * explicitly selects it (or when [prefix] is empty).
     */
    fun list(prefix: String = "refs/"): List<Ref> {
        val result = linkedMapOf<String, Ref>()

        if (prefix.isEmpty()) {
            get("HEAD")?.let { result["HEAD"] = it }
            collectLooseRefs("refs/", "refs", result)
            for (ref in readPackedRefs()) {
                if (!result.containsKey(ref.name)) result[ref.name] = ref
            }
            return result.values.toList().sortedBy { it.name }
        }

        get(prefix)?.let { result[prefix] = it }

        val root = if (prefix.endsWith("/")) {
            prefix.dropLast(1)
        } else {
            prefix.substringBeforeLast('/', "")
        }
        collectLooseRefs(prefix, root, result)

        for (ref in readPackedRefs()) {
            if (ref.name.startsWith(prefix) && !result.containsKey(ref.name)) {
                result[ref.name] = ref
            }
        }
        return result.values.toList().sortedBy { it.name }
    }

    /**
     * Atomically writes [newId] to [name].
     *
     * @param expectedOld when non-null, the current direct value must match. Use
     * [ObjectId.ZERO] to require that the ref does not exist.
     * @throws RefUpdateException for invalid names, symbolic refs, lock files,
     * or an expected-old mismatch.
     */
    fun update(name: String, newId: ObjectId, expectedOld: ObjectId? = null) {
        if (!name.startsWith("refs/") || !isValidRefName(name)) {
            throw RefUpdateException("invalid ref name: $name")
        }
        publish(
            name,
            newId.name() + "\n",
            expectedOld,
            allowSymbolicOverwrite = false
        )
    }

    /**
     * Writes a direct object id even when [name] is currently symbolic. This is
     * used by `update-ref --no-deref` and by [setHeadDetached].
     */
    fun writeDirect(name: String, newId: ObjectId, expectedOld: ObjectId? = null) {
        if (!isStorageRefName(name)) throw RefUpdateException("invalid ref name: $name")
        publish(
            name,
            newId.name() + "\n",
            expectedOld,
            allowSymbolicOverwrite = true
        )
    }

    /** Writes `ref: <target>` to [name] atomically. */
    fun link(name: String, target: String) {
        if (!isStorageRefName(name)) throw RefUpdateException("invalid ref name: $name")
        if (!target.startsWith("refs/") || !isValidRefName(target)) {
            throw RefUpdateException("invalid symbolic ref target: $target")
        }
        if (name == target) throw RefUpdateException("symbolic ref $name cannot point to itself")
        publish(
            name,
            "ref: $target\n",
            expectedOld = null,
            allowSymbolicOverwrite = true
        )
    }

    /**
     * Deletes [name], removing both a loose file and any packed entry.
     *
     * A missing ref is a no-op unless [expectedOld] requires an existing value.
     */
    fun delete(name: String, expectedOld: ObjectId? = null) {
        if (name != "HEAD" && (!name.startsWith("refs/") || !isValidRefName(name))) {
            throw RefUpdateException("invalid ref name: $name")
        }

        val lock = "$name.lock"
        acquireLock(lock)
        var packedLockOwned = false
        var packedLockConsumed = false
        try {
            // Acquire both locks unconditionally, before reading any ref state.
            // A missing packed-refs file does not mean pack operations are idle:
            // another process may be about to create it from a stale snapshot.
            acquireLock(PACKED_REFS_LOCK)
            packedLockOwned = true

            val existing = readCurrent(name)
            if (existing == null) {
                if (expectedOld != null && expectedOld != ObjectId.ZERO) {
                    throw RefUpdateException(
                        "ref $name does not exist (expected ${expectedOld.name()})"
                    )
                }
                return
            }
            if (existing is SymbolicRef && expectedOld != null) {
                throw RefUpdateException("cannot compare an object id with symbolic ref $name")
            }
            checkExpectedOld(name, existing, expectedOld)

            // Remove the packed entry first so a failed rewrite leaves the loose
            // ref (and therefore the ref itself) intact. A successful rewrite
            // consumes packed-refs.lock; do not delete that path again in finally.
            packedLockConsumed = rewritePackedRefsLocked(name)
            if (gitDir.isFile(name)) {
                gitDir.delete(name)
            }
        } finally {
            if (packedLockOwned && !packedLockConsumed) removeOwnLock(PACKED_REFS_LOCK)
            removeOwnLock(lock)
        }
    }

    /** Returns the current value of `HEAD`, or `null` when it does not exist. */
    fun head(): Ref? = get("HEAD")

    /** Points `HEAD` at the symbolic ref [target] (normally `refs/heads/<branch>`). */
    fun setHeadSymbolic(target: String) {
        link("HEAD", target)
    }

    /** Makes `HEAD` a direct ref to [id] (a detached HEAD). */
    fun setHeadDetached(id: ObjectId) {
        writeDirect("HEAD", id)
    }

    /**
     * Implements Git's basic ref-name rules. `HEAD` is deliberately rejected
     * because it is a pseudo-ref; the explicit methods above still operate on it.
     */
    fun isValidRefName(name: String): Boolean {
        if (name.isEmpty()) return false
        // Normal refs live below refs/. HEAD is a pseudo-ref handled explicitly.
        if ('/' !in name) return false
        if (name == "HEAD" || name == "@") return false
        if (name.startsWith("/") || name.endsWith("/")) return false
        if (name.startsWith(".") || name.endsWith(".")) return false
        if ("//" in name || ".." in name || "@{" in name) return false
        for (character in name) {
            val code = character.code
            if (code <= 0x20 || code == 0x7F) return false
            if (character in "~^:?*[\\") return false
        }
        for (component in name.split('/')) {
            if (component.isEmpty()) return false
            if (component.startsWith(".")) return false
            if (component.endsWith(".")) return false
            if (component.endsWith(".lock")) return false
        }
        return true
    }

    private fun isStorageRefName(name: String): Boolean =
        name == "HEAD" || (name.startsWith("refs/") && isValidRefName(name))

    private fun collectLooseRefs(
        prefix: String,
        directory: String,
        result: MutableMap<String, Ref>
    ) {
        if (!gitDir.isDirectory(directory)) return
        for (info in gitDir.list(directory)) {
            val child = if (directory.isEmpty()) info.name else "$directory/${info.name}"
            if (info.isDirectory) {
                if (child.startsWith(prefix) || prefix.startsWith("$child/")) {
                    collectLooseRefs(prefix, child, result)
                }
            } else if (child.startsWith(prefix) && isValidRefName(child)) {
                parseLooseRef(child)?.let { result[child] = it }
            }
        }
    }

    private fun parseLooseRef(name: String): Ref? {
        val bytes = try {
            gitDir.read(name)
        } catch (_: NoSuchFileException) {
            // Only a missing file means "absent". Permission errors, I/O faults
            // and invalid content must not be silently treated as a packed ref.
            return null
        }
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (exception: Exception) {
            throw IllegalStateException("ref $name contains invalid UTF-8", exception)
        }
        val firstLine = text.lineSequence().firstOrNull()?.trim() ?: return null
        if (firstLine.isEmpty()) return null
        if (firstLine.startsWith("ref:")) {
            val target = firstLine.substring("ref:".length).trim()
            if (target.isEmpty() || !isValidRefName(target)) {
                throw IllegalStateException("ref $name points to an invalid symbolic target: $firstLine")
            }
            return SymbolicRef(name, target)
        }
        return ObjectId.fromHexOrNull(firstLine)?.let { DirectRef(name, it) }
            ?: throw IllegalStateException("ref $name contains invalid data: $firstLine")
    }

    /** Reads [name] from disk, preferring a loose ref over a packed entry. */
    private fun readCurrent(name: String): Ref? {
        if (gitDir.isFile(name)) {
            val loose = parseLooseRef(name)
            if (loose != null) return loose
        }
        return readPackedRefs().lastOrNull { it.name == name }
    }

    private fun readPackedRefs(): List<DirectRef> {
        if (!gitDir.isFile(PACKED_REFS)) return emptyList()
        val text = gitDir.read(PACKED_REFS).decodeToString(throwOnInvalidSequence = true)
        val result = ArrayList<DirectRef>()
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("^")) {
                val peeled = ObjectId.fromHexOrNull(line.substring(1).trim())
                    ?: throw IllegalStateException("invalid peeled id in packed-refs: $line")
                val previous = result.lastOrNull()
                    ?: throw IllegalStateException("peeled id without a preceding ref in packed-refs")
                if (previous.peeledObjectId != null) {
                    throw IllegalStateException("duplicate peeled id for ${previous.name}")
                }
                result[result.lastIndex] = previous.copy(peeledObjectId = peeled)
            } else {
                val space = line.indexOf(' ')
                if (space <= 0) throw IllegalStateException("invalid line in packed-refs: $line")
                val id = ObjectId.fromHexOrNull(line.substring(0, space))
                    ?: throw IllegalStateException("invalid object id in packed-refs: $line")
                val name = line.substring(space + 1).trim()
                if (!isValidRefName(name)) {
                    throw IllegalStateException("invalid ref name in packed-refs: $name")
                }
                result.add(DirectRef(name, id))
            }
        }
        return result
    }

    /**
     * Removes [name] and its peeled line from `packed-refs`, preserving every
     * other line and comment.
     *
     * The caller must already hold `packed-refs.lock`. The content is written to
     * that same lock path rather than creating a second lock. When the rewritten
     * file is published, the lock is consumed by the atomic move; when the file
     * becomes empty, both `packed-refs` and the owned lock are removed. Returns
     * true when the lock was consumed and the caller must not clean it up again.
     */
    private fun rewritePackedRefsLocked(name: String): Boolean {
        val text = try {
            gitDir.read(PACKED_REFS)
        } catch (_: NoSuchFileException) {
            return false
        }.decodeToString(throwOnInvalidSequence = true)
        val (filtered, removed) = removePackedLines(text, name)
        if (!removed) return false
        if (filtered.isEmpty()) {
            if (gitDir.isFile(PACKED_REFS)) gitDir.delete(PACKED_REFS)
            // Consume the lock as part of the operation. Deleting it here also
            // avoids leaving a stale lock when packed-refs is now absent.
            if (gitDir.isFile(PACKED_REFS_LOCK)) gitDir.delete(PACKED_REFS_LOCK)
            return true
        }
        gitDir.write(PACKED_REFS_LOCK, filtered.encodeToByteArray())
        gitDir.move(PACKED_REFS_LOCK, PACKED_REFS)
        return true
    }

    private fun removePackedLines(text: String, name: String): Pair<String, Boolean> {
        val kept = ArrayList<String>()
        var removed = false
        var skipPeeled = false
        for (line in text.split('\n')) {
            if (skipPeeled) {
                if (line.trim().startsWith("^")) {
                    skipPeeled = false
                    continue
                }
                skipPeeled = false
            }
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("^")) {
                val space = trimmed.indexOf(' ')
                if (space > 0 && trimmed.substring(space + 1).trim() == name) {
                    removed = true
                    skipPeeled = true
                    continue
                }
            }
            kept.add(line)
        }
        return kept.joinToString("\n") to removed
    }

    private fun publish(
        name: String,
        content: String,
        expectedOld: ObjectId?,
        allowSymbolicOverwrite: Boolean
    ) {
        val lock = "$name.lock"
        // Take the lock before reading the old value, and re-read after taking it.
        acquireLock(lock, content.encodeToByteArray())
        var moved = false
        try {
            val existing = readCurrent(name)
            if (!allowSymbolicOverwrite && existing is SymbolicRef) {
                throw RefUpdateException(
                    "cannot update symbolic ref $name directly (target ${existing.target})"
                )
            }
            checkExpectedOld(name, existing, expectedOld)
            gitDir.move(lock, name)
            moved = true
        } finally {
            if (!moved) removeOwnLock(lock)
        }
    }

    private fun checkExpectedOld(name: String, existing: Ref?, expectedOld: ObjectId?) {
        if (expectedOld == null) return
        val current = (existing as? DirectRef)?.objectId
        if (expectedOld == ObjectId.ZERO) {
            if (current != null) {
                throw RefUpdateException(
                    "ref $name already exists at ${current.name()}, expected it to be absent"
                )
            }
        } else if (current != expectedOld) {
            throw RefUpdateException(
                "ref $name is at ${current?.name() ?: "missing"}, expected ${expectedOld.name()}"
            )
        }
    }

    private fun acquireLock(lock: String, data: ByteArray = ByteArray(0)) {
        if (!gitDir.createNew(lock, data)) {
            throw RefUpdateException("lock file already exists: $lock")
        }
    }

    /** Removes a lock only when this caller successfully created it. */
    private fun removeOwnLock(lock: String) {
        try {
            if (gitDir.isFile(lock)) gitDir.delete(lock)
        } catch (_: Exception) {
            // Best effort cleanup; the original update error is more useful.
        }
    }

    companion object {
        /** Maximum number of symbolic refs followed by [resolve]. */
        const val MAX_SYMBOLIC_DEPTH: Int = 10

        private const val PACKED_REFS: String = "packed-refs"
        private const val PACKED_REFS_LOCK: String = "packed-refs.lock"
    }
}
