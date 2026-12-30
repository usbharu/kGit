package org.kgit.core.repo

import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore

/** One worktree whose symbolic `HEAD` currently points at [branch]. */
internal data class WorktreeBranchUse(
    val branch: String,
    val worktreePath: String?,
    val gitDirPath: String?,
    val isMain: Boolean,
    val isCurrent: Boolean
)

/**
 * Reads the metadata that links a worktree Git directory to its common Git
 * directory.
 *
 * A linked worktree's `.git` file points at `<common>/worktrees/<id>`. That
 * directory contains `commondir` (usually `../..`) and `gitdir` (the path back
 * to the worktree's `.git` file). The common directory is not reachable through
 * the rooted [FileStore] API, so it is reopened through the host path stored in
 * [RootedFileStore.rootPath].
 */
internal object LinkedWorktree {
    /** Returns the common Git directory for [gitDir], or null for a main repo. */
    fun commonDir(gitDir: FileStore): FileStore? {
        if (!gitDir.isFile("commondir")) return null
        val value = gitDir.read("commondir").decodeToString().trim()
        require(value.isNotEmpty()) { "commondir is empty" }
        val rooted = gitDir as? RootedFileStore
            ?: throw IllegalStateException(
                "a linked worktree requires a host-path-backed Git directory"
            )
        val path = resolveHostPath(rooted.rootPath, value)
        return rooted.openFileStore(path)
            ?: throw IllegalStateException("cannot open common Git directory: $path")
    }

    /** Infers the working tree path from the metadata `gitdir` file. */
    fun workTree(gitDir: FileStore): FileStore? {
        if (!gitDir.isFile("gitdir")) return null
        val value = gitDir.read("gitdir").decodeToString().trim()
        if (value.isEmpty()) return null
        val rooted = gitDir as? RootedFileStore ?: return null
        val dotGitPath = resolveHostPath(rooted.rootPath, value)
        val workTreePath = removeLastComponent(dotGitPath) ?: return null
        return rooted.openFileStore(workTreePath)
    }

    /** True when [gitDir] is a linked worktree's private Git directory. */
    fun isLinked(gitDir: FileStore): Boolean = gitDir.isFile("commondir")

    /**
     * Lists every worktree whose symbolic `HEAD` points at a local branch.
     *
     * The main worktree's `HEAD` lives in [commonDir] itself; linked worktrees
     * keep theirs under `worktrees/<id>/HEAD`. Detached and missing `HEAD`s
     * are skipped. Paths are resolved from the metadata when [commonDir] has a
     * host path and are otherwise `null` (in-memory stores).
     */
    fun branchUses(commonDir: FileStore): List<WorktreeBranchUse> {
        val result = ArrayList<WorktreeBranchUse>()
        val commonRoot = (commonDir as? RootedFileStore)?.rootPath
        val mainPath = commonRoot?.let(::mainWorkTreePath)
        addBranchUse(result, commonDir, "HEAD", commonRoot, mainPath, isMain = true)
        if (!commonDir.isDirectory("worktrees")) return result
        val entries = runCatching { commonDir.list("worktrees") }.getOrNull().orEmpty()
        for (entry in entries.sortedBy { it.name }) {
            if (!entry.isDirectory) continue
            val metadata = "worktrees/${entry.name}"
            val gitDirPath = commonRoot?.let { resolveHostPath(it, metadata) }
            val worktreePath = if (commonDir.isFile("$metadata/gitdir")) {
                val value = readText(commonDir, "$metadata/gitdir").trim()
                if (value.isEmpty()) {
                    null
                } else {
                    gitDirPath?.let {
                        removeLastComponent(resolveHostPath(it, value))
                    }
                }
            } else {
                null
            }
            addBranchUse(
                result,
                commonDir,
                "$metadata/HEAD",
                gitDirPath,
                worktreePath,
                isMain = false
            )
        }
        return result
    }

    /** Returns all branch users for [repository], marking the current worktree. */
    fun branchUses(repository: Repository): List<WorktreeBranchUse> {
        val currentIsMain = repository.gitDir === repository.commonDir
        val currentGitDir = (repository.gitDir as? RootedFileStore)?.rootPath
        // Reopen the current private directory through the common store so a
        // symlinked temp root compares by the same canonical path as the
        // metadata entries resolved from commonDir.
        val currentGitDirKey = if (currentIsMain || currentGitDir == null) {
            null
        } else {
            val opened = (repository.commonDir as? RootedFileStore)
                ?.openFileStore(currentGitDir)
            val path = (opened as? RootedFileStore)?.rootPath ?: currentGitDir
            resolveHostPath(path, ".")
        }
        return branchUses(repository.commonDir).map { use ->
            val isCurrent = if (use.isMain) {
                currentIsMain
            } else {
                val useKey = use.gitDirPath?.let { resolveHostPath(it, ".") }
                currentGitDirKey != null && useKey == currentGitDirKey
            }
            use.copy(isCurrent = isCurrent)
        }
    }

