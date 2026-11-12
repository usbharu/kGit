package org.kgit.core.worktree

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.objects.TreeItem
import org.kgit.core.repo.DirectRef
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef

/** Values accepted by `status --untracked-files=<mode>`. */
enum class UntrackedFilesMode {
    NO,
    NORMAL,
    ALL;

    companion object {
        /** Parses `no`, `normal` or `all`, returning `null` for unknown values. */
        fun parse(value: String): UntrackedFilesMode? = when (value.lowercase()) {
            "no" -> NO
            "normal" -> NORMAL
            "all" -> ALL
            else -> null
        }
    }
}

/** Branch/detached information included in `status` headers. */
data class StatusBranch(
    val name: String?,
    val detached: Boolean,
    val headId: ObjectId?,
    val hasCommits: Boolean
) {
    /** Alias for [name]. */
    val branchName: String? get() = name
}

/**
 * One status line.
 *
 * [indexStatus] is the first porcelain column (HEAD tree vs index) and
 * [workTreeStatus] is the second (index vs working tree). A space means
 * unmodified in that column; untracked paths use `?` for both.
 */
data class StatusEntry(
    val path: String,
    val indexStatus: Char,
    val workTreeStatus: Char
) {
    val pathBytes: ByteArray get() = path.encodeToByteArray()

    /** Alias for [indexStatus]. */
    val indexCode: Char get() = indexStatus

    /** Alias for [workTreeStatus]. */
    val workTreeCode: Char get() = workTreeStatus

    /** Two-character porcelain status, for example `M ` or `??`. */
    val code: String get() = "$indexStatus$workTreeStatus"

    val isUntracked: Boolean
        get() = indexStatus == '?' && workTreeStatus == '?'

    val isUnmerged: Boolean
        get() = indexStatus == 'U' || workTreeStatus == 'U' ||
            (indexStatus == 'A' && workTreeStatus == 'A') ||
            (indexStatus == 'D' && workTreeStatus == 'D')
}

/** Complete status information for one repository state. */
data class Status(
    val branch: StatusBranch,
    /** Staged/unstaged/conflicted paths, sorted by path bytes. */
    val changed: List<StatusEntry>,
    /** Untracked paths, sorted by path bytes; directories end in `/`. */
    val untracked: List<StatusEntry>
) {
    /** All porcelain lines in Git's output order: changed first, then untracked. */
    val entries: List<StatusEntry> get() = changed + untracked

    /** Entries with a HEAD-tree vs index change. */
    val staged: List<StatusEntry>
        get() = changed.filter { !it.isUnmerged && it.indexStatus != ' ' }

    /** Entries with an index vs working-tree change. */
    val unstaged: List<StatusEntry>
        get() = changed.filter { !it.isUnmerged && it.workTreeStatus != ' ' }

    /** Conflicted entries (stages 1..3). */
    val unmerged: List<StatusEntry> get() = changed.filter { it.isUnmerged }

    /** Branch name, or `null` when HEAD is detached. */
    val branchName: String? get() = branch.name

    /** True when HEAD is a direct ref. */
    val detached: Boolean get() = branch.detached

    /** False before the first commit. */
    val hasCommits: Boolean get() = branch.hasCommits
}

/** Alias for callers that prefer the longer name. */
typealias StatusResult = Status

/**
 * Computes `git status` information without refreshing or writing the index.
 *
 * Staged state compares the HEAD tree with stage 0. Unstaged state compares
 * index entries with the working tree by hashing content (never by trusting
 * mtimes alone). Untracked directories are collapsed the way Git's default
 * `--untracked-files=normal` does, while paths below an index entry that was
 * replaced by a directory stay hidden in normal mode (as Git does).
 */
class StatusService(private val repository: Repository) {
    private val objects = repository.objectDatabase
    private val workTree = repository.workTree
        ?: throw IllegalStateException("this operation must be run in a work tree")
    private val ignoreCase: Boolean = repository.ignoreCase
    private val workingTree = WorkingTree(
        workTree,
        IgnoreRules(
            repository.gitDir,
            workTree,
            repository.config,
            repository.externalFileReader,
            repository.homeDirectory,
            ignoreCase = repository.ignoreCase
        ),
        ignoreCase = repository.ignoreCase
    )
    private val attributes = GitAttributes(
        workTree,
        repository.config,
        repository.isWindows
    )

