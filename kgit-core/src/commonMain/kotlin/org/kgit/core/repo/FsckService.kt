package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.index.CorruptIndexException
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.worktree.TreeBuilder

/** Options for [FsckService]. */
data class FsckOptions(
    val showRoot: Boolean = false,
    val showTags: Boolean = false,
    val showUnreachable: Boolean = false,
    val showDangling: Boolean = true,
    val includeReflogs: Boolean = true,
    val lostFound: Boolean = false,
    val objectArguments: List<ObjectId> = emptyList()
)

/**
 * Result of a repository check.
 *
 * [exitCode] follows Git's fsck bit mask: 1 = object error, 2 = missing /
 * unreachable reference, 8 = ref/index consistency error. A corrupt index is
 * reported through [fatal] and maps to exit 128 in the CLI.
 */
data class FsckResult(
    val exitCode: Int,
    val stdout: List<String>,
    val stderr: List<String>,
    val fatal: String? = null
)

/**
 * Validates object contents and reachability. The implementation covers the
 * common `fsck` checks (loose/packed object integrity, commit/tree/tag links,
 * refs, reflogs, index entries, dangling and unreachable objects). It does not
 * reproduce Git's optional strict warnings or cache-tree verification.
 */
class FsckService(private val repository: Repository) {
    private data class Reference(
        val id: ObjectId,
        val expected: ObjectType?
    )

    private data class Info(
        val type: ObjectType,
        val references: List<Reference>
    )

    private val stdout = ArrayList<String>()
    private val stderr = ArrayList<String>()
    private val infos = LinkedHashMap<ObjectId, Info>()
    private val corrupt = HashSet<ObjectId>()
    private var errors = 0

