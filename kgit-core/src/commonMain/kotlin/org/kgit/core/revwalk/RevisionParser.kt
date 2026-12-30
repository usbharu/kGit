package org.kgit.core.revwalk

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.AmbiguousObjectException
import org.kgit.core.objects.Commit
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.repo.Ref
import org.kgit.core.repo.ReflogWriter
import org.kgit.core.repo.RemoteTrackingRefs
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef

/**
 * A parsed revision range.
 *
 * For `A..B`, [fromExclusive] is `A`, [toInclusive] is `B` and [symmetric] is
 * false. For `A...B`, both endpoints are kept and [symmetric] is true; finding
 * the merge base that `git log A...B` needs belongs to the merge-base stage.
 *
 * An omitted endpoint denotes `HEAD`, matching Git (`..B` and `A..`).
 */
data class RevisionRange(
    val fromExclusive: ObjectId?,
    val toInclusive: ObjectId,
    val symmetric: Boolean = false
)

/**
 * A revision argument expanded into positive and negative endpoints.
 *
 * Ordinary revisions and `@{-n}` yield a single include. `<rev>^@` expands to
 * all parents of `<rev>` as includes, and `<rev>^!` includes `<rev>` while
 * excluding all of its parents.
 */
data class RevisionSet(
    val includes: List<ObjectId>,
    val excludes: List<ObjectId> = emptyList()
)

/**
 * Resolves Git revision syntax against a repository.
 *
 * Supported forms:
 *
 * - a full 40-hex object id (accepted syntactically even when the object is
 *   absent, as `git rev-parse` does);
 * - a unique abbreviation of at least four hex characters;
 * - `HEAD` / `@` and ref names using Git's DWIM precedence
 *   (`name`, `refs/name`, `refs/tags/name`, `refs/heads/name`,
 *   `refs/remotes/name`, `refs/remotes/name/HEAD`);
 * - reflog selectors `<ref>@{<n>}` such as `HEAD@{0}` and `main@{1}`, plus
 *   `@{upstream}`/`@{u}`;
 * - the previous-checkout selector `@{-n}` for n >= 1, resolved from HEAD's
 *   `checkout: moving from ...` reflog entries;
 * - the suffix chain `^`, `^0`, `^n`, `~`, `~n`, `^{}`, `^{commit}`,
 *   `^{tree}`, `^{tag}`, `^{blob}`, `^{object}` and `:path`;
 * - the multi-revision suffixes `^@` and `^!` through [resolveRevisionSet].
 *
 * Errors are reported as [IllegalArgumentException] with a message naming the
 * revision or object involved. Missing objects surface as
 * [org.kgit.core.errors.NoSuchObjectException] when a suffix or path forces the
 * object to be read.
 */
class RevisionParser(private val repository: Repository) {
    private val refs = repository.refDatabase
    private val objects = repository.objectDatabase

    /** Resolves [spec] to an object id. */
    fun resolve(spec: String): ObjectId {
        if (spec.isEmpty()) throw IllegalArgumentException("empty revision")
        val colon = spec.indexOf(':')
        if (colon >= 0) {
            val baseSpec = spec.substring(0, colon)
            if (baseSpec.isEmpty()) {
                throw IllegalArgumentException(
                    "index path syntax ':${spec.substring(colon + 1)}' is not supported; " +
                        "use a commit or tree before ':'"
                )
            }
            val base = resolveChain(baseSpec)
            return lookupPath(base, spec.substring(colon + 1), spec)
        }
        return resolveChain(spec)
    }

    /** Alias for [resolve]. */
    fun parse(spec: String): ObjectId = resolve(spec)

    /**
     * Resolves [spec] and peels annotated tags until a commit is reached.
     *
     * @throws IllegalArgumentException when the result is not a commit.
     */
    fun resolveCommit(spec: String): ObjectId = peelToCommit(resolve(spec), spec)

