package org.kgit.core.objects

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
        val commit = Commit.parse(payload)

        assertEquals(treeId, commit.tree)
        assertEquals(listOf(parent1, parent2), commit.parents)
        assertEquals(author, commit.author)
        assertEquals(committer, commit.committer)
        assertEquals("UTF-8", commit.encoding)
        assertEquals(message, commit.message)
        assertEquals(listOf("gpgsig" to gpgsigValue), commit.extraHeaders)

        assertContentEquals(payload, commit.encode())
        assertEquals(ObjectType.COMMIT, commit.type)
    }

    @Test
    fun constructorProducesTheSamePayloadAsParsing() {
        val commit = Commit(
            tree = treeId,
            parents = listOf(parent1, parent2),
            author = author,
            committer = committer,
            message = message,
            encoding = "UTF-8",
            extraHeaders = listOf("gpgsig" to gpgsigValue)
        )
        assertContentEquals(realWorldPayload(), commit.encode())
        assertContentEquals(realWorldPayload(), Commit.parse(commit.encode()).encode())
    }

    @Test
    fun emptyMessageEndsWithBlankLineAndRoundTrips() {
        val commit = Commit(treeId, emptyList(), author, committer, "")
        val encoded = commit.encode()
        val text = encoded.decodeToString()
        assertEquals(true, text.endsWith("\n\n"), "commit with empty message must end with a blank line")
        assertEquals("", Commit.parse(encoded).message)
        assertContentEquals(encoded, Commit.parse(encoded).encode())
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

        val commit = Commit.parse(payload)
        assertEquals(listOf(parent2, parent1), commit.parents)
        assertEquals(listOf("mergetag" to "object ${parent1.name()}\n type commit\n tag v1"), commit.extraHeaders)
        assertContentEquals(payload, commit.encode())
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
        val commit = Commit.parse(payload)
        assertEquals(null, commit.encoding)
        assertEquals(emptyList(), commit.extraHeaders)
        assertContentEquals(payload, commit.encode())
    }

    @Test
    fun rejectsMissingOrDuplicateRequiredHeaders() {
        val valid = realWorldPayload()
        val text = valid.decodeToString()

        val withoutTree = text.replace("tree ${treeId.name()}\n", "")
        assertFailsWith<IllegalArgumentException> { Commit.parse(withoutTree.encodeToByteArray()) }

        val withoutAuthor = text.replace("author ${author.toGitString()}\n", "")
        assertFailsWith<IllegalArgumentException> { Commit.parse(withoutAuthor.encodeToByteArray()) }

        val withoutCommitter = text.replace("committer ${committer.toGitString()}\n", "")
        assertFailsWith<IllegalArgumentException> { Commit.parse(withoutCommitter.encodeToByteArray()) }

        val duplicateTree = "tree ${treeId.name()}\n" + text
        assertFailsWith<IllegalArgumentException> { Commit.parse(duplicateTree.encodeToByteArray()) }

        val duplicateAuthor = "author ${author.toGitString()}\n" + text
        assertFailsWith<IllegalArgumentException> { Commit.parse(duplicateAuthor.encodeToByteArray()) }
    }

    @Test
    fun rejectsMalformedHeadersAndIdentities() {
        assertFailsWith<IllegalArgumentException> {
            Commit.parse("tree ${treeId.name()}\n".encodeToByteArray()) // no blank line
        }
        assertFailsWith<IllegalArgumentException> {
            Commit.parse(
                buildString {
                    append("tree ${treeId.name()}\n")
                    append("author ${author.toGitString()}\n")
                    append("committer ${committer.toGitString()}\n")
                    append("bogus\n")
                    append("\n")
                }.encodeToByteArray()
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Commit.parse(
                " continuation at start\ntree ${treeId.name()}\n\nmessage".encodeToByteArray()
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Commit.parse(
                buildString {
                    append("tree ${treeId.name()}\n")
                    append("author ${author.toGitString()}\n")
                    append("committer Bob <bob@example.com> 0 +9999\n")
                    append("\n")
                }.encodeToByteArray()
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Commit.parse(
                buildString {
                    append("tree ${treeId.name()}\n")
                    append("parent not-an-object-id\n")
                    append("author ${author.toGitString()}\n")
                    append("committer ${committer.toGitString()}\n")
                    append("\n")
                }.encodeToByteArray()
            )
        }
        assertFailsWith<IllegalArgumentException> {
            Commit.parse(
                buildString {
                    append("tree ${treeId.name()}\n")
                    append("author ${author.toGitString()}\n")
                    append("committer ${committer.toGitString()}\n")
                    append("encoding:\n")
                    append("\n")
                }.encodeToByteArray()
            )
        }
    }

    @Test
    fun constructorRejectsInvalidExtraHeaders() {
        assertFailsWith<IllegalArgumentException> {
            Commit(treeId, emptyList(), author, committer, "", extraHeaders = listOf("tree" to treeId.name()))
        }
        assertFailsWith<IllegalArgumentException> {
            Commit(treeId, emptyList(), author, committer, "", extraHeaders = listOf("x" to "a\nb"))
        }
        assertFailsWith<IllegalArgumentException> {
            Commit(treeId, emptyList(), author, committer, "", extraHeaders = listOf("bad name" to "v"))
        }
    }
}