    fun check(options: FsckOptions): FsckResult {
        stdout.clear()
        stderr.clear()
        infos.clear()
        corrupt.clear()
        errors = 0
        val objects = repository.objectDatabase
        // Git reports a damaged pack as a fatal error (exit 128) instead of
        // silently skipping the objects it cannot read or downgrading it to an
        // ordinary fsck object error (exit 1). Validate every discovered pack
        // before walking objects so corruption cannot be missed.
        objects.packRegistry.strictPacks()
        val allIds = objects.allObjectIds()
        for (id in allIds) {
            try {
                val raw = objects.readRawStrict(id)
                infos[id] = when (raw.type) {
                    ObjectType.COMMIT -> {
                        val commit = try {
                            Commit.parse(raw.data)
                        } catch (failure: Throwable) {
                            objectError(id, raw.type, failure)
                            null
                        }
                        if (commit == null) {
                            Info(raw.type, emptyList())
                        } else {
                            Info(
                                raw.type,
                                listOf(Reference(commit.tree, ObjectType.TREE)) +
                                    commit.parents.map { Reference(it, ObjectType.COMMIT) }
                            )
                        }
                    }
                    ObjectType.TREE -> {
                        val tree = try {
                            Tree.parse(raw.data)
                        } catch (failure: Throwable) {
                            objectError(id, raw.type, failure)
                            Tree(emptyList())
                        }
                        if (!tree.parsedEntriesAreSorted) {
                            objectError(
                                id,
                                raw.type,
                                IllegalArgumentException("treeNotSorted: not properly sorted")
                            )
                        }
                        if (tree.parsedHasZeroPaddedFileMode) {
                            objectError(
                                id,
                                raw.type,
                                IllegalArgumentException(
                                    "zeroPaddedFilemode: contains zero-padded file modes"
                                )
                            )
                        }
                        Info(
                            raw.type,
                            tree.entries.mapNotNull { entry ->
                                when {
                                    entry.mode.isGitlink -> null
                                    entry.mode.isTree -> Reference(entry.id, ObjectType.TREE)
                                    else -> Reference(entry.id, ObjectType.BLOB)
                                }
                            }
                        )
                    }
                    ObjectType.TAG -> {
                        val tag = try {
                            Tag.parse(raw.data)
                        } catch (failure: Throwable) {
                            objectError(id, raw.type, failure)
                            null
                        }
                        if (tag == null) {
                            Info(raw.type, emptyList())
                        } else {
                            Info(raw.type, listOf(Reference(tag.objectId, tag.objectType)))
                        }
                    }
                    ObjectType.BLOB -> Info(raw.type, emptyList())
                }
            } catch (failure: CorruptObjectException) {
                corruptObject(id, failure.message ?: "object corrupt")
            } catch (failure: CorruptPackException) {
                // A damaged pack is fatal in Git, not a per-object fsck error.
                throw failure
            } catch (_: NoSuchObjectException) {
                // allObjectIds() and readRawStrict() disagree; treat as corrupt.
                corruptObject(id, "object disappeared while checking")
            }
        }

        val roots = ArrayList<Pair<ObjectId, ObjectType?>>()
        val used = HashSet<ObjectId>()
        for (info in infos.values) {
            for (reference in info.references) used.add(reference.id)
        }

        if (options.objectArguments.isNotEmpty()) {
            roots.addAll(options.objectArguments.map { it to null })
        } else {
            collectRefs(roots)
            if (options.includeReflogs) collectReflogs(roots)
            collectIndex(roots)
        }

        val reachable = HashSet<ObjectId>()
        val pending = ArrayDeque<Triple<ObjectId, ObjectType?, Pair<ObjectType, ObjectId>?>>()
        for ((id, expected) in roots) {
            if (id == ObjectId.ZERO) continue
            pending.add(Triple(id, expected, null))
        }
        val missing = HashSet<ObjectId>()
        while (pending.isNotEmpty()) {
            val (id, expected, parent) = pending.removeFirst()
            if (id == TreeBuilder.EMPTY_TREE_ID) {
                reachable.add(id)
                continue
            }
            if (!reachable.add(id)) continue
            val info = infos[id]
            if (info == null) {
                if (id in corrupt) {
                    // The object was enumerated but unreadable; the corrupt
                    // error was already reported.
                    if (expected != null && missing.add(id)) {
                        stdout.add("missing ${expected.label} ${id.name()}")
                        errors = errors or 2
                    }
                } else {
                    if (parent != null) {
                        val toType = (expected ?: ObjectType.BLOB).label
                        stdout.add(
                            "broken link from ${parent.first.label.padStart(7)} " +
                                "${parent.second.name()}\n" +
                                "              to ${toType.padStart(7)} ${id.name()}"
                        )
                    }
                    if (missing.add(id)) {
                        stdout.add(
                            "missing ${(expected ?: ObjectType.BLOB).label} ${id.name()}"
                        )
                    }
                    errors = errors or 2
                }
                continue
            }
            for (reference in info.references) {
                if (reference.id == ObjectId.ZERO) continue
                pending.add(Triple(reference.id, reference.expected, info.type to id))
            }
        }

        for ((id, info) in infos.entries.sortedBy { it.key.name() }) {
            if (options.showRoot && info.type == ObjectType.COMMIT) {
                val commit = runCatching { Commit.parse(repository.objectDatabase.readRaw(id).data) }
                    .getOrNull()
                if (commit != null && commit.parents.isEmpty()) stdout.add("root ${id.name()}")
            }
            if (options.showTags && info.type == ObjectType.TAG) {
                val tag = runCatching { Tag.parse(repository.objectDatabase.readRaw(id).data) }
                    .getOrNull()
                if (tag != null) {
                    stdout.add(
                        "tagged ${tag.objectType.label} ${tag.objectId.name()} " +
                            "(${tag.tagName}) in ${id.name()}"
                    )
                }
            }
        }

        val unreachable = infos.keys.filter { it !in reachable }.sortedBy { it.name() }
        if (options.showUnreachable) {
            for (id in unreachable) {
                stdout.add("unreachable ${infos.getValue(id).type.label} ${id.name()}")
            }
        } else if (options.showDangling) {
            for (id in unreachable) {
                if (id in used) continue
                stdout.add("dangling ${infos.getValue(id).type.label} ${id.name()}")
                if (options.lostFound) writeLostFound(id)
            }
        }

        return FsckResult(errors, stdout, stderr)
    }

