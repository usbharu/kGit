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
import org.kgit.core.revwalk.RevWalk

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

/** Values accepted by `status --ignored=<mode>`. */
enum class IgnoredFilesMode {
    NO,
    TRADITIONAL,
    MATCHING;

    companion object {
        fun parse(value: String): IgnoredFilesMode? = when (value.lowercase()) {
            "no" -> NO
            "traditional" -> TRADITIONAL
            "matching" -> MATCHING
            else -> null
        }
    }
}

/** Branch/detached information included in `status` headers. */
data class StatusBranch(
    val name: String?,
    val detached: Boolean,
    val headId: ObjectId?,
    val hasCommits: Boolean,
    /** Upstream ref short name, or `null` when the branch has no upstream. */
    val upstream: String? = null,
    /** Commits in HEAD that are not in the upstream, when known. */
    val ahead: Int? = null,
    /** Commits in the upstream that are not in HEAD, when known. */
    val behind: Int? = null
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
    val workTreeStatus: Char,
    /**
     * Original path of a staged rename, or `null` for every other entry.
     * Porcelain v2 calls this the "origPath".
     */
    val oldPath: String? = null,
    /** Similarity score for a staged rename (100 for an exact rename). */
    val similarity: Int? = null,
    /** HEAD tree mode, or `null` when the path is not in HEAD. */
    val headMode: FileMode? = null,
    /** HEAD blob id, or `null` when the path is not in HEAD. */
    val headId: ObjectId? = null,
    /** Stage-0 index mode, or `null` when the path is not in the index. */
    val indexMode: FileMode? = null,
    /** Stage-0 index blob id, or `null` when the path is not in the index. */
    val indexId: ObjectId? = null,
    /** Worktree mode used by porcelain v2's `mW`, or `null` when absent. */
    val workTreeMode: FileMode? = null,
    /** Stage 1..3 entries for an unmerged path, ordered by stage. */
    val conflictEntries: List<DirCacheEntry> = emptyList()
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

    /**
     * Object metadata is only used to render porcelain v2 and is not part of
     * a status entry's identity.
     */
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is StatusEntry &&
                path == other.path &&
                indexStatus == other.indexStatus &&
                workTreeStatus == other.workTreeStatus &&
                oldPath == other.oldPath
            )

    override fun hashCode(): Int {
        var result = path.hashCode()
        result = 31 * result + indexStatus.hashCode()
        result = 31 * result + workTreeStatus.hashCode()
        result = 31 * result + (oldPath?.hashCode() ?: 0)
        return result
    }
}