    /**
     * Returns the worktree checking out [branch], or `null` when no worktree
     * has it checked out. [excludeCurrent] ignores the worktree of [repository].
     */
    fun branchInUse(
        repository: Repository,
        branch: String,
        excludeCurrent: Boolean = false
    ): WorktreeBranchUse? = branchUses(repository).firstOrNull {
        it.branch == branch && (!excludeCurrent || !it.isCurrent)
    }

    /**
     * Repoints every worktree `HEAD` (main and linked) that points at [oldRef]
     * to [newRef], matching `git branch -m` when the branch is checked out in
     * another worktree. Returns the number of updated `HEAD` files.
     */
    fun retargetBranchHead(commonDir: FileStore, oldRef: String, newRef: String): Int {
        var updated = 0
        fun retarget(path: String) {
            if (!commonDir.isFile(path)) return
            val text = runCatching { commonDir.read(path).decodeToString().trim() }.getOrNull()
                ?: return
            if (text == "ref: $oldRef") {
                commonDir.write(path, "ref: $newRef\n".encodeToByteArray())
                updated++
            }
        }
        retarget("HEAD")
        if (commonDir.isDirectory("worktrees")) {
            val entries = runCatching { commonDir.list("worktrees") }.getOrNull().orEmpty()
            for (entry in entries.sortedBy { it.name }) {
                if (entry.isDirectory) retarget("worktrees/${entry.name}/HEAD")
            }
        }
        return updated
    }

    private fun addBranchUse(
        result: MutableList<WorktreeBranchUse>,
        commonDir: FileStore,
        headPath: String,
        gitDirPath: String?,
        worktreePath: String?,
        isMain: Boolean
    ) {
        if (!commonDir.isFile(headPath)) return
        val branch = branchFromHead(readText(commonDir, headPath)) ?: return
        result.add(
            WorktreeBranchUse(branch, worktreePath, gitDirPath, isMain, isCurrent = false)
        )
    }

    private fun readText(store: FileStore, path: String): String =
        runCatching { store.read(path).decodeToString() }.getOrDefault("")

    private fun branchFromHead(text: String): String? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("ref:")) return null
        val target = trimmed.removePrefix("ref:").trim()
        if (!target.startsWith("refs/heads/")) return null
        return target.removePrefix("refs/heads/")
    }

    private fun mainWorkTreePath(commonRoot: String): String {
        val normalized = resolveHostPath(commonRoot, ".")
        val slash = normalized.lastIndexOf('/')
        if (slash >= 0 && normalized.substring(slash + 1) == ".git") {
            return if (slash == 0) "/" else normalized.substring(0, slash)
        }
        if (slash < 0 && normalized.endsWith(".git")) {
            return normalized.removeSuffix(".git")
        }
        return normalized
    }

    /**
     * Resolves [value] against [rootPath] and lexically removes `.` and `..`.
     * Both `/` and `\` are accepted as separators because Git may have written
     * the metadata on another platform.
     */
    fun resolveHostPath(rootPath: String, value: String): String {
        val normalizedValue = value.replace('\\', '/')
        val root = rootPath.replace('\\', '/')
        val absoluteValue = normalizedValue.startsWith("/") ||
            (normalizedValue.length >= 3 && normalizedValue[1] == ':' &&
                normalizedValue[2] == '/')
        val combined = if (absoluteValue) {
            normalizedValue
        } else {
            val separator = if (root.endsWith("/")) "" else "/"
            "$root$separator$normalizedValue"
        }
        val drive = when {
            combined.length >= 2 && combined[1] == ':' && combined[0].isLetter() ->
                combined.substring(0, 2)
            else -> ""
        }
        val withoutDrive = if (drive.isEmpty()) combined else combined.substring(2)
        val unc = withoutDrive.startsWith("//")
        val absolute = !unc && withoutDrive.startsWith("/")
        val rest = when {
            unc -> withoutDrive.substring(2)
            absolute -> withoutDrive.substring(1)
            else -> withoutDrive
        }
        val parts = ArrayList<String>()
        for (part in rest.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    // Keep the `//server/share` root intact when `..` climbs past it.
                    val protectedCount = if (unc) minOf(parts.size, 2) else 0
                    if (parts.size > protectedCount && parts.last() != "..") {
                        parts.removeAt(parts.lastIndex)
                    } else if (!absolute && !unc) {
                        parts.add(part)
                    }
                }
                else -> parts.add(part)
            }
        }
        val body = parts.joinToString("/")
        return when {
            unc -> if (body.isEmpty()) "//" else "//$body"
            drive.isNotEmpty() -> drive + if (absolute) "/$body" else body
            absolute -> "/$body"
            else -> body
        }
    }

    private fun removeLastComponent(path: String): String? {
        val slash = path.lastIndexOf('/')
        if (slash < 0) return null
        if (slash == 0) return "/"
        return path.substring(0, slash)
    }
}