    /** Parses `A..B` or `A...B`, defaulting omitted endpoints to `HEAD`. */
    fun resolveRange(spec: String): RevisionRange {
        val symmetricIndex = spec.indexOf("...")
        if (symmetricIndex >= 0) {
            val left = spec.substring(0, symmetricIndex)
            val right = spec.substring(symmetricIndex + 3)
            if ("..." in right) throw IllegalArgumentException("invalid revision range: $spec")
            return RevisionRange(
                fromExclusive = resolveRangeEndpoint(left, spec),
                toInclusive = resolveRangeEndpoint(right, spec),
                symmetric = true
            )
        }
        val rangeIndex = spec.indexOf("..")
        if (rangeIndex >= 0) {
            val left = spec.substring(0, rangeIndex)
            val right = spec.substring(rangeIndex + 2)
            if (".." in right) throw IllegalArgumentException("invalid revision range: $spec")
            return RevisionRange(
                fromExclusive = resolveRangeEndpoint(left, spec),
                toInclusive = resolveRangeEndpoint(right, spec),
                symmetric = false
            )
        }
        throw IllegalArgumentException(
            "not a revision range: $spec (expected A..B or A...B)"
        )
    }

    /** Alias for [resolveRange]. */
    fun parseRange(spec: String): RevisionRange = resolveRange(spec)

    /**
     * Resolves a log exclusion such as `^HEAD~2`.
     *
     * @throws IllegalArgumentException when [spec] is not an exclusion.
     */
    fun resolveExclusion(spec: String): ObjectId {
        if (!spec.startsWith("^") || spec == "^") {
            throw IllegalArgumentException("not a revision exclusion: $spec")
        }
        return resolve(spec.substring(1))
    }

    /** Returns true when [spec] is a range expression (contains `..`). */
    fun isRange(spec: String): Boolean = ".." in spec

    /**
     * Expands [spec] into positive and negative revision endpoints.
     *
     * `<rev>^@` yields every parent of the peeled commit named by `<rev>`;
     * `<rev>^!` yields `<rev>` itself as the include and all of its parents as
     * excludes. For every other non-colon-path revision the result has one
     * include equal to [resolve] and no excludes.
     */
    fun resolveRevisionSet(spec: String): RevisionSet {
        if (spec.isEmpty()) throw IllegalArgumentException("empty revision")
        if (spec.length > 2 && spec.indexOf(':') < 0 && !spec.startsWith("^")) {
            if (spec.endsWith("^@")) {
                val commit = parseCommit(spec, spec.dropLast(2))
                return RevisionSet(includes = commit.parents)
            }
            if (spec.endsWith("^!")) {
                val base = resolve(spec.dropLast(2))
                val commit = Commit.parse(objects.readRaw(peelToCommit(base, spec)).data)
                return RevisionSet(includes = listOf(base), excludes = commit.parents)
            }
        }
        return RevisionSet(includes = listOf(resolve(spec)))
    }

    private fun parseCommit(spec: String, baseSpec: String): Commit {
        val commitId = peelToCommit(resolve(baseSpec), spec)
        return Commit.parse(objects.readRaw(commitId).data)
    }

    /**
     * Returns the fully qualified ref name selected by [spec] using Git's DWIM
     * rules, or `null` when [spec] is not a ref name.
     */
    fun resolveRefName(spec: String): String? {
        val normalized = if (spec == "@") "HEAD" else spec
        for (candidate in refCandidates(normalized)) {
            if (refs.get(candidate) != null) return candidate
        }
        return null
    }

    /** Returns the `--abbrev-ref` display name for [spec], or [spec] as a fallback. */
    fun abbreviateRefName(spec: String): String {
        val name = resolveRefName(spec)
        if (name == null) {
            // Not a ref name: validate it as a revision before echoing it back.
            resolve(spec)
            return spec
        }
        if (name == "HEAD") {
            val head = refs.get("HEAD")
            return if (head is SymbolicRef && refs.get(head.target) != null) {
                shorten(head.target)
            } else {
                "HEAD"
            }
        }
        return shorten(name)
    }

