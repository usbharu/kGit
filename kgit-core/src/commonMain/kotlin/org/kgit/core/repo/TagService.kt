package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.util.GitDate
import org.kgit.core.util.WildMatch

/** Thrown when creating a tag whose ref already exists without `-f`. */
class TagAlreadyExistsException(message: String) : RuntimeException(message)

/** Thrown when deleting a tag that does not exist. */
class TagNotFoundException(message: String) : RuntimeException(message)

/** One tag ref shown by `tag`/`tag -l`. */
data class TagInfo(
    val name: String,
    val refName: String,
    val objectId: ObjectId
)

/** Observable result of creating or force-updating a tag. */
data class TagWriteResult(
    val name: String,
    /** The object the ref now points at (the tag object for annotated tags). */
    val refObjectId: ObjectId,
    /** The tagged object id for annotated tags, or the ref target for lightweight tags. */
    val targetId: ObjectId,
    val previousId: ObjectId?,
    val forced: Boolean,
    val warnings: List<String> = emptyList()
)

/**
 * Lightweight and annotated tag creation, listing and deletion.
 *
 * Annotated tag objects use the same header/order and message cleanup as Git, so
 * a tag created with fixed identities, dates and message has the same object id
 * as `git tag -a`. Lightweight tags accept any existing object, matching Git's
 * behaviour (including tags of blobs and trees).
 */
class TagService(private val repository: Repository) {
    private val refs = repository.refDatabase
    private val objects = repository.objectDatabase

    /** Lists tags sorted by short name, optionally filtered with a wildcard. */
    fun list(pattern: String? = null): List<TagInfo> {
        val result = ArrayList<TagInfo>()
        for (ref in refs.list("refs/tags/")) {
            val id = refs.resolve(ref.name) ?: continue
            val name = ref.name.removePrefix("refs/tags/")
            if (pattern != null && !WildMatch.matches(pattern, name)) continue
            result.add(TagInfo(name, ref.name, id))
        }
        return result.sortedWith { left, right -> compareNames(left.name, right.name) }
    }

    /** Creates or force-updates a lightweight tag at [target]. */
    fun createLightweight(
        name: String,
        target: ObjectId,
        force: Boolean = false,
        ident: PersonIdent = DEFAULT_IDENT
    ): TagWriteResult {
        validateName(name)
        objects.readRaw(target)
        return createRef(name, target, target, force, ident)
    }

    /**
     * Creates or force-updates an annotated tag.
     *
     * [messageBytes] is cleaned with Git's default whitespace rules unless
     * [cleanupMessage] is false; this reproduces `git tag -a -m`/`-F` ids.
     */
    fun createAnnotated(
        name: String,
        target: ObjectId,
        messageBytes: ByteArray,
        tagger: PersonIdent,
        force: Boolean = false,
        cleanupMessage: Boolean = true,
        ident: PersonIdent = tagger
    ): TagWriteResult {
        validateName(name)
        val targetRaw = objects.readRaw(target)
        val message = if (cleanupMessage) {
            CommitMessage.cleanupWhitespace(messageBytes)
        } else {
            messageBytes.copyOf()
        }
        val tag = Tag(
            objectId = target,
            objectType = targetRaw.type,
            tagName = name,
            tagger = tagger,
            messageBytes = message
        )
        val tagId = objects.insert(ObjectType.TAG, tag.encode())
        return createRef(name, tagId, target, force, ident)
    }

    /** Deletes a tag and returns the object id it pointed at. */
    fun delete(name: String): ObjectId {
        val refName = "refs/tags/$name"
        val id = refs.resolve(refName)
            ?: throw TagNotFoundException("tag '$name' not found")
        refs.delete(refName, id)
        return id
    }

    private fun createRef(
        name: String,
        refObjectId: ObjectId,
        targetId: ObjectId,
        force: Boolean,
        ident: PersonIdent
    ): TagWriteResult {
        val refName = "refs/tags/$name"
        val previous = refs.resolve(refName)
        if (previous != null && !force) {
            throw TagAlreadyExistsException("tag '$name' already exists")
        }
        refs.update(refName, refObjectId, previous ?: ObjectId.ZERO)
        val warnings = ArrayList<String>()
        try {
            ReflogWriter(repository.gitDir, repository.config).append(
                refName,
                previous ?: ObjectId.ZERO,
                refObjectId,
                ident,
                tagReflogMessage(targetId)
            )
        } catch (exception: Throwable) {
            warnings.add(
                "unable to update reflog for $refName: " +
                    (exception.message ?: exception::class.simpleName ?: "unknown error")
            )
        }
        return TagWriteResult(
            name = name,
            refObjectId = refObjectId,
            targetId = targetId,
            previousId = previous,
            forced = previous != null,
            warnings = warnings
        )
    }

    /**
     * Builds Git's `tag: tagging ...` reflog message. A commit target adds its
     * abbreviated id, subject and short date, matching `git tag`.
     *
     * Git renders the short date in UTC (the committer epoch formatted with
     * offset zero), independent of the commit's timezone offset and the
     * process `TZ`, so a JST commit just after midnight uses the previous UTC
     * date.
     */
    private fun tagReflogMessage(targetId: ObjectId): String {
        val short = abbreviate(targetId)
        val raw = try {
            objects.readRaw(targetId)
        } catch (_: Exception) {
            return "tag: tagging $short"
        }
        if (raw.type != ObjectType.COMMIT) return "tag: tagging $short"
        val commit = Commit.parse(raw.data)
        val subject = CommitMessage.subject(commit.messageBytes)
        val date = GitDate.formatIso(commit.committer.whenSeconds, 0).take(10)
        return "tag: tagging $short ($subject, $date)"
    }

    private fun abbreviate(id: ObjectId): String {
        var length = 7
        while (length < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, length)
            if (objects.resolveAbbrev(prefix).size <= 1) return prefix
            length++
        }
        return id.name()
    }

    private fun validateName(name: String) {
        if (name.isEmpty() || name == "HEAD" || !refs.isValidRefName("refs/tags/$name")) {
            throw IllegalArgumentException("'$name' is not a valid tag name.")
        }
    }

    private fun compareNames(left: String, right: String): Int {
        val a = left.encodeToByteArray()
        val b = right.encodeToByteArray()
        val common = minOf(a.size, b.size)
        var index = 0
        while (index < common) {
            val difference = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
            if (difference != 0) return difference
            index++
        }
        return a.size - b.size
    }

    private companion object {
        val DEFAULT_IDENT = PersonIdent("kGit", "kgit@localhost", 0, 0)
    }
}
