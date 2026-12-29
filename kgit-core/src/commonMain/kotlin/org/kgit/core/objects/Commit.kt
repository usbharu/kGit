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
 * Git does not require object payload text to be UTF-8. [message] is a lenient
 * decoding for display; [messageBytes] is the canonical message content. A commit
 * created by [parse] keeps its original payload and [encode] returns it verbatim,
 * so reading and re-serializing never changes the object id.
 *
 * @param tree the root tree.
 * @param parents parent commits in order; merge commits have more than one.
 * @param author the author identity.
 * @param committer the committer identity.
 * @param messageBytes the raw commit message, which may be empty.
 * @param encoding optional `encoding` header value, e.g. `UTF-8`. The header is
 * preserved, but message/header text is currently decoded leniently as UTF-8
 * rather than being transcoded according to this value.
 * @param extraHeaders additional unknown headers in serialization order.
 */
class Commit(
    val tree: ObjectId,
    parents: List<ObjectId>,
    val author: PersonIdent,
    val committer: PersonIdent,
    messageBytes: ByteArray,
    val encoding: String? = null,
    extraHeaders: List<Pair<String, String>> = emptyList()
) : GitObject {
    /** Immutable backing array; never exposed outside this module. */
    private val messageStorage: ByteArray = messageBytes.copyOf()

    /** Returns a defensive copy of the raw commit message bytes. */
    val messageBytes: ByteArray get() = messageStorage.copyOf()

    /** Lenient UTF-8 decoding of [messageBytes], for display. */
    val message: String get() = messageStorage.decodeToString()

    /** Parent commits in order, as an immutable copy. */
    val parents: List<ObjectId> = parents.toList()

    /** Unknown headers in serialization order, as an immutable copy. */
    val extraHeaders: List<Pair<String, String>> = extraHeaders.toList()

    /** Set by [parse] so [encode] can reproduce the original payload exactly. */
    private var rawPayload: ByteArray? = null

    /** Creates a commit from a UTF-8 [message]. */
    constructor(
        tree: ObjectId,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        message: String,
        encoding: String? = null,
        extraHeaders: List<Pair<String, String>> = emptyList()
    ) : this(
        tree,
        parents,
        author,
        committer,
        message.encodeToByteArray(),
        encoding,
        extraHeaders
    )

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
        rawPayload?.let { return it.copyOf() }

        val builder = ByteArrayBuilder(256 + messageStorage.size)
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
        ObjectHeaders.writeHeaderLinkage(builder, messageStorage)
        return builder.toByteArray()
    }

    override fun toString(): String =
        "Commit(tree=$tree, parents=$parents, author=$author, committer=$committer)"

    companion object {
        private val RESERVED_HEADERS = setOf("tree", "parent", "author", "committer", "encoding")

        /**
         * Parses a raw commit payload.
         *
         * Git's canonical order is enforced: exactly one `tree`, then zero or more
         * `parent`, then `author`, then `committer`, then optional `encoding` and
         * unknown headers. Header values and the message are decoded leniently so
         * valid non-UTF-8 objects remain readable.
         */
        fun parse(payload: ByteArray): Commit {
            val block = ObjectHeaders.parse(payload)
            var tree: ObjectId? = null
            val parents = ArrayList<ObjectId>()
            var author: PersonIdent? = null
            var committer: PersonIdent? = null
            var encoding: String? = null
            val extras = ArrayList<Pair<String, String>>()

            // 0: tree, 1: parents/author, 2: committer, 3: encoding/extras.
            var state = 0
            for ((name, value) in block.headers) {
                when (name) {
                    "tree" -> {
                        if (state != 0) {
                            throw IllegalArgumentException("tree header must be first and appear exactly once")
                        }
                        tree = ObjectId.fromString(value)
                        state = 1
                    }
                    "parent" -> {
                        if (state != 1) {
                            throw IllegalArgumentException("parent header must appear after tree and before author")
                        }
                        parents.add(ObjectId.fromString(value))
                    }
                    "author" -> {
                        if (state != 1) {
                            throw IllegalArgumentException("author header must appear once, after parents")
                        }
                        author = PersonIdent.parse(value)
                        state = 2
                    }
                    "committer" -> {
                        if (state != 2) {
                            throw IllegalArgumentException("committer header must appear once, after author")
                        }
                        committer = PersonIdent.parse(value)
                        state = 3
                    }
                    "encoding" -> {
                        if (state != 3) {
                            throw IllegalArgumentException("encoding header must appear after committer")
                        }
                        // Git accepts repeated encoding headers and keeps
                        // reading; the raw payload preserves every line and
                        // the last value is exposed to callers.
                        encoding = value
                    }
                    else -> {
                        if (state != 3) {
                            throw IllegalArgumentException(
                                "unexpected commit header '$name' before committer"
                            )
                        }
                        extras.add(name to value)
                    }
                }
            }

            val commit = Commit(
                tree = tree ?: throw IllegalArgumentException("commit is missing the tree header"),
                parents = parents,
                author = author ?: throw IllegalArgumentException("commit is missing the author header"),
                committer = committer ?: throw IllegalArgumentException("commit is missing the committer header"),
                messageBytes = block.messageBytes,
                encoding = encoding,
                extraHeaders = extras
            )
            commit.rawPayload = payload.copyOf()
            return commit
        }
    }
}