    /**
     * Returns the commit tips of refs whose full name starts with [prefix],
     * peeling annotated tags.
     *
     * This is the primitive behind `--branches` (`refs/heads/`), `--tags`
     * (`refs/tags/`) and `--remotes` (`refs/remotes/`). Refs that do not peel
     * to a commit are skipped, matching Git's namespace selectors.
     */
    fun refCommits(prefix: String): List<ObjectId> {
        val result = LinkedHashSet<ObjectId>()
        for (ref in refs.list(prefix)) {
            val id = refs.resolve(ref.name) ?: continue
            val peeled = peelTags(id)
            if (readType(peeled) == ObjectType.COMMIT) result.add(peeled)
        }
        return result.toList()
    }

    /**
     * Returns every commit reachable from a ref under `refs/`, peeling annotated
     * tags. This is the set used by `log --all`.
     */
    fun allRefCommits(): List<ObjectId> {
        val result = LinkedHashSet<ObjectId>(refCommits("refs/"))
        // Git's --all also considers a detached HEAD even though HEAD is not
        // under refs/. For an attached HEAD this is a duplicate and is ignored.
        refs.resolve("HEAD")?.let { id ->
            val peeled = peelTags(id)
            if (readType(peeled) == ObjectType.COMMIT) result.add(peeled)
        }
        return result.toList()
    }

    /** Peels annotated tags recursively until the first non-tag object. */
    fun peelTags(id: ObjectId): ObjectId {
        var current = id
        var depth = 0
        while (true) {
            if (readType(current) != ObjectType.TAG) return current
            if (depth++ >= MAX_TAG_DEPTH) {
                throw IllegalArgumentException("tag chain is too deep at $current")
            }
            val tag = Tag.parse(objects.readRaw(current).data)
            current = tag.objectId
        }
    }

    /** Peels tags and requires the result to be a commit. */
    fun peelToCommit(id: ObjectId, context: String = id.name()): ObjectId {
        val peeled = peelTags(id)
        val type = readType(peeled)
        if (type != ObjectType.COMMIT) {
            throw IllegalArgumentException("$context is a ${type.label}, not a commit")
        }
        return peeled
    }

    private fun resolveRangeEndpoint(spec: String, whole: String): ObjectId {
        if (spec.isEmpty()) return resolve("HEAD")
        return try {
            resolve(spec)
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException(
                "invalid revision range '$whole': ${exception.message}",
                exception
            )
        }
    }

    private fun resolveChain(spec: String): ObjectId {
        var index = 0
        while (index < spec.length && spec[index] != '^' && spec[index] != '~') index++
        if (index == 0) throw IllegalArgumentException("invalid revision syntax: $spec")
        val baseSpec = spec.substring(0, index)
        var current = resolveBase(baseSpec)

        while (index < spec.length) {
            when (spec[index]) {
                '^' -> {
                    if (index + 1 < spec.length && spec[index + 1] == '{') {
                        val close = spec.indexOf('}', index + 2)
                        if (close < 0) {
                            throw IllegalArgumentException("unterminated peel syntax in $spec")
                        }
                        val peel = spec.substring(index + 2, close)
                        current = peel(current, peel, spec)
                        index = close + 1
                    } else {
                        var end = index + 1
                        while (end < spec.length && spec[end] in '0'..'9') end++
                        val number = if (end == index + 1) 1 else {
                            spec.substring(index + 1, end).toIntOrNull()
                                ?: throw IllegalArgumentException("invalid parent number in $spec")
                        }
                        current = parent(current, number, spec)
                        index = end
                    }
                }
                '~' -> {
                    var end = index + 1
                    while (end < spec.length && spec[end] in '0'..'9') end++
                    val number = if (end == index + 1) 1 else {
                        spec.substring(index + 1, end).toIntOrNull()
                            ?: throw IllegalArgumentException("invalid first-parent count in $spec")
                    }
                    current = firstParentChain(current, number, spec)
                    index = end
                }
                else -> throw IllegalArgumentException("invalid revision syntax: $spec")
            }
        }
        return current
    }