    private fun collectRefs(roots: MutableList<Pair<ObjectId, ObjectType?>>) {
        val database = repository.refDatabase
        val refs = database.list("refs/") + listOfNotNull(database.get("HEAD"))
        for (ref in refs) {
            val id = try {
                database.resolve(ref.name)
            } catch (_: IllegalStateException) {
                null
            }
            if (id == null) {
                // An unborn HEAD is normal, but a symbolic ref below refs/
                // that cannot resolve to an object is reported like Git's
                // "invalid sha1 pointer 000...".
                if (ref.name != "HEAD" && ref.name.startsWith("refs/")) {
                    stderr.add(
                        "error: ${ref.name}: invalid sha1 pointer ${ObjectId.ZERO.name()}"
                    )
                    errors = errors or 2
                }
                continue
            }
            if (!repository.objectDatabase.has(id)) {
                stderr.add("error: ${ref.name}: invalid sha1 pointer ${id.name()}")
                errors = errors or 2
                continue
            }
            val type = infos[id]?.type
            if (ref.name.startsWith("refs/heads/") && type != null &&
                type != ObjectType.COMMIT
            ) {
                stderr.add("error: ${ref.name}: not a commit")
                errors = errors or 8
            }
            roots.add(id to null)
        }
    }

    private fun collectReflogs(roots: MutableList<Pair<ObjectId, ObjectType?>>) {
        val logs = ArrayList<String>()
        collectFiles("logs", logs)
        for (path in logs.sorted()) {
            if (path.endsWith(".lock")) continue
            val ref = when {
                path == "logs/HEAD" -> "HEAD"
                path.startsWith("logs/") -> path.removePrefix("logs/")
                else -> continue
            }
            val text = try {
                repository.gitDir.read(path).decodeToString()
            } catch (_: Throwable) {
                continue
            }
            for (line in text.lineSequence()) {
                val parts = line.split(' ')
                if (parts.size < 2) continue
                val oldId = ObjectId.fromHexOrNull(parts[0])
                val newId = ObjectId.fromHexOrNull(parts[1])
                for (id in listOfNotNull(oldId, newId)) {
                    if (id == ObjectId.ZERO) continue
                    if (!repository.objectDatabase.has(id)) {
                        stderr.add("error: $ref: invalid reflog entry ${id.name()}")
                        errors = errors or 2
                    } else {
                        roots.add(id to null)
                    }
                }
            }
        }
    }

    private fun collectFiles(directory: String, result: MutableList<String>) {
        val entries = try {
            repository.gitDir.list(directory)
        } catch (_: Throwable) {
            return
        }
        for (entry in entries) {
            val path = "$directory/${entry.name}"
            if (entry.isDirectory) {
                collectFiles(path, result)
            } else {
                result.add(path)
            }
        }
    }

    private fun collectIndex(roots: MutableList<Pair<ObjectId, ObjectType?>>) {
        if (!repository.gitDir.isFile("index")) return
        val index = try {
            repository.indexFile.read()
        } catch (failure: CorruptIndexException) {
            val size = runCatching { repository.gitDir.size("index") }.getOrDefault(0L)
            val message = if (size < 32L) {
                "index file smaller than expected"
            } else {
                failure.message ?: "index file is corrupt"
            }
            throw IndexCorruptException(message)
        }
        for (entry in index.entries) {
            if (entry.mode.isGitlink) continue
            roots.add(entry.objectId to ObjectType.BLOB)
        }
    }

    private fun corruptObject(id: ObjectId, message: String) {
        corrupt.add(id)
        errors = errors or 1
        stderr.add("error: ${id.name()}: object corrupt or missing: $message")
    }

    private fun objectError(id: ObjectId, type: ObjectType, failure: Throwable) {
        errors = errors or 1
        stderr.add(
            "error in ${type.label} ${id.name()}: " +
                (failure.message ?: failure::class.simpleName ?: "invalid object")
        )
    }

    private fun writeLostFound(id: ObjectId) {
        val info = infos[id] ?: return
        val raw = runCatching { repository.objectDatabase.readRaw(id) }.getOrNull() ?: return
        val directory = if (info.type == ObjectType.COMMIT) "commit" else "other"
        val path = "lost-found/$directory/${id.name()}"
        val data = if (info.type == ObjectType.BLOB) raw.data else (id.name() + "\n").encodeToByteArray()
        runCatching { repository.gitDir.write(path, data) }
    }
}

/** Internal signal for a corrupt index; the CLI maps it to a fatal exit. */
class IndexCorruptException(message: String) : RuntimeException(message)
