package org.kgit.cli

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.AmbiguousObjectException
import org.kgit.core.objects.Commit
import org.kgit.core.objects.Tag
import org.kgit.core.repo.Ref
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef

/**
 * Resolves the revision syntax supported in Stage 1: `HEAD`/`@`, ref names with
 * Git's DWIM prefixes, full and abbreviated object ids, and peel suffixes
 * `^{}`, `^{commit}`, `^{tree}`, `^{tag}` and `^{object}`.
 */
internal class RevisionParser(private val repository: Repository) {
    private val refs = repository.refDatabase
    private val objects = repository.objectDatabase

    fun resolve(spec: String): ObjectId {
        if (spec.isEmpty()) throw IllegalArgumentException("empty revision")
        val peelIndex = spec.lastIndexOf("^{")
        if (peelIndex >= 0) {
            if (!spec.endsWith("}") || peelIndex + 2 > spec.length - 1) {
                throw IllegalArgumentException("invalid revision syntax: $spec")
            }
            val base = spec.substring(0, peelIndex)
            val peel = spec.substring(peelIndex + 2, spec.length - 1)
            if (peel !in PEELS) {
                throw IllegalArgumentException("unsupported peel syntax: $spec")
            }
            return peel(resolve(base), peel)
        }
        return resolveBase(spec)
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

    private fun shorten(name: String): String = when {
        name.startsWith("refs/heads/") -> name.removePrefix("refs/heads/")
        name.startsWith("refs/tags/") -> name.removePrefix("refs/tags/")
        name.startsWith("refs/remotes/") -> name.removePrefix("refs/remotes/")
        name == "HEAD" -> "HEAD"
        else -> name
    }

    private fun resolveBase(spec: String): ObjectId {
        if (spec == "@") {
            return refs.resolve("HEAD")
                ?: throw IllegalArgumentException("unknown revision: $spec (HEAD is not resolvable)")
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
            throw IllegalArgumentException("ref $spec exists but cannot be resolved (dangling symbolic ref)")
        }

        if (spec.length in 4 until ObjectId.HEX_CHARS && spec.all(::isHex)) {
            val matches = objects.resolveAbbrev(spec)
            return when (matches.size) {
                0 -> throw IllegalArgumentException("unknown revision or path not in the working tree: $spec")
                1 -> matches.single()
                else -> throw AmbiguousObjectException(spec, matches)
            }
        }

        throw IllegalArgumentException("unknown revision or path not in the working tree: $spec")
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

    private fun peel(id: ObjectId, peel: String): ObjectId {
        return when (peel) {
            "" -> peelTags(id)
            // ^{object} only asserts that the object exists; tags stay tags.
            "object" -> {
                readType(id)
                id
            }
            "commit" -> {
                val peeled = peelTags(id)
                val type = readType(peeled)
                if (type != ObjectType.COMMIT) {
                    throw IllegalArgumentException("$id^{commit} is a ${type.label}, not a commit")
                }
                peeled
            }
            "tree" -> {
                val peeled = peelTags(id)
                when (val type = readType(peeled)) {
                    ObjectType.TREE -> peeled
                    ObjectType.COMMIT -> Commit.parse(objects.readRaw(peeled).data).tree
                    else -> throw IllegalArgumentException("$id^{tree} is a ${type.label}, not a tree or commit")
                }
            }
            "tag" -> {
                when (val type = readType(id)) {
                    ObjectType.TAG -> id
                    else -> throw IllegalArgumentException("$id^{tag} is a ${type.label}, not a tag")
                }
            }
            else -> throw IllegalArgumentException("unsupported peel syntax: ^{$peel}")
        }
    }

    private fun peelTags(id: ObjectId): ObjectId {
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

    private fun readType(id: ObjectId): ObjectType = objects.readRaw(id).type

    private fun isHex(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    companion object {
        private val PEELS = setOf("", "object", "commit", "tree", "tag")
        private const val MAX_TAG_DEPTH = 16
    }
}