    /** Computes status with Git's default untracked-files mode. */
    fun compute(): Status = compute(UntrackedFilesMode.NORMAL)

    /** Computes status using the requested untracked-files mode. */
    fun status(untrackedFiles: UntrackedFilesMode = UntrackedFilesMode.NORMAL): Status =
        compute(untrackedFiles)

    /** Computes status using the requested untracked-files mode. */
    fun compute(untrackedFiles: UntrackedFilesMode): Status {
        val index: DirCache = repository.indexFile.read()
        val fileModeTrusted: Boolean =
            repository.config.getBoolean("core", null, "filemode") ?: true
        val branch = branchInfo()
        val headItems = headTreeItems(branch.headId)
        val stageZero = LinkedHashMap<String, DirCacheEntry>()
        val conflictStages = LinkedHashMap<String, MutableList<DirCacheEntry>>()
        for (entry in index.entries) {
            if (entry.stage == 0) {
                stageZero[entry.path] = entry
            } else {
                conflictStages.getOrPut(entry.path) { ArrayList() }.add(entry)
            }
        }

        val combined = LinkedHashMap<String, Pair<Char, Char>>()

        // Unmerged entries replace normal staged/unstaged status for that path.
        for ((path, entries) in conflictStages) {
            combined[path] = conflictCodes(entries)
        }

        val staged = stagedStatus(headItems, stageZero, conflictStages.keys)
        val unstaged = unstagedStatus(stageZero, conflictStages.keys, fileModeTrusted)
        for ((path, code) in staged) {
            val existing = combined[path]
            combined[path] = code to (existing?.second ?: ' ')
        }
        for ((path, code) in unstaged) {
            val existing = combined[path]
            combined[path] = (existing?.first ?: ' ') to code
        }

        val changed = combined.map { (path, codes) ->
            StatusEntry(path, codes.first, codes.second)
        }.sortedWith(PATH_ORDER)

        // Every index path counts as tracked, including conflict stages and
        // intent-to-add entries. Otherwise a conflicted file would also be
        // reported as untracked because it has no stage-0 entry.
        val indexPaths = index.entries.mapTo(LinkedHashSet()) { it.path }
        val gitlinks = index.entries
            .filter { it.mode.isGitlink }
            .mapTo(LinkedHashSet()) { it.path }
        val untracked = if (untrackedFiles == UntrackedFilesMode.NO) {
            emptyList()
        } else {
            untrackedStatus(indexPaths, gitlinks, untrackedFiles)
        }
        return Status(branch, changed, untracked)
    }

    private fun branchInfo(): StatusBranch {
        val head = repository.refDatabase.head()
        val name = if (head is SymbolicRef) {
            if (head.target.startsWith("refs/heads/")) {
                head.target.removePrefix("refs/heads/")
            } else {
                head.target
            }
        } else {
            null
        }
        val headId = repository.headCommitId()
        return StatusBranch(
            name = name,
            detached = head is DirectRef,
            headId = headId,
            hasCommits = headId != null
        )
    }

    private fun headTreeItems(headId: ObjectId?): Map<String, TreeItem> {
        if (headId == null) return emptyMap()
        val raw = objects.readRaw(headId)
        if (raw.type != ObjectType.COMMIT) {
            throw IllegalStateException(
                "HEAD points at ${headId.name()}, which is a ${raw.type.label}, not a commit"
            )
        }
        val commit = Commit.parse(raw.data)
        return TreeFlattener(objects).flatten(commit.tree).associateBy { it.path }
    }

    private fun stagedStatus(
        headItems: Map<String, TreeItem>,
        stageZero: Map<String, DirCacheEntry>,
        conflicts: Set<String>
    ): Map<String, Char> {
        if (!ignoreCase) {
            val result = LinkedHashMap<String, Char>()
            val paths = LinkedHashSet<String>()
            paths.addAll(headItems.keys)
            paths.addAll(stageZero.keys)
            for (path in paths) {
                if (path in conflicts) continue
                val head = headItems[path]
                val indexEntry = stageZero[path]
                compareStagedEntry(path, head, indexEntry, result)
            }
            return result
        }

        // HEAD and the index may spell the same path differently when a
        // case-only rename was recorded by another tool. Pair them by casefold
        // and always report the index spelling.
        val headByFold = foldByPath(headItems.values) { it.path }
        val indexByFold = foldByPath(stageZero.values) { it.path }
        val foldedConflicts = conflicts.mapTo(HashSet()) { foldPath(it) }
        val result = LinkedHashMap<String, Char>()
        val keys = LinkedHashSet<String>()
        keys.addAll(headByFold.keys)
        keys.addAll(indexByFold.keys)
        for (key in keys) {
            if (key in foldedConflicts) continue
            val head = headByFold[key]
            val indexEntry = indexByFold[key]
            compareStagedEntry(indexEntry?.path ?: head!!.path, head, indexEntry, result)
        }
        return result
    }

