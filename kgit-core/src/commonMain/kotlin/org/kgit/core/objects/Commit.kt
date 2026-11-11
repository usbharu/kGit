package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder

/**
 * A Git commit object.
 *
 * Serialization writes the standard header order (`tree`, zero or more `parent`,
 * `author`, `committer`, optional `encoding`, then [extraHeaders]), a blank line,
 * and the message. Unknown headers such as `gpgsig` or `mergetag` are preserved in
 * [extraHeaders] and may contain continuation lines (newline followed by a space).
 *
 * @param tree the root tree.
 * @param parents parent commits in order; merge commits have more than one.
 * @param author the author identity.
 * @param committer the committer identity.
 * @param message the commit message, which may be empty.
 * @param encoding optional `encoding` header value, e.g. `UTF-8`. The header is
 * preserved, but message/header text is currently decoded as UTF-8 rather than being
 * transcoded according to this value.
 * @param extraHeaders additional unknown headers in serialization order.
 */
class Commit(
    val tree: ObjectId,
    parents: List<ObjectId>,
    val author: PersonIdent,
    val committer: PersonIdent,
    val message: String,
    val encoding: String? = null,
    extraHeaders: List<Pair<String, String>> = emptyList()
) : GitObject {
    /** Parent commits in order, as an immutable copy. */
    val parents: List<ObjectId> = parents.toList()

    /** Unknown headers in serialization order, as an immutable copy. */
    val extraHeaders: List<Pair<String, String>> = extraHeaders.toList()

    init {
        if (encoding != null) {
            require(encoding.isNotEmpty()) { "encoding must not be empty" }
            require(encoding.none { it == '\n' || it == '\r' || it == '\u0000' }) {
                "invalid character in encoding header"
            }
        }
        for ((name, value) in this.extraHeaders) {
            require(name !in RESERVED_HEADERS) { "reserved commit header cannot be an extra header: $name" }
            ObjectHeaders.writeHeader(ByteArrayBuilder(), name, value)
        }
    }

    override val type: ObjectType
        get() = ObjectType.COMMIT

    override fun encode(): ByteArray {
        val builder = ByteArrayBuilder(256 + message.length)
        builder.writeAscii("tree ")
        builder.writeAscii(tree.name())
        builder.writeByte('\n'.code)
        for (parent in parents) {
            builder.writeAscii("parent ")
            builder.writeAscii(parent.name())
            builder.writeByte('\n'.code)
        }
        ObjectHeaders.writeHeader(builder, "author", author.toGitString())
        ObjectHeaders.writeHeader(builder, "committer", committer.toGitString())
        if (encoding != null) {
            ObjectHeaders.writeHeader(builder, "encoding", encoding)
        }
        for ((name, value) in extraHeaders) {
            ObjectHeaders.writeHeader(builder, name, value)
        }
        ObjectHeaders.writeHeaderLinkage(builder, message)
        return builder.toByteArray()
    }

    override fun toString(): String =
        "Commit(tree=$tree, parents=$parents, author=$author, committer=$committer)"

    companion object {
        private val RESERVED_HEADERS = setOf("tree", "parent", "author", "committer", "encoding")

        /**
         * Parses a raw commit payload. Required headers (`tree`, `author`,
         * `committer`) must be present exactly once; parent order is preserved.
         */
        fun parse(payload: ByteArray): Commit {
            val block = ObjectHeaders.parse(payload)
            var tree: ObjectId? = null
            val parents = ArrayList<ObjectId>()
            var author: PersonIdent? = null
            var committer: PersonIdent? = null
            var encoding: String? = null
            val extras = ArrayList<Pair<String, String>>()

            for ((name, value) in block.headers) {
                when (name) {
                    "tree" -> {
                        if (tree != null) throw IllegalArgumentException("duplicate tree header in commit")
                        tree = ObjectId.fromString(value)
                    }
                    "parent" -> parents.add(ObjectId.fromString(value))
                    "author" -> {
                        if (author != null) throw IllegalArgumentException("duplicate author header in commit")
                        author = PersonIdent.parse(value)
                    }
                    "committer" -> {
                        if (committer != null) throw IllegalArgumentException("duplicate committer header in commit")
                        committer = PersonIdent.parse(value)
                    }
                    "encoding" -> {
                        if (encoding != null) throw IllegalArgumentException("duplicate encoding header in commit")
                        encoding = value
                    }
                    else -> extras.add(name to value)
                }
            }

            return Commit(
                tree = tree ?: throw IllegalArgumentException("commit is missing the tree header"),
                parents = parents,
                author = author ?: throw IllegalArgumentException("commit is missing the author header"),
                committer = committer ?: throw IllegalArgumentException("commit is missing the committer header"),
                message = block.message,
                encoding = encoding,
                extraHeaders = extras
            )
        }
    }
}
