package org.kgit.core.objects

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.ByteArrayBuilder

@MutationTest
class CommitTest {
    private val treeId = ObjectId.fromString("ce013625030ba8dba906f756967f9e9ca394464a")
    private val parent1 = ObjectId.fromString("1111111111111111111111111111111111111111")
    private val parent2 = ObjectId.fromString("2222222222222222222222222222222222222222")
    private val author = PersonIdent("Alice Ünïcode", "alice@example.com", 1_700_000_000, 540)
    private val committer = PersonIdent("Bob Builder", "bob@example.com", 1_700_000_100, -330)

    private val gpgsigValue = "-----BEGIN PGP SIGNATURE-----\n" +
        " \n" +
        " iQIzBAABCAAdFiEEexampleexampleexampleexampleexample\n" +
        " =abcd\n" +
        " -----END PGP SIGNATURE-----"

    private val message = "Ünïcode 件名\n\n本文です。\n"

    private fun realWorldPayload(): ByteArray = buildString {
        append("tree ${treeId.name()}\n")
        append("parent ${parent1.name()}\n")
        append("parent ${parent2.name()}\n")
        append("author ${author.toGitString()}\n")
        append("committer ${committer.toGitString()}\n")
        append("encoding UTF-8\n")
        append("gpgsig $gpgsigValue\n")
        append("\n")
        append(message)
    }.encodeToByteArray()

    @Test
    fun parsesGitStyleCommitWithUnicodeAndMultilineHeader() {
        val payload = realWorldPayload()
        val commit = runUnderTest { Commit.parse(payload) }

        assertEquals(treeId, commit.tree)
        assertEquals(listOf(parent1, parent2), commit.parents)
        assertEquals(author, commit.author)
        assertEquals(committer, commit.committer)
        assertEquals("UTF-8", commit.encoding)
        assertEquals(message, commit.message)
        assertEquals(listOf("gpgsig" to gpgsigValue), commit.extraHeaders)

        assertContentEquals(payload, runUnderTest { commit.encode() })
        assertEquals(ObjectType.COMMIT, commit.type)
    }

    @Test
    fun constructorProducesTheSamePayloadAsParsing() {
        val commit = runUnderTest {
            Commit(
                tree = treeId,
                parents = listOf(parent1, parent2),
                author = author,
                committer = committer,
                message = message,
                encoding = "UTF-8",
                extraHeaders = listOf("gpgsig" to gpgsigValue)
            )
        }
        assertContentEquals(realWorldPayload(), runUnderTest { commit.encode() })
        assertContentEquals(
            realWorldPayload(),
            runUnderTest { Commit.parse(commit.encode()).encode() }
        )
    }

    @Test
    fun emptyMessageEndsWithBlankLineAndRoundTrips() {
        val commit = Commit(treeId, emptyList(), author, committer, "")
        val encoded = runUnderTest { commit.encode() }
        val text = encoded.decodeToString()
        assertEquals(true, text.endsWith("\n\n"), "commit with empty message must end with a blank line")
        assertEquals("", runUnderTest { Commit.parse(encoded).message })
        assertContentEquals(encoded, runUnderTest { Commit.parse(encoded).encode() })
    }

    @Test
    fun parentOrderAndUnknownHeaderOrderArePreserved() {
        val payload = buildString {
            append("tree ${treeId.name()}\n")
            append("parent ${parent2.name()}\n")
            append("parent ${parent1.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
            append("mergetag object ${parent1.name()}\n")
            append(" type commit\n")
            append(" tag v1\n")
            append("\n")
            append("merge message")
        }.encodeToByteArray()

        val commit = runUnderTest { Commit.parse(payload) }
        assertEquals(listOf(parent2, parent1), commit.parents)
        assertEquals(listOf("mergetag" to "object ${parent1.name()}\n type commit\n tag v1"), commit.extraHeaders)
        assertContentEquals(payload, runUnderTest { commit.encode() })
    }

    @Test
    fun acceptsCommitWithoutEncodingOrExtraHeaders() {
        val payload = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
            append("\n")
            append("plain")
        }.encodeToByteArray()
        val commit = runUnderTest { Commit.parse(payload) }
        assertEquals(null, commit.encoding)
        assertEquals(emptyList(), commit.extraHeaders)
        assertContentEquals(payload, runUnderTest { commit.encode() })
    }

    @Test
    fun acceptsHeaderOnlyPayloadWithEmptyMessage() {
        val payload = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
        }.encodeToByteArray()