    private fun resolveBase(spec: String): ObjectId {
        if (spec == "@") return resolveHead(spec)
        if (spec.startsWith("@{-") && spec.endsWith("}")) {
            return resolveNthPriorCheckout(spec)
        }
        reflogSelector(spec)?.let { (refToken, selector) ->
            return resolveReflog(spec, refToken, selector)
        }

        ObjectId.fromHexOrNull(spec)?.let { return it }

        var foundRef = false
        for (candidate in refCandidates(spec)) {
            val ref: Ref = refs.get(candidate) ?: continue
            foundRef = true
            val id = refs.resolve(candidate)
            if (id != null) return id
        }

        if (foundRef) {
            throw IllegalArgumentException(
                "ref $spec exists but cannot be resolved (dangling symbolic ref)"
            )
        }

        if (spec.length in 4 until ObjectId.HEX_CHARS && spec.all(::isHex)) {
            val matches = objects.resolveAbbrev(spec)
            return when (matches.size) {
                0 -> throw IllegalArgumentException(
                    "unknown revision or path not in the working tree: $spec"
                )
                1 -> matches.single()
                else -> throw AmbiguousObjectException(spec, matches)
            }
        }

        throw IllegalArgumentException(
            "unknown revision or path not in the working tree: $spec"
        )
    }

    private fun resolveHead(spec: String): ObjectId =
        refs.resolve("HEAD") ?: throw IllegalArgumentException(
            "unknown revision: $spec (HEAD is not resolvable)"
        )

