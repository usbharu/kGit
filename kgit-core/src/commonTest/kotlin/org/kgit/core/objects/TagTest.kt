package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.util.ByteArrayBuilder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
            Tag.parse("object ${target.name()}\ntype commit\ntag v1".encodeToByteArray())
        }
    }

    @Test
    fun acceptsHeaderOnlyPayloadWithEmptyMessage() {
        val payload = "object ${target.name()}\ntype commit\ntag v1\n".encodeToByteArray()
        val tag = Tag.parse(payload)
        assertEquals("", tag.message)
        assertContentEquals(ByteArray(0), tag.messageBytes)
        assertContentEquals(payload, tag.encode())
    }

    @Test
    fun nonUtf8MessageAndHeaderValuesParseAndReencodeExactly() {
        val rawMessage = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), '\n'.code.toByte())
        val asciiTagger = PersonIdent("A", "a@example.com", 1_700_000_000, 0)
        val payload = ByteArrayBuilder().apply {
            writeAscii("object ${target.name()}\n")
            writeAscii("type commit\n")
            writeAscii("tag v")
            writeByte(0xFF)
            writeByte('\n'.code)
            writeAscii("tagger ${asciiTagger.toGitString()}\n")
            writeByte('\n'.code)
            write(rawMessage)
        }.toByteArray()

        val tag = Tag.parse(payload)
        assertContentEquals(payload, tag.encode())
        assertContentEquals(rawMessage, tag.messageBytes)
        assertTrue('\uFFFD' in tag.message)
        assertTrue('\uFFFD' in tag.tagName)
    }

    @Test
    fun rejectsHeadersOutOfGitCanonicalOrder() {
        fun payload(vararg headers: String): ByteArray =
            (headers.joinToString("") + "\nmessage").encodeToByteArray()

        val objectLine = "object ${target.name()}\n"
        val typeLine = "type commit\n"
        val tagLine = "tag v1\n"
        val taggerLine = "tagger ${tagger.toGitString()}\n"

        assertFailsWith<IllegalArgumentException> {
            Tag.parse(payload(typeLine, objectLine, tagLine))
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(payload(objectLine, tagLine, typeLine))
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(payload(objectLine, typeLine, taggerLine, tagLine))
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(payload(objectLine, typeLine, tagLine, "custom x\n", taggerLine))
        }
        assertFailsWith<IllegalArgumentException> {
            Tag.parse(payload(objectLine, typeLine, tagLine, "custom x\n", "object ${target.name()}\n"))
        }
    }

    @Test
    fun mutatingReturnedMessageBytesCannotChangeAParsedTag() {
        val payload = payload()
        val tag = Tag.parse(payload)
        val encodedBefore = tag.encode()
        val messageBefore = tag.message

        tag.messageBytes[0] = 'X'.code.toByte()

        assertEquals(messageBefore, tag.message)
        assertContentEquals(encodedBefore, tag.encode())
        assertContentEquals(payload, tag.encode())
    }

    @Test
    fun mutatingInputAndReturnedMessageBytesCannotChangeAConstructedTag() {
        val input = "hello\n".encodeToByteArray()
        val tag = Tag(target, ObjectType.COMMIT, "v1", tagger, input)
        val encodedBefore = tag.encode()
        input[0] = 'X'.code.toByte()

        tag.messageBytes[0] = 'X'.code.toByte()

        assertEquals("hello\n", tag.message)
        assertContentEquals(encodedBefore, tag.encode())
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