    private fun compareStagedEntry(
        path: String,
        head: TreeItem?,
        indexEntry: DirCacheEntry?,
        result: MutableMap<String, Char>
    ) {
        when {
            // Intent-to-add entries are deliberately not staged content.
            indexEntry?.intentToAdd == true -> Unit
            head == null && indexEntry != null -> result[path] = 'A'
            head != null && indexEntry == null -> result[path] = 'D'
            head != null && indexEntry != null -> {
                compare(head.mode, head.id, indexEntry.mode, indexEntry.objectId)?.let {
                    result[path] = it
                }
            }
        }
    }

    private fun unstagedStatus(
        stageZero: Map<String, DirCacheEntry>,
        conflicts: Set<String>,
        fileModeTrusted: Boolean
    ): Map<String, Char> {
        val foldedConflicts = if (ignoreCase) {
            conflicts.mapTo(HashSet()) { foldPath(it) }
        } else {
            conflicts
        }
        val result = LinkedHashMap<String, Char>()
        for ((path, entry) in stageZero) {
            if (foldPath(path) in foldedConflicts) continue
            // Git trusts the index for both sparse (skip-worktree) and
            // assume-unchanged entries, so neither reports an unstaged edit.
            if (entry.skipWorktree || entry.assumeValid) continue
            if (entry.intentToAdd) {
                val existing = workingTree.resolvePath(path)
                result[path] = if (existing != null && !workTree.isDirectory(existing)) {
                    'A'
                } else {
                    'D'
                }
                continue
            }
            workTreeCode(entry, fileModeTrusted)?.let { result[path] = it }
        }
        return result
    }

    private fun workTreeCode(entry: DirCacheEntry, fileModeTrusted: Boolean): Char? {
        val path = entry.path
        // The worktree may spell the path differently on a case-insensitive
        // filesystem, or a simulated one (MemoryFileStore with core.ignorecase).
        val actual = workingTree.resolvePath(path) ?: return 'D'
        if (entry.mode.isGitlink) {
            return when {
                workTree.isDirectory(actual) -> null
                else -> 'T'
            }
        }
        if (workTree.isDirectory(actual)) return 'D'

        val symbolicLink = workTree.isSymbolicLink(actual)
        if (entry.mode.isSymlink != symbolicLink) return 'T'

        if (symbolicLink) {
            val target = try {
                workTree.readSymbolicLinkBytes(actual)
            } catch (_: NoSuchFileException) {
                return 'D'
            } catch (_: Exception) {
                return 'M'
            }
            val id = GitObjectCodec.hashObject(ObjectType.BLOB, target)
            return if (id == entry.objectId) null else 'M'
        }

        // Git reports a tracked FIFO/socket/device as modified without reading
        // it; reading would block forever. An entry whose metadata cannot be
        // inspected is reported the same way.
        if (!workTree.isRegularFile(actual)) return 'M'

        val content = try {
            workTree.read(actual)
        } catch (_: NoSuchFileException) {
            return 'D'
        } catch (_: Exception) {
            // The file exists but cannot be read (for example mode 000).
            // Git reports it as modified rather than failing status.
            return 'M'
        }
        // Status compares the cleaned blob content, not the raw checkout form.
        // Attributes are keyed by the index spelling, which is what Git reports.
        val id = GitObjectCodec.hashObject(
            ObjectType.BLOB,
            attributes.clean(path, content)
        )
        if (id != entry.objectId) return 'M'
        val executable = try {
            workTree.isExecutable(actual)
        } catch (_: Exception) {
            return 'M'
        }
        if (fileModeTrusted && entry.mode.isExecutableFile != executable) {
            return 'M'
        }
        return null
    }

