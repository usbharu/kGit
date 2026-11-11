package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TagTest {
    private val target = ObjectId.fromString("1111111111111111111111111111111111111111")
    private val tagger = PersonIdent("Alice Ünïcode", "alice@example.com", 1_700_000_200, 0)
    private val message = "Tag ünïcode\n\n詳細\n"

    private fun payload(): ByteArray = buildString {
        append("object ${target.name()}\n")
        append("type commit\n")
        append("tag v1.0.0\n")
        append("tagger ${tagger.toGitString()}\n")
        append("custom-header value with spaces\n")
        append("\n")
        append(message)
    }.encodeToByteArray()

    @Test
    fun parsesAndReserializesAnnotatedTag() {
        val tag = Tag.parse(payload())
        assertEquals(target, tag.objectId)
        assertEquals(ObjectType.COMMIT, tag.objectType)
        assertEquals("v1.0.0", tag.tagName)
        assertEquals(tagger, tag.tagger)
        assertEquals(message, tag.message)
        assertEquals(listOf("custom-header" to "value with spaces"), tag.extraHeaders)
        assertContentEquals(payload(), tag.encode())
        assertEquals(ObjectType.TAG, tag.type)
    }

    @Test
    fun constructorRoundTrip() {
        val tag = Tag(
            objectId = target,
            objectType = ObjectType.COMMIT,
            tagName = "v1.0.0",
            tagger = tagger,
            message = message,
            extraHeaders = listOf("custom-header" to "value with spaces")
        )
        assertContentEquals(payload(), tag.encode())
        assertContentEquals(payload(), Tag.parse(tag.encode()).encode())
    }

    @Test
    fun preservesMultilineExtraHeaders() {
        val payload = buildString {
            append("object ${target.name()}\n")
            append("type commit\n")
            append("tag v1\n")
            append("tagger ${tagger.toGitString()}\n")
            append("multiline first line\n")
            append(" second line\n")
            append(" third line\n")
            append("\n")
            append("message\n")
        }.encodeToByteArray()
        val tag = Tag.parse(payload)
        assertEquals(listOf("multiline" to "first line\n second line\n third line"), tag.extraHeaders)
        assertContentEquals(payload, tag.encode())
    }

    @Test
    fun tagWithoutTaggerRoundTrips() {
        val payload = buildString {
            append("object ${target.name()}\n")
            append("type blob\n")
            append("tag lightweight\n")
            append("\n")
            append("message")
        }.encodeToByteArray()
        val tag = Tag.parse(payload)
        assertEquals(null, tag.tagger)
        assertEquals(ObjectType.BLOB, tag.objectType)
        assertContentEquals(payload, tag.encode())
    }

    @Test
    fun emptyMessageRoundTrips() {
        val tag = Tag(target, ObjectType.COMMIT, "v2", null, "")
        val encoded = tag.encode()
        assertEquals("", Tag.parse(encoded).message)
        assertContentEquals(encoded, Tag.parse(encoded).encode())
    }

    @Test
    fun rejectsMissingDuplicateOrMalformedHeaders() {
        val valid = payload().decodeToString()

        assertFailsWith<IllegalArgumentException> {
            Tag.parse(valid.replace("object ${target.name()}\n", "").encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(valid.replace("type commit\n", "").encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(valid.replace("tag v1.0.0\n", "").encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(("object ${target.name()}\n" + valid).encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(valid.replace("type commit", "type bogus").encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(valid.replace("tagger ${tagger.toGitString()}", "tagger invalid").encodeToByteArray())
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(
                buildString {
                    append("object ${target.name()}\n")
                    append("type commit\n")
                    append("tag v1\n")
                    append("tagger ${tagger.toGitString()}\n")
                    append("tagger ${tagger.toGitString()}\n")
                    append("\n")
                }.encodeToByteArray()
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse("object ${target.name()}\ntype commit\ntag v1\n".encodeToByteArray())
        }
    }

    @Test
    fun constructorValidatesTagNameAndExtraHeaders() {
        assertFailsWith<IllegalArgumentException> { Tag(target, ObjectType.COMMIT, "", null, "") }
        assertFailsWith<IllegalArgumentException> { Tag(target, ObjectType.COMMIT, "bad\nname", null, "") }
        assertFailsWith<IllegalArgumentException> {
            Tag(target, ObjectType.COMMIT, "v1", null, "", extraHeaders = listOf("object" to target.name()))
        }
    }
}