/** Complete status information for one repository state. */
data class Status(
    val branch: StatusBranch,
    /** Staged/unstaged/conflicted paths, sorted by path bytes. */
    val changed: List<StatusEntry>,
    /** Untracked paths, sorted by path bytes; directories end in `/`. */
    val untracked: List<StatusEntry>,
    /** Ignored paths when `--ignored` is active; directories end in `/`. */
    val ignored: List<StatusEntry> = emptyList()
) {
    /** All porcelain lines in Git's output order: changed, untracked, ignored. */
    val entries: List<StatusEntry> get() = changed + untracked + ignored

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
    private val renamesEnabled: Boolean =
        repository.config.getString("status", key = "renames")?.lowercase() != "false"
    private val ignoreRules = IgnoreRules(
        repository.gitDir,
        workTree,
        repository.config,
        repository.externalFileReader,
        repository.homeDirectory,
        repository.xdgConfigHome,
        ignoreCase = repository.ignoreCase
    )
    private val attributes = GitAttributes(
        workTree,
        repository.config,
        repository.isWindows,
        gitDir = repository.gitDir
    )
    private val fileModeTrusted: Boolean =
        repository.config.getBoolean("core", null, "filemode") ?: true
    private val workingTree = WorkingTree(
        workTree,
        ignoreRules,
        ignoreCase = repository.ignoreCase,
        attributes = attributes,
        fileModeTrusted = fileModeTrusted
    )

    /** Computes status with Git's default untracked-files mode. */
    fun compute(): Status = compute(UntrackedFilesMode.NORMAL)

    /** Computes status using the requested untracked-files mode and pathspecs. */
    fun status(
        untrackedFiles: UntrackedFilesMode = UntrackedFilesMode.NORMAL,
        pathspecs: List<Pathspec> = emptyList(),
        trackUpstream: Boolean = false
    ): Status = compute(untrackedFiles, pathspecs, trackUpstream)

    /**
     * Computes status using the requested untracked-files mode and pathspecs.
     *
     * An empty pathspec list means "everything". Pathspecs are matched with the
     * same rules `git add` and `git ls-files` use, and a staged rename whose
     * two sides are split by the pathspec is reported as a deletion and an
     * addition, exactly like Git.
     *
     * @param trackUpstream count ahead/behind commits; only `--branch` output
     * needs them, and counting can walk the whole history.
     */
    fun compute(
        untrackedFiles: UntrackedFilesMode,
        pathspecs: List<Pathspec> = emptyList(),
        trackUpstream: Boolean = false,
        ignoredFiles: IgnoredFilesMode = IgnoredFilesMode.NO
    ): Status {
        val index: DirCache = repository.indexFile.read()
        val branch = branchInfo(trackUpstream)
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
        for ((path, info) in staged) {
            val existing = combined[path]
            combined[path] = info.code to (existing?.second ?: ' ')
        }
        for ((path, code) in unstaged) {
            val existing = combined[path]
            combined[path] = (existing?.first ?: ' ') to code
        }

        val changed = combined.map { (path, codes) ->
            val info = staged[path]
            // An unstaged-only change has no StagedInfo, but porcelain v2
            // still needs the HEAD and index sides of the path.
            val headItem = info?.head ?: headItems[path]
            val indexEntry = info?.indexEntry ?: stageZero[path]
            // Intent-to-add entries are not staged content, so porcelain v2
            // reports zero mode and object id for the index side.
            val indexSide = indexEntry?.takeUnless { it.intentToAdd }
            val conflictEntries = conflictStages[path].orEmpty()
                .sortedBy { entry -> entry.stage }
            StatusEntry(
                path = path,
                indexStatus = codes.first,
                workTreeStatus = codes.second,
                oldPath = info?.oldPath,
                similarity = info?.similarity,
                headMode = headItem?.mode,
                headId = headItem?.id,
                indexMode = indexSide?.mode,
                indexId = indexSide?.objectId,
                // Git leaves mW at zero when the index has no entry (a staged
                // deletion), even if a file with the old name reappeared as
                // untracked. Conflicted paths have stages 1..3 instead.
                workTreeMode = when {
                    indexEntry != null -> workTreeModeFor(
                        path,
                        indexEntry.mode.isGitlink,
                        fileModeTrusted,
                        indexEntry.mode
                    )
                    conflictEntries.isNotEmpty() -> workTreeModeFor(
                        path,
                        conflictEntries.any { it.mode.isGitlink },
                        fileModeTrusted,
                        conflictEntries.first().mode
                    )
                    else -> null
                },
                conflictEntries = conflictEntries
            )
        }.let { entries ->
            if (pathspecs.isEmpty()) entries else filterChanged(entries, pathspecs)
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
            untrackedStatus(indexPaths, gitlinks, untrackedFiles, pathspecs)
        }
        val ignored = if (ignoredFiles == IgnoredFilesMode.NO) {
            emptyList()
        } else {
            ignoredStatus(
                indexPaths,
                gitlinks,
                untrackedFiles,
                ignoredFiles,
                pathspecs
            )
        }
        return Status(branch, changed, untracked, ignored)
    }

    /**
     * Applies a pathspec to already-computed entries.
     *
     * When only the old or only the new side of a staged rename is selected,
     * Git reports the selected side as a plain deletion or addition rather
     * than a rename.
     */
    private fun filterChanged(
        entries: List<StatusEntry>,
        pathspecs: List<Pathspec>
    ): List<StatusEntry> {
        val result = ArrayList<StatusEntry>()
        for (entry in entries) {
            val oldPath = entry.oldPath
            if (oldPath == null) {
                if (Pathspec.matchesAny(entry.path, pathspecs)) result.add(entry)
                continue
            }
            val oldMatches = Pathspec.matchesAny(oldPath, pathspecs)
            val newMatches = Pathspec.matchesAny(entry.path, pathspecs)
            when {
                oldMatches && newMatches -> result.add(entry)
                newMatches -> result.add(
                    entry.copy(
                        indexStatus = 'A',
                        oldPath = null,
                        headMode = null,
                        headId = null
                    )
                )
                oldMatches -> result.add(
                    entry.copy(
                        path = oldPath,
                        indexStatus = 'D',
                        workTreeStatus = ' ',
                        oldPath = null,
                        indexMode = null,
                        indexId = null,
                        workTreeMode = null
                    )
                )
            }
        }
        return result
    }

    private fun branchInfo(trackUpstream: Boolean): StatusBranch {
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
        val upstreamRef = upstreamRef(name)
        val upstreamId = upstreamRef?.let { ref ->
            try {
                repository.refDatabase.resolve(ref)
            } catch (_: Exception) {
                null
            }
        }
        var ahead: Int? = null
        var behind: Int? = null
        if (trackUpstream && headId != null && upstreamId != null) {
            try {
                ahead = countCommits(headId, upstreamId)
                behind = countCommits(upstreamId, headId)
            } catch (_: Exception) {
                // A partial clone may not have the commits needed to count.
                ahead = null
                behind = null
            }
        }
        return StatusBranch(
            name = name,
            detached = head is DirectRef,
            headId = headId,
            hasCommits = headId != null,
            upstream = upstreamRef?.let(::shortenUpstream),
            ahead = ahead,
            behind = behind
        )
    }

    /** Resolves `branch.<name>.remote` and `branch.<name>.merge`. */
    private fun upstreamRef(branchName: String?): String? {
        if (branchName == null) return null
        val remote = repository.config.getString("branch", branchName, "remote") ?: return null
        val merge = repository.config.getString("branch", branchName, "merge") ?: return null
        if (merge.isEmpty()) return null
        if (remote == ".") return merge
        // The tracking ref is wherever the remote's fetch refspec maps the
        // merge source; it need not live under refs/remotes/<remote>/.
        repository.config.getString("remote", remote, "fetch")?.let { fetch ->
            mapFetchRefspec(fetch, merge)?.let { return it }
        }
        val mergeBranch = when {
            merge.startsWith("refs/heads/") -> merge.removePrefix("refs/heads/")
            else -> merge
        }
        return "refs/remotes/$remote/$mergeBranch"
    }

    /**
     * Applies one Git fetch refspec (`[+]src:dst`) to [ref], returning the
     * destination ref or `null` when the refspec does not match.
     */
    private fun mapFetchRefspec(fetch: String, ref: String): String? {
        val spec = fetch.removePrefix("+")
        val colon = spec.indexOf(':')
        if (colon <= 0) return null
        val source = spec.substring(0, colon)
        val destination = spec.substring(colon + 1)
        if (destination.isEmpty()) return null
        val star = source.indexOf('*')
        if (star < 0) return if (ref == source) destination else null
        val prefix = source.substring(0, star)
        val suffix = source.substring(star + 1)
        if (!ref.startsWith(prefix) || !ref.endsWith(suffix)) return null
        if (ref.length < prefix.length + suffix.length) return null
        val wildcard = ref.substring(prefix.length, ref.length - suffix.length)
        val destinationStar = destination.indexOf('*')
        if (destinationStar < 0) return null
        return destination.substring(0, destinationStar) +
            wildcard +
            destination.substring(destinationStar + 1)
    }

    private fun shortenUpstream(ref: String): String = when {
        ref.startsWith("refs/remotes/") -> ref.removePrefix("refs/remotes/")
        ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
        else -> ref
    }

    /** Counts commits reachable from [start] but not from [exclude]. */
    private fun countCommits(start: ObjectId, exclude: ObjectId): Int {
        val walk = RevWalk(repository)
        walk.markStart(start)
        walk.markUninteresting(exclude)
        var count = 0
        while (walk.next() != null) count++
        return count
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

    /** One HEAD-tree versus index comparison. */
    private data class StagedInfo(
        val code: Char,
        val oldPath: String?,
        val head: TreeItem?,
        val indexEntry: DirCacheEntry?,
        val similarity: Int? = null
    )

    private fun stagedStatus(
        headItems: Map<String, TreeItem>,
        stageZero: Map<String, DirCacheEntry>,
        conflicts: Set<String>
    ): Map<String, StagedInfo> {
        if (!ignoreCase) {
            val result = LinkedHashMap<String, StagedInfo>()
            val paths = LinkedHashSet<String>()
            paths.addAll(headItems.keys)
            paths.addAll(stageZero.keys)
            for (path in paths) {
                if (path in conflicts) continue
                val head = headItems[path]
                val indexEntry = stageZero[path]
                val code = stagedCode(head, indexEntry) ?: continue
                result[path] = StagedInfo(code, null, head, indexEntry)
            }
            return if (renamesEnabled) pairRenames(result) else result
        }

        // HEAD and the index may spell the same path differently when a
        // case-only rename was recorded by another tool. Pair them by casefold
        // and always report the index spelling.
        val headByFold = foldByPath(headItems.values) { it.path }
        val indexByFold = foldByPath(stageZero.values) { it.path }
        val foldedConflicts = conflicts.mapTo(HashSet()) { foldPath(it) }
        val result = LinkedHashMap<String, StagedInfo>()
        val keys = LinkedHashSet<String>()
        keys.addAll(headByFold.keys)
        keys.addAll(indexByFold.keys)
        for (key in keys) {
            if (key in foldedConflicts) continue
            val head = headByFold[key]
            val indexEntry = indexByFold[key]
            val path = indexEntry?.path ?: head!!.path
            if (head != null && indexEntry != null &&
                head.path != indexEntry.path &&
                !indexEntry.intentToAdd
            ) {
                // A case-only rename recorded in the index is a staged rename.
                // Git's rename detection pairs the two spellings even when the
                // filesystem is case-insensitive, while a worktree-only case
                // change leaves the index spelling untouched and stays clean.
                result[path] = StagedInfo('R', head.path, head, indexEntry)
                continue
            }
            val code = stagedCode(head, indexEntry) ?: continue
            result[path] = StagedInfo(code, null, head, indexEntry)
        }
        return if (renamesEnabled) pairRenames(result) else result
    }

    /**
     * Pairs staged deletions with additions. Exact blob matches score 100;
     * remaining regular files use Git's chunk similarity and the 50% default
     * threshold, matching `status.renames`.
     */
    private fun pairRenames(
        result: LinkedHashMap<String, StagedInfo>
    ): LinkedHashMap<String, StagedInfo> {
        val deletions = result.entries.filter { it.value.code == 'D' }
        val additions = result.entries.filter { it.value.code == 'A' }
        val used = HashSet<String>()

        fun record(deletion: Map.Entry<String, StagedInfo>, addition: Map.Entry<String, StagedInfo>, score: Int) {
            used.add(addition.key)
            result.remove(deletion.key)
            result[addition.key] = StagedInfo(
                'R',
                deletion.key,
                deletion.value.head,
                addition.value.indexEntry,
                score
            )
        }

        for (deletion in deletions) {
            val head = deletion.value.head ?: continue
            val addition = additions.firstOrNull { candidate ->
                val indexEntry = candidate.value.indexEntry ?: return@firstOrNull false
                candidate.key !in used &&
                    indexEntry.objectId == head.id &&
                    kind(indexEntry.mode) == kind(head.mode)
            } ?: continue
            record(deletion, addition, 100)
        }

        val remainingDeletions = deletions.filter {
            it.key !in used && it.value.head != null &&
                kind(it.value.head!!.mode) == 0
        }
        val remainingAdditions = additions.filter {
            it.key !in used && it.value.indexEntry != null &&
                kind(it.value.indexEntry!!.mode) == 0
        }
        for (addition in remainingAdditions) {
            val newEntry = addition.value.indexEntry ?: continue
            val newData = readBlob(newEntry.objectId) ?: continue
            if (newData.isEmpty()) continue
            var best: Map.Entry<String, StagedInfo>? = null
            var bestScore = -1
            var bestName = -1
            for (deletion in remainingDeletions) {
                if (deletion.key in used) continue
                val head = deletion.value.head ?: continue
                val oldData = readBlob(head.id) ?: continue
                if (oldData.isEmpty()) continue
                val score = org.kgit.core.diff.Similarity.score(oldData, newData)
                if (score < 50) continue
                val nameScore = if (
                    deletion.key.substringAfterLast('/') ==
                    addition.key.substringAfterLast('/')
                ) 1 else 0
                if (score > bestScore || (score == bestScore && nameScore > bestName)) {
                    best = deletion
                    bestScore = score
                    bestName = nameScore
                }
            }
            if (best != null) record(best, addition, bestScore)
        }
        return result
    }

    private fun readBlob(id: ObjectId): ByteArray? =
        runCatching { repository.objectDatabase.readRaw(id).data }.getOrNull()

    private fun stagedCode(head: TreeItem?, indexEntry: DirCacheEntry?): Char? = when {
        // Intent-to-add entries are deliberately not staged content.
        indexEntry?.intentToAdd == true -> null
        head == null && indexEntry != null -> 'A'
        head != null && indexEntry == null -> 'D'
        head != null && indexEntry != null ->
            compare(head.mode, head.id, indexEntry.mode, indexEntry.objectId)
        else -> null
    }

    /**
     * Returns the mode Git reports in porcelain v2's `mW` column for [path].
     * The caller only invokes this for an indexed or conflicted path, matching
     * Git's zero `mW` for staged deletions.
     */
    private fun workTreeModeFor(
        path: String,
        gitlinkExpected: Boolean,
        fileModeTrusted: Boolean,
        indexedMode: FileMode?
    ): FileMode? {
        val actual = workingTree.resolvePath(path) ?: return null
        if (workTree.isDirectory(actual)) {
            return if (gitlinkExpected) FileMode.GITLINK else null
        }
        if (workTree.isSymbolicLink(actual)) return FileMode.SYMLINK
        if (!workTree.isRegularFile(actual)) return null
        // With core.filemode=false Git does not trust the executable bit and
        // reports the mode recorded in the index.
        if (!fileModeTrusted && indexedMode != null &&
            (indexedMode.isRegularFile || indexedMode.isExecutableFile)
        ) {
            return indexedMode
        }
        val executable = try {
            workTree.isExecutable(actual)
        } catch (_: Exception) {
            false
        }
        return if (executable) FileMode.EXECUTABLE_FILE else FileMode.REGULAR_FILE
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
            if (!workTree.isDirectory(actual)) return 'T'
            val submodule = SubmoduleSupport.inspect(workTree, actual) ?: return null
            val head = submodule.head ?: return 'M'
            return if (head == entry.objectId && !submodule.dirty) null else 'M'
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

    private fun ignoredStatus(
        indexPaths: Set<String>,
        indexGitlinks: Set<String>,
        untrackedFiles: UntrackedFilesMode,
        mode: IgnoredFilesMode,
        pathspecs: List<Pathspec>
    ): List<StatusEntry> {
        val tracked = indexPaths.mapTo(HashSet()) { foldPath(it) }
        val gitlinks = indexGitlinks.mapTo(HashSet()) { foldPath(it) }
        val walkPathspecs = if (pathspecs.isEmpty()) listOf(".") else pathspecs.map { it.pattern }
        val files = workingTree.walk(
            walkPathspecs,
            includeIgnored = true,
            includeNestedRepositories = true
        )
        val paths = LinkedHashSet<String>()
        for (file in files) {
            val folded = foldPath(file.path.removeSuffix("/"))
            if (folded in tracked) continue
            if (gitlinks.any { folded == it || folded.startsWith("$it/") }) continue
            if (!ignoreRules.isIgnored(file.path.removeSuffix("/"), file.nestedRepository)) {
                continue
            }
            // `--ignored=traditional -uall` lists individual ignored files.
            // Every other form collapses an ignored directory to `dir/`, as
            // Git's normal untracked traversal does.
            if (mode == IgnoredFilesMode.TRADITIONAL &&
                untrackedFiles == UntrackedFilesMode.ALL &&
                !file.nestedRepository
            ) {
                paths.add(file.path)
            } else {
                paths.add(collapseIgnored(file.path.removeSuffix("/")))
            }
        }
        return paths.map { StatusEntry(it, '!', '!') }.sortedWith(PATH_ORDER)
    }

    private fun collapseIgnored(path: String): String {
        val components = path.split('/')
        var prefix = ""
        for (index in 0 until components.size - 1) {
            prefix = if (prefix.isEmpty()) components[index] else "$prefix/${components[index]}"
            if (ignoreRules.isIgnored(prefix, isDirectory = true)) return "$prefix/"
        }
        return path
    }

    private fun untrackedStatus(
        indexPaths: Set<String>,
        indexGitlinks: Set<String>,
        mode: UntrackedFilesMode,
        pathspecs: List<Pathspec>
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

        // `walk` stops at directories that contain a `.git` entry, so an
        // embedded repository is reported as one untracked directory instead
        // of leaking the files of another repository.
        val walkPathspecs = if (pathspecs.isEmpty()) listOf(".") else pathspecs.map { it.pattern }
        val files = workingTree.walk(
            walkPathspecs,
            includeIgnored = false,
            includeNestedRepositories = true
        )
        val paths = LinkedHashSet<String>()
        for (file in files) {
            val folded = foldPath(file.path)
            if (folded in tracked) continue
            if (gitlinks.any { folded == it || folded.startsWith("$it/") }) continue
            if (file.nestedRepository) {
                // The path already carries the trailing slash Git prints.
                paths.add(file.path)
                continue
            }
            if (mode == UntrackedFilesMode.ALL) {
                paths.add(file.path)
                continue
            }
            if (hasTrackedFileAncestor(folded, tracked)) continue
            paths.add(collapseUntracked(file.path, trackedDirectories, pathspecs))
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

    /**
     * Collapses an untracked file to the highest untracked directory Git would
     * display. A pathspec that reaches below a directory makes Git descend
     * into it instead of collapsing, so `status newdir/file` prints the file
     * while `status newdir` prints `newdir/`.
     */
    private fun collapseUntracked(
        path: String,
        trackedDirectories: Set<String>,
        pathspecs: List<Pathspec>
    ): String {
        val components = path.split('/')
        var prefix = ""
        for (index in 0 until components.size - 1) {
            prefix = if (prefix.isEmpty()) components[index] else "$prefix/${components[index]}"
            if (foldPath(prefix) in trackedDirectories) continue
            if (pathspecsSelectDirectory(prefix, pathspecs)) return "$prefix/"
        }
        return path
    }

    /** True when [pathspecs] select [directory] as a whole, not just paths below it. */
    private fun pathspecsSelectDirectory(
        directory: String,
        pathspecs: List<Pathspec>
    ): Boolean {
        if (pathspecs.isEmpty()) return true
        return pathspecs.any { spec ->
            // Matching the synthetic `directory/` spelling handles both a
            // directory-only pathspec and a wildcard that can match the slash.
            spec.matchesEverything ||
                spec.matches(directory) ||
                spec.matches("$directory/")
        }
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