    private fun untrackedStatus(
        indexPaths: Set<String>,
        indexGitlinks: Set<String>,
        mode: UntrackedFilesMode
    ): List<StatusEntry> {
        // Casefold the index paths once; foldPath is the identity when
        // core.ignorecase is off, so the same code preserves exact matching.
        val tracked = indexPaths.mapTo(HashSet()) { foldPath(it) }
        val trackedDirectories = HashSet<String>()
        for (path in tracked) {
            var slash = path.indexOf('/')
            while (slash >= 0) {
                trackedDirectories.add(path.substring(0, slash))
                slash = path.indexOf('/', slash + 1)
            }
        }

        // A gitlink is a directory owned by another repository. Neither the
        // gitlink path nor anything below it may be reported as an untracked
        // file; `git status -uall` stays silent for submodule contents.
        val gitlinks = indexGitlinks.mapTo(HashSet()) { foldPath(it) }

        val files = workingTree.walk(listOf("."), includeIgnored = false)
        val paths = LinkedHashSet<String>()
        for (file in files) {
            val folded = foldPath(file.path)
            if (folded in tracked) continue
            if (gitlinks.any { folded == it || folded.startsWith("$it/") }) continue
            if (mode == UntrackedFilesMode.ALL) {
                paths.add(file.path)
                continue
            }
            if (hasTrackedFileAncestor(folded, tracked)) continue
            paths.add(collapseUntracked(file.path, trackedDirectories))
        }
        return paths.map { StatusEntry(it, '?', '?') }.sortedWith(PATH_ORDER)
    }

    private fun hasTrackedFileAncestor(path: String, tracked: Set<String>): Boolean {
        var slash = path.indexOf('/')
        while (slash >= 0) {
            if (path.substring(0, slash) in tracked) return true
            slash = path.indexOf('/', slash + 1)
        }
        return false
    }

    private fun collapseUntracked(path: String, trackedDirectories: Set<String>): String {
        val components = path.split('/')
        var prefix = ""
        for (index in 0 until components.size - 1) {
            prefix = if (prefix.isEmpty()) components[index] else "$prefix/${components[index]}"
            if (foldPath(prefix) !in trackedDirectories) return "$prefix/"
        }
        return path
    }

    private fun foldPath(path: String): String =
        if (ignoreCase) path.lowercase() else path

    private fun <V> foldByPath(
        values: Collection<V>,
        path: (V) -> String
    ): Map<String, V> {
        val result = LinkedHashMap<String, V>()
        for (value in values) {
            val key = foldPath(path(value))
            if (!result.containsKey(key)) result[key] = value
        }
        return result
    }

    private fun conflictCodes(entries: List<DirCacheEntry>): Pair<Char, Char> {
        val stages = entries.map { it.stage }.toSet()
        return when {
            stages.containsAll(listOf(1, 2, 3)) -> 'U' to 'U'
            stages.containsAll(listOf(1, 2)) -> 'U' to 'D'
            stages.containsAll(listOf(1, 3)) -> 'D' to 'U'
            stages.containsAll(listOf(2, 3)) -> 'A' to 'A'
            2 in stages -> 'A' to 'U'
            3 in stages -> 'U' to 'A'
            1 in stages -> 'D' to 'D'
            else -> 'U' to 'U'
        }
    }

    private fun compare(
        oldMode: FileMode,
        oldId: ObjectId,
        newMode: FileMode,
        newId: ObjectId
    ): Char? {
        if (kind(oldMode) != kind(newMode)) return 'T'
        if (oldId != newId) return 'M'
        if (oldMode != newMode) return 'M'
        return null
    }

    private fun kind(mode: FileMode): Int = when {
        mode.isSymlink -> 1
        mode.isGitlink -> 2
        else -> 0
    }

    private companion object {
        val PATH_ORDER = Comparator<StatusEntry> { left, right ->
            compareUnsigned(left.pathBytes, right.pathBytes)
        }

        fun compareUnsigned(left: ByteArray, right: ByteArray): Int {
            val common = minOf(left.size, right.size)
            var index = 0
            while (index < common) {
                val a = left[index].toInt() and 0xFF
                val b = right[index].toInt() and 0xFF
                if (a != b) return a - b
                index++
            }
            return left.size - right.size
        }
    }
}
