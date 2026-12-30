package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.RefExpectedValueException
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.fs.FileStore
import org.kgit.core.objects.PersonIdent

/** One requested change in a [RefDatabase.beginTransaction]. */
sealed class RefChange {
    /** The full ref name (`HEAD`, `refs/heads/main`, ...). */
    abstract val name: String

    /** Publishes [newId] as a direct object id. */
    data class Direct(
        override val name: String,
        val newId: ObjectId,
        val expectedOld: ObjectId? = null
    ) : RefChange()

    /** Publishes `ref: <target>` (used for symbolic `HEAD` changes). */
    data class Symbolic(
        override val name: String,
        val target: String,
        val expectedCurrent: Ref? = null
    ) : RefChange()

    /**
     * Deletes [name], removing both its loose file and any packed entry. The
     * lock is held and [expectedOld] is checked before anything is published.
     */
    data class Delete(
        override val name: String,
        val expectedOld: ObjectId? = null
    ) : RefChange()

    /**
     * Locks [name] and verifies [expected] without publishing anything. The lock
     * is held until the transaction is published or aborted, so a checkout can
     * protect the branch it is about to check out.
     */
    data class Expect(
        override val name: String,
        val expected: Ref?
    ) : RefChange()
}

/** One reflog line staged before a ref transaction may mutate the worktree. */
data class ReflogEntry(
    val refName: String,
    val oldId: ObjectId,
    val newId: ObjectId,
    val ident: PersonIdent,
    val message: String
)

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
 *
 * Other all-uppercase one-level refs such as `ORIG_HEAD`, `MERGE_HEAD` and
 * `FETCH_HEAD` are pseudo-refs too. They may be read, written and deleted
 * directly. Symbolic refs below `refs/` may point at these root/pseudo-refs,
 * matching Git's `refs/heads/alias -> HEAD` support. `HEAD` is only deletable
 * while it is symbolic, which keeps `symbolic-ref -d HEAD` working; deleting a
 * detached `HEAD` is rejected.
 */
