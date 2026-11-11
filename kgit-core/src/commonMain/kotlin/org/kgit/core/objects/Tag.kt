package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder

/**
 * An annotated Git tag object.
 *
 * Header order is `object`, `type`, `tag`, optional `tagger`, then [extraHeaders],
 * a blank line, and the message.
 *
 * @property objectId the tagged object.
 * @property objectType the tagged object's type.
 * @property tagName the tag name (normally the name under `refs/tags/`).
 * @property tagger optional tagger identity (some historical tags lack one).
 * @property message the tag message, which may be empty. It is currently decoded as
 * UTF-8; other encodings are not transcoded.
 * @property extraHeaders unknown headers preserved from parsing.
 */
class Tag(
    val objectId: ObjectId,
    val objectType: ObjectType,
    val tagName: String,
    val tagger: PersonIdent?,
    val message: String,
    extraHeaders: List<Pair<String, String>> = emptyList()
) : GitObject {
    /** Unknown headers in serialization order, as an immutable copy. */
    val extraHeaders: List<Pair<String, String>> = extraHeaders.toList()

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
        val builder = ByteArrayBuilder(128 + message.length)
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
        ObjectHeaders.writeHeaderLinkage(builder, message)
        return builder.toByteArray()
    }

    override fun toString(): String =
        "Tag(object=$objectId, type=$objectType, tag=$tagName)"

    companion object {
        private val RESERVED_HEADERS = setOf("object", "type", "tag", "tagger")

        /** Parses a raw tag payload, preserving unknown headers. */
        fun parse(payload: ByteArray): Tag {
            val block = ObjectHeaders.parse(payload)
            var objectId: ObjectId? = null
            var objectType: ObjectType? = null
            var tagName: String? = null
            var tagger: PersonIdent? = null
            var taggerSeen = false
            val extras = ArrayList<Pair<String, String>>()

            for ((name, value) in block.headers) {
                when (name) {
                    "object" -> {
                        if (objectId != null) throw IllegalArgumentException("duplicate object header in tag")
                        objectId = ObjectId.fromString(value)
                    }
                    "type" -> {
                        if (objectType != null) throw IllegalArgumentException("duplicate type header in tag")
                        objectType = ObjectType.fromString(value)
                    }
                    "tag" -> {
                        if (tagName != null) throw IllegalArgumentException("duplicate tag header in tag")
                        tagName = value
                    }
                    "tagger" -> {
                        if (taggerSeen) throw IllegalArgumentException("duplicate tagger header in tag")
                        taggerSeen = true
                        tagger = PersonIdent.parse(value)
                    }
                    else -> extras.add(name to value)
                }
            }

            return Tag(
                objectId = objectId ?: throw IllegalArgumentException("tag is missing the object header"),
                objectType = objectType ?: throw IllegalArgumentException("tag is missing the type header"),
                tagName = tagName ?: throw IllegalArgumentException("tag is missing the tag header"),
                tagger = tagger,
                message = block.message,
                extraHeaders = extras
            )
        }
    }
}
