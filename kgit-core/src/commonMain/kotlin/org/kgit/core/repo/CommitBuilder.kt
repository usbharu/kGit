package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.util.ByteArrayBuilder

/**
 * Creates and stores commit objects.
 *
 * The tree and every parent are validated against the object database before
 * the commit is written, so callers cannot accidentally create a commit that
 * points at a blob or tag instead of a tree/commit.
 */
class CommitBuilder(private val objects: ObjectDatabase) {
    /** Writes a commit and returns its object id. */
    fun createCommit(
        tree: ObjectId,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray,
        encoding: String? = null,
        extraHeaders: List<Pair<String, String>> = emptyList()
    ): ObjectId {
        requireObjectType(tree, ObjectType.TREE, "tree")
        for (parent in parents) {
            requireObjectType(parent, ObjectType.COMMIT, "parent")
        }
        return objects.insert(
            Commit(
                tree = tree,
                parents = parents,
                author = author,
                committer = committer,
                messageBytes = messageBytes,
                encoding = encoding,
                extraHeaders = extraHeaders
            )
        )
    }

    /** Alias for [createCommit] for callers that prefer write-style naming. */
    fun writeCommit(
        tree: ObjectId,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray
    ): ObjectId = createCommit(tree, parents, author, committer, messageBytes)

    /** Alias for [createCommit]. */
    fun build(
        tree: ObjectId,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray
    ): ObjectId = createCommit(tree, parents, author, committer, messageBytes)

    /** Alias for [createCommit]. */
    fun commit(
        tree: ObjectId,
        parents: List<ObjectId>,
        author: PersonIdent,
        committer: PersonIdent,
        messageBytes: ByteArray
    ): ObjectId = createCommit(tree, parents, author, committer, messageBytes)

    private fun requireObjectType(id: ObjectId, expected: ObjectType, role: String) {
        val raw = objects.readRaw(id)
        if (raw.type != expected) {
            throw IllegalArgumentException(
                "$role ${id.name()} is a ${raw.type.label}, not a ${expected.label}"
            )
        }
    }
}

/**
 * Git-compatible commit message assembly.
 *
 * `git commit-tree` appends each `-m` / `-F` argument as a paragraph. A `-m`
 * value is terminated with a newline when it does not already end with one,
 * while `-F` content is used verbatim when it is the last argument. Each later
 * argument is preceded by one newline, so a part that already ends in a newline
 * is separated by a blank line and one that does not is separated by a single
 * line break. These rules reproduce git's object ids for the cases exercised by
 * the interop tests.
 */
object CommitMessage {
    /** One message source, in command-line order. */
    class Input(val content: ByteArray, val completeLine: Boolean)

    /** Builds a `-m` input (a line is completed when missing). */
    fun message(text: String): Input = Input(text.encodeToByteArray(), completeLine = true)

    /** Builds a `-F` input (content is kept verbatim unless followed by more). */
    fun fileContent(bytes: ByteArray): Input = Input(bytes, completeLine = false)

    /** Joins inputs using git commit-tree's paragraph rules. */
    fun compose(inputs: List<Input>): ByteArray {
        val builder = ByteArrayBuilder()
        for (input in inputs) {
            if (builder.size > 0) {
                // Git appends one newline before each later input. When the
                // previous part already ends in a newline this creates a blank
                // separator line; when it does not (typically -F without a
                // final newline) the newline only terminates that part.
                builder.writeByte('\n'.code)
            }
            builder.write(input.content)
            if (input.completeLine &&
                builder.size > 0 &&
                builder[builder.size - 1] != '\n'.code.toByte()
            ) {
                builder.writeByte('\n'.code)
            }
        }
        return builder.toByteArray()
    }

    /** Convenience for the common all-`-m` case. */
    fun fromMessages(messages: List<String>): ByteArray =
        compose(messages.map(::message))

    /**
     * Applies Git's default `whitespace` cleanup used by `git commit`:
     * strip trailing whitespace from every line, collapse runs of blank lines,
     * and remove leading/trailing blank lines while keeping a final newline.
     */
    fun cleanupWhitespace(content: ByteArray): ByteArray {
        val lines = ArrayList<ByteArray>()
        var start = 0
        var index = 0
        while (index <= content.size) {
            if (index == content.size || content[index] == '\n'.code.toByte()) {
                var end = index
                while (end > start &&
                    (content[end - 1] == ' '.code.toByte() ||
                        content[end - 1] == '\t'.code.toByte() ||
                        content[end - 1] == '\r'.code.toByte())
                ) {
                    end--
                }
                lines.add(content.copyOfRange(start, end))
                start = index + 1
            }
            index++
        }
        if (lines.isNotEmpty() && lines.last().isEmpty() && content.isNotEmpty() &&
            content.last() == '\n'.code.toByte()
        ) {
            lines.removeAt(lines.lastIndex)
        }

        val cleaned = ArrayList<ByteArray>()
        var pendingBlank = false
        for (line in lines) {
            if (line.isEmpty()) {
                if (cleaned.isNotEmpty()) pendingBlank = true
                continue
            }
            if (pendingBlank) {
                cleaned.add(ByteArray(0))
                pendingBlank = false
            }
            cleaned.add(line)
        }
        if (cleaned.isEmpty()) return ByteArray(0)

        val builder = ByteArrayBuilder()
        for (line in cleaned) {
            builder.write(line)
            builder.writeByte('\n'.code)
        }
        return builder.toByteArray()
    }

    /** Returns Git's one-line subject: the first paragraph with whitespace folded. */
    fun subject(message: String): String {
        val parts = ArrayList<String>()
        for (line in message.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                if (parts.isNotEmpty()) break
                continue
            }
            parts.add(trimmed)
        }
        return parts.joinToString(" ")
    }

    /** Byte-oriented overload for arbitrary commit payloads. */
    fun subject(messageBytes: ByteArray): String = subject(messageBytes.decodeToString())

    /** The first non-empty line, as Git uses for reflog summaries. */
    fun firstLine(message: String): String =
        message.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    /** Byte-oriented overload for arbitrary commit payloads. */
    fun firstLine(messageBytes: ByteArray): String = firstLine(messageBytes.decodeToString())
}