class RefDatabase(
    private val gitDir: FileStore,
    /** Configuration used to decide whether ref transactions write reflogs. */
    private val config: GitConfig? = null
) {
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
     * Returns `null` when the ref or one of its symbolic targets is missing, or
     * when following the chain reaches Git's [MAX_SYMBOLIC_DEPTH] limit (Git
     * treats such a ref as dangling rather than raising an error).
     *
     * @throws IllegalStateException when a symbolic ref cycle is detected.
     */
    fun resolve(name: String): ObjectId? {
        var current = name
        val visited = HashSet<String>()
        var depth = 0
        while (depth < MAX_SYMBOLIC_DEPTH) {
            if (!visited.add(current)) {
                throw IllegalStateException("symbolic ref cycle detected at $current")
            }
            when (val ref = get(current)) {
                null -> return null
                is DirectRef -> return ref.objectId
                is SymbolicRef -> {
                    current = ref.target
                    depth++
                }
            }
        }
        return null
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
        if (name == "HEAD" || !isStorageRefName(name)) {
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
        if (!isStorageRefName(target)) {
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
     * Prepares and locks a set of ref changes so a caller can update the index
     * and working tree first and publish the refs only after those updates
     * succeed.
     *
     * All locks are taken and every expected value is verified before this
     * method returns, before the caller can touch the worktree. Reflog locks are
     * opened at the same time and their bytes are staged with
     * [ReflogWriter.ReflogTransaction.prepare], so a disk-full failure cannot
     * advance a ref without its reflog.
     *
     * @param checkHead lock `HEAD` even when [changes] does not modify it.
     * @param expectedHead exact `HEAD` content to require when [checkHead].
     * @param checkHeadId additionally require `HEAD` to resolve to this id
     * (`null` means unborn).
     */
    fun beginTransaction(
        changes: List<RefChange>,
        reflogEntries: List<ReflogEntry> = emptyList(),
        checkHead: Boolean = false,
        expectedHead: Ref? = null,
        expectedHeadId: ObjectId? = null,
        checkHeadId: Boolean = false
    ): RefTransaction {
        val duplicate = changes.groupBy { it.name }.entries.firstOrNull { it.value.size > 1 }
        if (duplicate != null) {
            throw RefUpdateException("duplicate ref change: ${duplicate.key}")
        }

        val lockNames = LinkedHashSet<String>()
        if (checkHead || changes.any { it.name == "HEAD" }) lockNames.add("HEAD")
        changes.map { it.name }
            .filter { it != "HEAD" }
            .sorted()
            .forEach { lockNames.add(it) }

        val hasDeletes = changes.any { it is RefChange.Delete }
        val acquiredLocks = ArrayList<String>()
        val reflogs = ArrayList<Pair<String, ReflogWriter.ReflogTransaction>>()
        try {
            for (name in lockNames) {
                if (!isStorageRefName(name)) {
                    throw RefUpdateException("invalid ref name: $name")
                }
                val lock = "$name.lock"
                acquireLock(lock)
                acquiredLocks.add(lock)
            }
            if (hasDeletes) {
                // Deletions rewrite packed-refs as part of the same transaction.
                // Take its lock after every ref lock, before reading ref state.
                acquireLock(PACKED_REFS_LOCK)
                acquiredLocks.add(PACKED_REFS_LOCK)
            }

            if (checkHead) {
                val current = readCurrent("HEAD")
                if (!sameRefValue(current, expectedHead)) {
                    throw RefExpectedValueException(
                        "HEAD changed while preparing the ref transaction " +
                            "(expected ${describeRef(expectedHead)}, found ${describeRef(current)})"
                    )
                }
                if (checkHeadId) {
                    val currentId = resolve("HEAD")
                    if (currentId != expectedHeadId) {
                        throw RefExpectedValueException(
                            "HEAD changed while preparing the ref transaction " +
                                "(expected ${expectedHeadId?.name() ?: "unborn"}, " +
                                "found ${currentId?.name() ?: "unborn"})"
                        )
                    }
                }
            }

            val entries = ArrayList<LockedChange>()
            for (change in changes) {
                val current = readCurrent(change.name)
                val content = when (change) {
                    is RefChange.Direct -> {
                        if (change.name != "HEAD" && !isStorageRefName(change.name)) {
                            throw RefUpdateException("invalid ref name: ${change.name}")
                        }
                        checkExpectedOld(change.name, current, change.expectedOld)
                        (change.newId.name() + "\n").encodeToByteArray()
                    }
                    is RefChange.Symbolic -> {
                        if (!isStorageRefName(change.name)) {
                            throw RefUpdateException("invalid ref name: ${change.name}")
                        }
                        if (!isStorageRefName(change.target)) {
                            throw RefUpdateException(
                                "invalid symbolic ref target: ${change.target}"
                            )
                        }
                        if (change.name == change.target) {
                            throw RefUpdateException(
                                "symbolic ref ${change.name} cannot point to itself"
                            )
                        }
                        if (change.expectedCurrent != null &&
                            !sameRefValue(current, change.expectedCurrent)
                        ) {
                            throw RefExpectedValueException(
                                "ref ${change.name} changed while preparing the ref " +
                                    "transaction (expected ${describeRef(change.expectedCurrent)}, " +
                                    "found ${describeRef(current)})"
                            )
                        }
                        ("ref: ${change.target}\n").encodeToByteArray()
                    }
                    is RefChange.Delete -> {
                        if (change.name == "HEAD") {
                            if (current !is SymbolicRef) {
                                throw RefUpdateException("cannot delete HEAD")
                            }
                        } else if (!isStorageRefName(change.name)) {
                            throw RefUpdateException("invalid ref name: ${change.name}")
                        }
                        checkExpectedOld(change.name, current, change.expectedOld)
                        null
                    }
                    is RefChange.Expect -> {
                        if (!isStorageRefName(change.name)) {
                            throw RefUpdateException("invalid ref name: ${change.name}")
                        }
                        if (!sameRefValue(current, change.expected)) {
                            throw RefExpectedValueException(
                                "ref ${change.name} changed while preparing the ref " +
                                    "transaction (expected ${describeRef(change.expected)}, " +
                                    "found ${describeRef(current)})"
                            )
                        }
                        null
                    }
                }
                entries.add(
                    LockedChange(
                        change = change,
                        lockPath = "${change.name}.lock",
                        previous = current,
                        content = content
                    )
                )
            }

            // Stage every lock's content before the caller mutates the worktree.
            for (entry in entries) {
                val content = entry.content ?: continue
                gitDir.write(entry.lockPath, content)
            }

            val grouped = reflogEntries.groupBy { it.refName }
            val reflogOrder = grouped.keys.sortedWith(
                compareBy<String> { if (it == "HEAD") "" else it }
            )
            for (name in reflogOrder) {
                if (name != "HEAD" && !name.startsWith("refs/")) {
                    throw RefUpdateException("invalid reflog ref name: $name")
                }
                val transaction = ReflogWriter(gitDir, config).open(name)
                reflogs.add(name to transaction)
                for (entry in grouped.getValue(name)) {
                    transaction.append(
                        entry.oldId,
                        entry.newId,
                        entry.ident,
                        entry.message
                    )
                }
                transaction.prepare()
            }

            val cleanupLocks = LinkedHashSet(acquiredLocks)
            return RefTransaction(entries, cleanupLocks, reflogs)
        } catch (failure: Throwable) {
            for ((_, transaction) in reflogs.asReversed()) {
                try {
                    transaction.abort()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
            for (lock in acquiredLocks.asReversed()) removeOwnLock(lock)
            throw failure
        }
    }

    /**
     * Deletes [name], removing both a loose file and any packed entry.
     *
     * A missing ref is a no-op unless [expectedOld] requires an existing value.
     */
    fun delete(name: String, expectedOld: ObjectId? = null) {
        deleteInternal(name, expectedOld, allowHead = false)
    }

    /**
     * Deletes [names] as one lock set.
     *
     * Every ref lock and `packed-refs.lock` is acquired before the first ref is
     * removed, so a concurrent update aborts the whole batch instead of leaving
     * only some of the requested refs deleted. The packed entries are rewritten
     * once, before loose refs are unlinked; a failure at that point leaves each
     * ref readable through its loose file rather than resurrecting a deleted
     * one.
     */
    fun deleteAll(names: List<String>) {
        val distinct = names.distinct().sorted()
        if (distinct.isEmpty()) return
        for (name in distinct) {
            if (!isStorageRefName(name)) {
                throw RefUpdateException("invalid ref name: $name")
            }
        }

        val locks = ArrayList<String>()
        var packedTemp: String? = null
        var packedLockOwned = false
        try {
            for (name in distinct) {
                if (name == "HEAD") {
                    throw RefUpdateException("cannot delete HEAD")
                }
                val lock = "$name.lock"
                acquireLock(lock)
                locks.add(lock)
            }
            // Keep this lock until every loose ref is gone. `pack-refs` takes
            // the same lock, so it cannot snapshot the refs we are deleting and
            // resurrect them in a new packed-refs file.
            acquireLock(PACKED_REFS_LOCK)
            packedLockOwned = true

            val packedText = try {
                gitDir.read(PACKED_REFS)
            } catch (_: NoSuchFileException) {
                null
            }?.decodeToString(throwOnInvalidSequence = true)

            if (packedText != null) {
                val (filtered, removed) = removePackedLines(packedText, distinct.toSet())
                if (removed) {
                    if (filtered.isEmpty()) {
                        if (gitDir.isFile(PACKED_REFS)) gitDir.delete(PACKED_REFS)
                    } else {
                        // Publish through a private file so packed-refs.lock
                        // stays held while the loose refs are removed. Never
                        // reuse a temp name owned by another writer.
                        val bytes = filtered.encodeToByteArray()
                        var candidateIndex = 0
                        while (packedTemp == null && candidateIndex < 16) {
                            val candidate = "$PACKED_REFS.kgit-delete-$candidateIndex"
                            if (gitDir.createNew(candidate, bytes)) {
                                packedTemp = candidate
                            }
                            candidateIndex++
                        }
                        val temp = packedTemp
                            ?: throw RefUpdateException(
                                "unable to create a packed-refs staging file"
                            )
                        gitDir.move(temp, PACKED_REFS)
                        packedTemp = null
                    }
                }
            }

            // Packed entries are gone and the pack lock is still held. Removing
            // the loose files is best effort; a race cannot make a deleted ref
            // reappear through an unrelated packed entry.
            for (name in distinct) {
                if (gitDir.isFile(name)) {
                    try {
                        gitDir.delete(name)
                    } catch (_: NoSuchFileException) {
                        // Another writer removed it between the check and delete.
                    }
                }
                deleteReflog(name)
            }
        } finally {
            val temp = packedTemp
            if (temp != null && gitDir.isFile(temp)) {
                try {
                    gitDir.delete(temp)
                } catch (_: NoSuchFileException) {
                    // Best effort cleanup.
                }
            }
            if (packedLockOwned) removeOwnLock(PACKED_REFS_LOCK)
            for (lock in locks.asReversed()) removeOwnLock(lock)
        }
    }

    private fun deleteInternal(
        name: String,
        expectedOld: ObjectId?,
        allowHead: Boolean
    ) {
        if (!allowHead && name == "HEAD") {
            // `update-ref -d --no-deref HEAD` must not remove a detached HEAD,
            // but `symbolic-ref -d HEAD` is a supported Git operation, so a
            // symbolic HEAD remains deletable through this API.
            if (readCurrent(name) !is SymbolicRef) {
                throw RefUpdateException("cannot delete HEAD")
            }
        }
        if (!isStorageRefName(name)) {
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
                deleteReflog(name)
                return
            }
            checkExpectedOld(name, existing, expectedOld)

            // Remove the packed entry first so a failed rewrite leaves the loose
            // ref (and therefore the ref itself) intact. A successful rewrite
            // consumes packed-refs.lock; do not delete that path again in finally.
            packedLockConsumed = rewritePackedRefsLocked(name)
            if (gitDir.isFile(name)) {
                gitDir.delete(name)
            }
            deleteReflog(name)
        } finally {
            if (packedLockOwned && !packedLockConsumed) removeOwnLock(PACKED_REFS_LOCK)
            removeOwnLock(lock)
        }
    }

    /**
     * Removes the reflog that belongs to [name], if it exists.
     *
     * Git deletes a ref's reflog together with the ref itself, regardless of
     * `core.logAllRefUpdates`. A missing reflog is not an error; stale logs for
     * already-deleted refs are removed as well.
     */
    private fun deleteReflog(name: String) {
        val path = when {
            name == "HEAD" -> "logs/HEAD"
            name.startsWith("refs/") -> "logs/$name"
            else -> return
        }
        try {
            if (gitDir.isFile(path)) gitDir.delete(path)
        } catch (_: NoSuchFileException) {
            // Another writer removed it between the check and the delete.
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
     * Validates a refspec source/destination pattern, allowing one `*`.
     *
     * Unlike [isValidRefName], one-level names such as `main` are accepted
     * because fetch refspecs expand them. The `*` is replaced with a probe
     * character before applying the ordinary ref syntax rules.
     */
    fun isValidRefSpecPattern(pattern: String): Boolean {
        if (pattern.isEmpty()) return false
        val firstStar = pattern.indexOf('*')
        if (firstStar >= 0 && pattern.indexOf('*', firstStar + 1) >= 0) return false
        val probe = pattern.replace('*', 'x')
        return hasValidRefSyntax(probe)
    }

    /**
     * Implements Git's basic ref-name rules for names below `refs/`. `HEAD` is
     * deliberately rejected because it is a pseudo-ref; the explicit methods above
     * still operate on it.
     */
    fun isValidRefName(name: String): Boolean {
        if (name.isEmpty()) return false
        // Normal refs live below refs/. HEAD is a pseudo-ref handled explicitly.
        if ('/' !in name) return false
        if (name == "HEAD" || name == "@") return false
        return hasValidRefSyntax(name)
    }

    private fun hasValidRefSyntax(name: String): Boolean {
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
            // Git only rejects a trailing dot at the end of the whole ref
            // name, so intermediate components like `refs/heads/x./y` pass.
            if (component.endsWith(".lock")) return false
        }
        return true
    }

    /**
     * Pseudo-refs stored directly under the Git directory use uppercase names
     * (`ORIG_HEAD`, `MERGE_HEAD`, `FETCH_HEAD`, ...). Lowercase one-level names
     * are not treated as refs so ordinary Git-dir files such as `config` and
     * `index` can never be mistaken for them.
     */
    private fun isValidOneLevelRefName(name: String): Boolean {
        if (name.isEmpty() || name == "HEAD" || name == "@") return false
        if ('/' in name) return false
        if (name.any { it in 'a'..'z' }) return false
        return hasValidRefSyntax(name)
    }

    private fun isStorageRefName(name: String): Boolean =
        name == "HEAD" ||
            (name.startsWith("refs/") && isValidRefName(name)) ||
            (!name.contains('/') && isValidOneLevelRefName(name))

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
            if (target.isEmpty() || !isStorageRefName(target)) {
                throw IllegalStateException("ref $name points to an invalid symbolic target: $firstLine")
            }
            return SymbolicRef(name, target)
        }
        ObjectId.fromHexOrNull(firstLine)?.let { return DirectRef(name, it) }
        if (name == FETCH_HEAD) {
            // FETCH_HEAD stores one fetched head per line as
            // `<oid>\t\t<description>`; only the first object id matters here.
            val token = firstLine.substringBefore('\t').substringBefore(' ').trim()
            ObjectId.fromHexOrNull(token)?.let { return DirectRef(name, it) }
        }
        throw IllegalStateException("ref $name contains invalid data: $firstLine")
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
    private fun rewritePackedRefsLocked(name: String): Boolean =
        rewritePackedRefsLocked(setOf(name))

    private fun rewritePackedRefsLocked(names: Set<String>): Boolean {
        val text = try {
            gitDir.read(PACKED_REFS)
        } catch (_: NoSuchFileException) {
            return false
        }.decodeToString(throwOnInvalidSequence = true)
        val (filtered, removed) = removePackedLines(text, names)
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

    private fun removePackedLines(text: String, name: String): Pair<String, Boolean> =
        removePackedLines(text, setOf(name))

    private fun removePackedLines(
        text: String,
        names: Set<String>
    ): Pair<String, Boolean> {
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
                if (space > 0 && trimmed.substring(space + 1).trim() in names) {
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
        if (expectedOld == ObjectId.ZERO) {
            if (existing != null) {
                throw RefExpectedValueException(
                    "ref $name already exists as ${describeRef(existing)}, expected it to be absent"
                )
            }
            return
        }
        if (existing is SymbolicRef) {
            throw RefExpectedValueException(
                "ref $name is symbolic (${existing.target}) and cannot be compared " +
                    "with ${expectedOld.name()}"
            )
        }
        val current = (existing as? DirectRef)?.objectId
        if (current != expectedOld) {
            throw RefExpectedValueException(
                "ref $name is at ${current?.name() ?: "missing"}, expected ${expectedOld.name()}"
            )
        }
    }

    private fun sameRefValue(left: Ref?, right: Ref?): Boolean = when {
        left is DirectRef && right is DirectRef -> left.objectId == right.objectId
        left is SymbolicRef && right is SymbolicRef -> left.target == right.target
        else -> left == null && right == null
    }

    private fun describeRef(ref: Ref?): String = when (ref) {
        is DirectRef -> ref.objectId.name()
        is SymbolicRef -> "ref: ${ref.target}"
        null -> "missing"
    }

    internal class LockedChange(
        val change: RefChange,
        val lockPath: String,
        val previous: Ref?,
        val content: ByteArray?
    )

    /**
     * Holds ref and reflog locks acquired by [beginTransaction] until the caller
     * publishes or aborts the prepared update.
     */
    inner class RefTransaction internal constructor(
        private val entries: List<LockedChange>,
        /**
         * Locks this transaction actually created and has not consumed yet.
         * Every path is removed from this set before its file is deleted, so a
         * replacement lock created by another writer between two cleanup steps
         * is never removed by this transaction.
         */
        private val ownedLocks: MutableSet<String>,
        private val reflogs: List<Pair<String, ReflogWriter.ReflogTransaction>>
    ) {
        private var finished = false

        /**
         * Publishes every prepared ref change, then commits the staged reflogs.
         *
         * A ref that has already been moved is best-effort restored if a later
         * move fails. Reflog commit failures after all refs were published are
         * returned as warnings: the ref move is the point of no return.
         */
        fun publish(): List<String> {
            check(!finished) { "ref transaction is already finished" }
            val warnings = ArrayList<String>()
            val moves = entries
                .filter {
                    it.change is RefChange.Direct || it.change is RefChange.Symbolic
                }
                .sortedBy { if (it.change.name == "HEAD") 1 else 0 }
            val deletions = entries.filter { it.change is RefChange.Delete }
            val published = ArrayList<LockedChange>()
            try {
                for (entry in moves) {
                    gitDir.move(entry.lockPath, entry.change.name)
                    // A successful move consumed our lock. Do not delete this
                    // path again, even if another writer recreates it.
                    ownedLocks.remove(entry.lockPath)
                    published.add(entry)
                }
                if (deletions.isNotEmpty()) {
                    val names = deletions.map { it.change.name }.toSet()
                    if (rewritePackedRefsLocked(names)) {
                        ownedLocks.remove(PACKED_REFS_LOCK)
                    }
                    for (entry in deletions) {
                        val name = entry.change.name
                        published.add(entry)
                        if (gitDir.isFile(name)) gitDir.delete(name)
                        deleteReflog(name)
                    }
                }
            } catch (failure: Throwable) {
                // The failing move may have completed before throwing. Treat an
                // absent lock as published so it is included in recovery.
                for (entry in moves) {
                    if (entry !in published && !gitDir.isFile(entry.lockPath)) {
                        ownedLocks.remove(entry.lockPath)
                        published.add(entry)
                    }
                }
                val recoveryErrors = ArrayList<String>()
                for (entry in published.asReversed()) {
                    recoveryErrors.addAll(revertPublished(entry))
                }
                // Release every lock this transaction still owns exactly once.
                // This includes Expect locks, the HEAD guard and movable entries
                // that were never published.
                releaseOwnedLocks()
                abortReflogs()
                finished = true
                throw RefUpdateException(
                    buildString {
                        append("unable to publish ref update")
                        failure.message?.let { append(": ").append(it) }
                        if (recoveryErrors.isNotEmpty()) {
                            append("; ref rollback also failed: ")
                            append(recoveryErrors.joinToString("; "))
                        }
                    },
                    failure
                )
            }

            for ((name, transaction) in reflogs) {
                try {
                    transaction.commit()
                } catch (exception: Throwable) {
                    transaction.abort()
                    warnings.add(
                        "unable to update reflog for $name: " +
                            (exception.message
                                ?: exception::class.simpleName
                                ?: "unknown error")
                    )
                }
            }
            // Keep the HEAD lock through reflog publication so a ref reader
            // cannot observe a moved HEAD paired with an old reflog.
            releaseOwnedLocks()
            finished = true
            return warnings
        }

        /** Releases every lock without changing a ref or reflog. */
        fun abort() {
            if (finished) return
            finished = true
            releaseOwnedLocks()
            abortReflogs()
        }

        private fun revertPublished(entry: LockedChange): List<String> {
            val name = entry.change.name
            return try {
                if (entry.change is RefChange.Delete) {
                    // Deletion kept its ref lock until the transaction ends;
                    // release it so the restore helpers can reacquire it.
                    releaseOwnedLock(entry.lockPath)
                }
                val previous = entry.previous
                val current = readCurrent(name)
                when (previous) {
                    null -> {
                        if (current != null) {
                            val expected = (current as? DirectRef)?.objectId
                            deleteInternal(name, expected, allowHead = true)
                        }
                    }
                    is DirectRef -> {
                        val expected = (current as? DirectRef)?.objectId
                        writeDirect(name, previous.objectId, expected)
                    }
                    is SymbolicRef -> {
                        link(name, previous.target)
                    }
                }
                emptyList()
            } catch (exception: Throwable) {
                listOf(
                    "$name: " +
                        (exception.message ?: exception::class.simpleName ?: "unknown error")
                )
            }
        }

        private fun releaseOwnedLocks() {
            // Iterate over a snapshot and remove before deleting. If a delete
            // fails and a writer replaces the path later, no second attempt is
            // made by this transaction.
            for (lock in ownedLocks.toList()) {
                releaseOwnedLock(lock)
            }
        }

        private fun releaseOwnedLock(lock: String) {
            if (!ownedLocks.remove(lock)) return
            removeOwnLock(lock)
        }

        private fun abortReflogs() {
            for ((_, transaction) in reflogs) transaction.abort()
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
        /**
         * Git's `SYMREF_MAXDEPTH`: [resolve] reads at most this many refs, so
         * a chain of five symbolic refs is treated as dangling (only four
         * symbolic hops followed by a direct ref resolve).
         */
        const val MAX_SYMBOLIC_DEPTH: Int = 5

        private const val PACKED_REFS: String = "packed-refs"
        private const val PACKED_REFS_LOCK: String = "packed-refs.lock"
        private const val FETCH_HEAD: String = "FETCH_HEAD"
    }
}
