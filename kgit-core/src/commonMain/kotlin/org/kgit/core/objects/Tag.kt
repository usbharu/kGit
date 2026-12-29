package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder

/**
 * An annotated Git tag object.
 *
 * Header order is `object`, `type`, `tag`, optional `tagger`, then [extraHeaders],
 * a blank line, and the message. A tag created by [parse] keeps its original
 * payload and [encode] returns it verbatim, so non-UTF-8 messages and header
 * values survive a read/write round trip without changing the object id.
 *
 * @property objectId the tagged object.
 * @property objectType the tagged object's type.
 * @property tagName the tag name (normally the name under `refs/tags/`).
 * @property tagger optional tagger identity (some historical tags lack one).
 * @property messageBytes the raw tag message, which may be empty.
 * @property extraHeaders unknown headers preserved from parsing.
 */
class Tag(
    val objectId: ObjectId,
    val objectType: ObjectType,
    val tagName: String,
    val tagger: PersonIdent?,
    messageBytes: ByteArray,
    extraHeaders: List<Pair<String, String>> = emptyList()
) : GitObject {
    /** Immutable backing array; never exposed outside this module. */
    private val messageStorage: ByteArray = messageBytes.copyOf()

    /** Returns a defensive copy of the raw tag message bytes. */
    val messageBytes: ByteArray get() = messageStorage.copyOf()

    /** Lenient UTF-8 decoding of [messageBytes], for display. */
    val message: String get() = messageStorage.decodeToString()

    /** Unknown headers in serialization order, as an immutable copy. */
    val extraHeaders: List<Pair<String, String>> = extraHeaders.toList()

    /** Set by [parse] so [encode] can reproduce the original payload exactly. */
    private var rawPayload: ByteArray? = null

    /** Creates a tag from a UTF-8 [message]. */
    constructor(
        objectId: ObjectId,
        objectType: ObjectType,
        tagName: String,
        tagger: PersonIdent?,
        message: String,
        extraHeaders: List<Pair<String, String>> = emptyList()
    ) : this(
        objectId,
        objectType,
        tagName,
        tagger,
        message.encodeToByteArray(),
        extraHeaders
    )

    init {
        require(tagName.isNotEmpty()) { "tag name must not be empty" }
        require(tagName.none { it == '\n' || it == '\r' || it == '\u0000' }) {
            "invalid character in tag name"
        }
        for ((name, value) in this.extraHeaders) {
            require(name !in RESERVED_HEADERS) { "reserved tag header cannot be an extra header: $name" }
            ObjectHeaders.writeHeader(ByteArrayBuilder(), name, value)
        }
    }

    override val type: ObjectType
        get() = ObjectType.TAG

    override fun encode(): ByteArray {
        rawPayload?.let { return it.copyOf() }

        val builder = ByteArrayBuilder(128 + messageStorage.size)
        builder.writeAscii("object ")
        builder.writeAscii(objectId.name())
        builder.writeByte('\n'.code)
        ObjectHeaders.writeHeader(builder, "type", objectType.label)
        ObjectHeaders.writeHeader(builder, "tag", tagName)
        if (tagger != null) {
            ObjectHeaders.writeHeader(builder, "tagger", tagger.toGitString())
        }
        for ((name, value) in extraHeaders) {
            ObjectHeaders.writeHeader(builder, name, value)
        }
        ObjectHeaders.writeHeaderLinkage(builder, messageStorage)
        return builder.toByteArray()
    }

    override fun toString(): String =
        "Tag(object=$objectId, type=$objectType, tag=$tagName)"

    companion object {
        private val RESERVED_HEADERS = setOf("object", "type", "tag", "tagger")

        /**
         * Parses a raw tag payload.
         *
         * Header order is validated as `object`, `type`, `tag`, optional `tagger`,
         * then unknown headers. Values and the message are decoded leniently.
         */
        fun parse(payload: ByteArray): Tag {
            val block = ObjectHeaders.parse(payload)
            var objectId: ObjectId? = null
            var objectType: ObjectType? = null
            var tagName: String? = null
            var tagger: PersonIdent? = null
            val extras = ArrayList<Pair<String, String>>()

            // 0: object, 1: type, 2: tag, 3: tagger or extras, 4: extras after tagger.
            var state = 0
            for ((name, value) in block.headers) {
                when (name) {
                    "object" -> {
                        if (state != 0) {
                            throw IllegalArgumentException("object header must be first and appear exactly once")
                        }
                        objectId = ObjectId.fromString(value)
                        state = 1
                    }
                    "type" -> {
                        if (state != 1) {
                            throw IllegalArgumentException("type header must appear once, after object")
                        }
                        objectType = ObjectType.fromString(value)
                        state = 2
                    }
                    "tag" -> {
                        if (state != 2) {
                            throw IllegalArgumentException("tag header must appear once, after type")
                        }
                        tagName = value
                        state = 3
                    }
                    "tagger" -> {
                        if (state < 3) {
                            throw IllegalArgumentException(
                                "tagger header must appear after tag"
                            )
                        }
                        // Git accepts duplicate tagger lines and unknown
                        // headers before the tagger line; preserve the raw
                        // payload and expose the last tagger identity.
                        tagger = PersonIdent.parse(value)
                        state = 4
                    }
                    else -> {
                        if (state < 3) {
                            throw IllegalArgumentException(
                                "unexpected tag header '$name' before tag"
                            )
                        }
                        extras.add(name to value)
                        state = 4
                    }
                }
            }

            val tag = Tag(
                objectId = objectId ?: throw IllegalArgumentException("tag is missing the object header"),
                objectType = objectType ?: throw IllegalArgumentException("tag is missing the type header"),
                tagName = tagName ?: throw IllegalArgumentException("tag is missing the tag header"),
                tagger = tagger,
                messageBytes = block.messageBytes,
                extraHeaders = extras
            )
            tag.rawPayload = payload.copyOf()
            return tag
        }
    }
}