        val commit = runUnderTest { Commit.parse(payload) }
        assertEquals("", commit.message)
        assertContentEquals(ByteArray(0), commit.messageBytes)
        assertContentEquals(payload, runUnderTest { commit.encode() })
    }

    @Test
    fun rejectsHeaderOnlyPayloadWithoutFinalNewline() {
        val payload = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}")
        }.encodeToByteArray()
        assertFailsWith<IllegalArgumentException> { runUnderTest { Commit.parse(payload) } }
    }

    @Test
    fun rejectsMissingOrDuplicateRequiredHeaders() {
        val valid = realWorldPayload()
        val text = valid.decodeToString()

        val withoutTree = text.replace("tree ${treeId.name()}\n", "")
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(withoutTree.encodeToByteArray()) }
        }

        val withoutAuthor = text.replace("author ${author.toGitString()}\n", "")
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(withoutAuthor.encodeToByteArray()) }
        }

        val withoutCommitter = text.replace("committer ${committer.toGitString()}\n", "")
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(withoutCommitter.encodeToByteArray()) }
        }

        val duplicateTree = "tree ${treeId.name()}\n" + text
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(duplicateTree.encodeToByteArray()) }
        }

        val duplicateAuthor = "author ${author.toGitString()}\n" + text
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(duplicateAuthor.encodeToByteArray()) }
        }
    }

    @Test
    fun rejectsMalformedHeadersAndIdentities() {
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse("tree ${treeId.name()}\n".encodeToByteArray()) } // no blank line
        }
        val bogusHeader = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
            append("bogus\n")
            append("\n")
        }.encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(bogusHeader) }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                Commit.parse(
                    " continuation at start\ntree ${treeId.name()}\n\nmessage".encodeToByteArray()
                )
            }
        }
        val invalidTimezone = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer Bob <bob@example.com> 0 +9999\n")
            append("\n")
        }.encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(invalidTimezone) }
        }
        val invalidParent = buildString {
            append("tree ${treeId.name()}\n")
            append("parent not-an-object-id\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
            append("\n")
        }.encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(invalidParent) }
        }
        val invalidEncoding = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
            append("encoding:\n")
            append("\n")
        }.encodeToByteArray()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(invalidEncoding) }
        }
    }

    @Test
    fun nonUtf8MessageAndHeaderValuesParseAndReencodeExactly() {
        val rawMessage = byteArrayOf(
            'o'.code.toByte(),
            'k'.code.toByte(),
            ' '.code.toByte(),
            0xFF.toByte(),
            0xFE.toByte(),
            '\n'.code.toByte()
        )
        val asciiIdentity = PersonIdent("A", "a@example.com", 1_700_000_000, 0)
        val payload = ByteArrayBuilder().apply {
            writeAscii("tree ${treeId.name()}\n")
            writeAscii("author ${asciiIdentity.toGitString()}\n")
            writeAscii("committer ${asciiIdentity.toGitString()}\n")
            writeAscii("custom ")
            writeByte(0xFF)
            writeByte('\n'.code)
            writeByte('\n'.code)
            write(rawMessage)
        }.toByteArray()

        val commit = runUnderTest { Commit.parse(payload) }
        assertContentEquals(payload, runUnderTest { commit.encode() })
        assertContentEquals(rawMessage, commit.messageBytes)
        assertTrue('\uFFFD' in commit.message)
        assertEquals("commit", commit.type.label)
        assertEquals(commit.tree, treeId)
        assertContentEquals(payload, runUnderTest { Commit.parse(commit.encode()).encode() })
    }

    @Test
    fun acceptsDuplicateEncodingAndPreservesRawPayload() {
        val payload = buildString {
            append("tree ${treeId.name()}\n")
            append("author ${author.toGitString()}\n")
            append("committer ${committer.toGitString()}\n")
            append("encoding UTF-8\n")
            append("encoding ISO-8859-1\n")
            append("\n")
            append("message\n")
        }.encodeToByteArray()

        val commit = runUnderTest { Commit.parse(payload) }
        assertEquals("ISO-8859-1", commit.encoding)
        assertEquals("message\n", commit.message)
        assertContentEquals(payload, runUnderTest { commit.encode() })
    }

    @Test
    fun rejectsHeadersOutOfGitCanonicalOrder() {
        fun payload(vararg headers: String): ByteArray =
            (headers.joinToString("") + "\nmessage").encodeToByteArray()

        val treeLine = "tree ${treeId.name()}\n"
        val authorLine = "author ${author.toGitString()}\n"
        val committerLine = "committer ${committer.toGitString()}\n"

        // Unknown header before the committer.
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(payload(treeLine, authorLine, "gpgsig x\n", committerLine)) }
        }
        // committer before author.
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(payload(treeLine, committerLine, authorLine)) }
        }
        // parent after author.
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(payload(treeLine, authorLine, "parent ${parent1.name()}\n", committerLine)) }
        }
        // encoding before committer.
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(payload(treeLine, authorLine, "encoding UTF-8\n", committerLine)) }
        }
        // duplicate tree after the first header.
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { Commit.parse(payload(treeLine, treeLine, authorLine, committerLine)) }
        }
    }

    @Test
    fun mutatingReturnedMessageBytesCannotChangeAParsedCommit() {
        val payload = realWorldPayload()
        val commit = Commit.parse(payload)
        val encodedBefore = commit.encode()
        val messageBefore = commit.message

        runUnderTest { commit.messageBytes[0] = 'X'.code.toByte() }

        assertEquals(messageBefore, commit.message)
        assertContentEquals(encodedBefore, commit.encode())
        assertContentEquals(payload, commit.encode())
    }

    @Test
    fun mutatingInputAndReturnedMessageBytesCannotChangeAConstructedCommit() {
        val input = "hello\n".encodeToByteArray()
        val commit = runUnderTest { Commit(treeId, emptyList(), author, committer, input) }
        val encodedBefore = commit.encode()
        input[0] = 'X'.code.toByte()

        runUnderTest { commit.messageBytes[0] = 'X'.code.toByte() }

        assertEquals("hello\n", commit.message)
        assertContentEquals(encodedBefore, commit.encode())
    }

    @Test
    fun constructorRejectsInvalidExtraHeaders() {
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                Commit(treeId, emptyList(), author, committer, "", extraHeaders = listOf("tree" to treeId.name()))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                Commit(treeId, emptyList(), author, committer, "", extraHeaders = listOf("x" to "a\nb"))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                Commit(treeId, emptyList(), author, committer, "", extraHeaders = listOf("bad name" to "v"))
            }
        }
    }
}