    /** Resolves `@{-n}` from HEAD's `checkout: moving from X to Y` reflog entries. */
    private fun resolveNthPriorCheckout(spec: String): ObjectId {
        val numberText = spec.substring(3, spec.length - 1)
        val number = if (numberText.isNotEmpty() && numberText.all { it in '0'..'9' }) {
            numberText.toIntOrNull()
        } else {
            null
        }
        if (number == null || number <= 0) {
            throw IllegalArgumentException("unknown revision: $spec")
        }
        val text = ReflogWriter(repository.gitDir, repository.config).read("HEAD")
            ?: throw IllegalArgumentException("unknown revision: $spec")
        val checkouts = text.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val message = line.substringAfter('\t', "")
                if (!message.startsWith("checkout: moving from ")) return@mapNotNull null
                val rest = message.removePrefix("checkout: moving from ")
                val marker = rest.indexOf(" to ")
                if (marker <= 0) return@mapNotNull null
                rest.substring(0, marker)
            }
            .toList()
        val position = checkouts.size - number
        if (position !in checkouts.indices) {
            throw IllegalArgumentException("unknown revision: $spec")
        }
        val previous = checkouts[position]
        return ObjectId.fromHexOrNull(previous)
            ?: refs.resolve("refs/heads/$previous")
            ?: throw IllegalArgumentException("unknown revision: $spec")
    }

    /**
     * Splits `<ref>@{<selector>}`. The selector is kept as text so numeric and
     * `upstream` forms can report distinct errors.
     */
    private fun reflogSelector(spec: String): Pair<String, String>? {
        val marker = spec.lastIndexOf("@{")
        if (marker < 0 || !spec.endsWith("}")) return null
        val selector = spec.substring(marker + 2, spec.length - 1)
        if ('{' in selector || '}' in selector) return null
        return spec.substring(0, marker) to selector
    }

    private fun resolveReflog(spec: String, refToken: String, selector: String): ObjectId {
        if (selector == "upstream" || selector == "u") {
            return resolveUpstream(spec, refToken)
        }
        val number = selector.toIntOrNull()
        if (number == null || number < 0) {
            throw IllegalArgumentException(
                "ambiguous argument '$spec': unknown revision or path not in the working tree."
            )
        }
        val refName = reflogRefName(spec, refToken)
        val text = ReflogWriter(repository.gitDir, repository.config).read(refName)
            ?: throw IllegalArgumentException(
                "ambiguous argument '$spec': unknown revision or path not in the working tree."
            )
        val entries = text.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotEmpty() }
            .mapNotNull(::reflogNewId)
            .toList()
        val display = if (refToken.isEmpty() || refToken == "@") "HEAD" else refToken
        if (entries.isEmpty()) {
            throw IllegalArgumentException("log for '$display' is empty")
        }
        val index = entries.size - 1 - number
        if (index < 0) {
            throw IllegalArgumentException(
                "log for '$display' only has ${entries.size} entries"
            )
        }
        return entries[index]
    }

    /**
     * Resolves `@{upstream}`/`@{u}` to the configured upstream branch tip.
     * Only local branches (and a symbolic `HEAD`) have an upstream.
     */
    private fun resolveUpstream(spec: String, refToken: String): ObjectId {
        val resolved = reflogRefName(spec, refToken)
        val branchRef = if (resolved == "HEAD") {
            (refs.get("HEAD") as? SymbolicRef)?.target ?: throw IllegalArgumentException(
                "ambiguous argument '$spec': HEAD is not on a branch"
            )
        } else {
            resolved
        }
        if (!branchRef.startsWith("refs/heads/")) {
            throw IllegalArgumentException(
                "ambiguous argument '$spec': no upstream configured for '$branchRef'"
            )
        }
        val branch = branchRef.removePrefix("refs/heads/")
        val remote = repository.config.getString("branch", branch, "remote")
        val merge = repository.config.getString("branch", branch, "merge")
        if (remote == null || merge == null) {
            throw IllegalArgumentException(
                "ambiguous argument '$spec': no upstream configured for branch '$branch'"
            )
        }
        val upstreamRef = if (remote == ".") {
            merge
        } else {
            RemoteTrackingRefs.resolve(repository, remote, merge)
                ?: throw IllegalArgumentException(
                    "ambiguous argument '$spec': upstream branch '$merge' " +
                        "is not stored as a remote-tracking branch"
                )
        }
        return refs.resolve(upstreamRef) ?: throw IllegalArgumentException(
            "ambiguous argument '$spec': upstream ref '$upstreamRef' does not exist"
        )
    }

    /** Returns the full ref name for the ref before `@{...}`. */
    private fun reflogRefName(spec: String, refToken: String): String {
        val normalized = if (refToken.isEmpty() || refToken == "@") "HEAD" else refToken
        if (normalized == "HEAD") return "HEAD"
        for (candidate in refCandidates(normalized)) {
            if (refs.get(candidate) != null) return candidate
        }
        throw IllegalArgumentException(
            "ambiguous argument '$spec': unknown revision or path not in the working tree."
        )
    }

    /** Extracts the new object id from one canonical reflog line. */
    private fun reflogNewId(line: String): ObjectId? {
        if (line.length < 82 || line[40] != ' ') return null
        val newEnd = 41 + ObjectId.HEX_CHARS
        if (line.length < newEnd + 1 || line[newEnd] != ' ') return null
        return ObjectId.fromHexOrNull(line.substring(41, newEnd))
    }

    private fun refCandidates(spec: String): List<String> {
        val result = mutableListOf(spec)
        if (!spec.startsWith("refs/")) {
            result.add("refs/$spec")
            result.add("refs/tags/$spec")
            result.add("refs/heads/$spec")
            result.add("refs/remotes/$spec")
            result.add("refs/remotes/$spec/HEAD")
        }
        return result.distinct()
    }

    private fun peel(id: ObjectId, peel: String, spec: String): ObjectId {
        return when (peel) {
            "" -> peelTags(id)
            // ^{object} only asserts that the object exists; tags stay tags.
            "object" -> {
                readType(id)
                id
            }
            "commit" -> peelToCommit(id, spec)
            "tree" -> {
                val peeled = peelTags(id)
                when (val type = readType(peeled)) {
                    ObjectType.TREE -> peeled
                    ObjectType.COMMIT -> Commit.parse(objects.readRaw(peeled).data).tree
                    else -> throw IllegalArgumentException(
                        "$spec is a ${type.label}, not a tree or commit"
                    )
                }
            }
            "tag" -> {
                when (val type = readType(id)) {
                    ObjectType.TAG -> id
                    else -> throw IllegalArgumentException(
                        "$spec is a ${type.label}, not a tag"
                    )
                }
            }
            "blob" -> {
                val peeled = peelTags(id)
                when (val type = readType(peeled)) {
                    ObjectType.BLOB -> peeled
                    else -> throw IllegalArgumentException(
                        "$spec is a ${type.label}, not a blob"
                    )
                }
            }
            else -> throw IllegalArgumentException("unsupported peel syntax: ^{$peel}")
        }
    }

    private fun parent(id: ObjectId, number: Int, spec: String): ObjectId {
        val commitId = peelToCommit(id, spec)
        val commit = Commit.parse(objects.readRaw(commitId).data)
        if (number == 0) return commitId
        if (number < 0) throw IllegalArgumentException("invalid parent number in $spec")
        return commit.parents.getOrNull(number - 1)
            ?: throw IllegalArgumentException(
                "commit ${commitId.name()} has ${commit.parents.size} parent(s); " +
                    "cannot select parent $number in $spec"
            )
    }

    private fun firstParentChain(id: ObjectId, count: Int, spec: String): ObjectId {
        var current = peelToCommit(id, spec)
        repeat(count) {
            val commit = Commit.parse(objects.readRaw(current).data)
            val parent = commit.parents.firstOrNull()
                ?: throw IllegalArgumentException(
                    "commit ${current.name()} does not have a parent in $spec"
                )
            current = parent
        }
        return current
    }

    private fun lookupPath(root: ObjectId, path: String, spec: String): ObjectId {
        val peeled = peelTags(root)
        val treeId = when (val type = readType(peeled)) {
            ObjectType.COMMIT -> Commit.parse(objects.readRaw(peeled).data).tree
            ObjectType.TREE -> peeled
            else -> throw IllegalArgumentException(
                "$spec does not name a commit or tree (it is a ${type.label})"
            )
        }
        if (path.isEmpty()) return treeId

        val components = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (components.any { it == ".." }) {
            throw IllegalArgumentException("path must not contain '..' in $spec")
        }
        if (components.isEmpty()) return treeId

        var current: ObjectId? = treeId
        for ((index, component) in components.withIndex()) {
            val raw = objects.readRaw(current!!)
            if (raw.type != ObjectType.TREE) {
                throw IllegalArgumentException(
                    "path '$path' does not exist in $spec (not a directory at '$component')"
                )
            }
            val tree = Tree.parse(raw.data)
            val nameBytes = component.encodeToByteArray()
            val entry = tree.entries.firstOrNull {
                it.immutableNameBytes.contentEquals(nameBytes)
            }
            if (entry == null) {
                throw IllegalArgumentException("path '$path' does not exist in $spec")
            }
            current = entry.id
            if (index < components.lastIndex && !entry.mode.isTree) {
                throw IllegalArgumentException(
                    "path '$path' does not exist in $spec (not a directory at '$component')"
                )
            }
            if (index == components.lastIndex) return entry.id
        }
        return current!!
    }

    private fun readType(id: ObjectId): ObjectType = objects.readRaw(id).type

    private fun isHex(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    private fun shorten(name: String): String = when {
        name.startsWith("refs/heads/") -> name.removePrefix("refs/heads/")
        name.startsWith("refs/tags/") -> name.removePrefix("refs/tags/")
        name.startsWith("refs/remotes/") -> name.removePrefix("refs/remotes/")
        name == "HEAD" -> "HEAD"
        else -> name
    }

    companion object {
        private const val MAX_TAG_DEPTH = 64
    }
}
