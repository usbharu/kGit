package org.kgit.core.diff

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObject
import org.kgit.core.storage.ObjectReader
import org.kgit.core.storage.RawObject
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class UnifiedDiffFormatterTest {
    private val idA = ObjectId.fromString("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val idB = ObjectId.fromString("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val idC = ObjectId.fromString("cccccccccccccccccccccccccccccccccccccccc")
    private val emptyBlob = ObjectId.fromString("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391")

    @Test
    fun modifiedFileWithoutFinalNewlines() {
        val entry = entry(
            path = "file.txt",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = "old".encodeToByteArray(),
            newData = "new".encodeToByteArray()
        )
        assertEquals(
            """
            diff --git a/file.txt b/file.txt
            index aaaaaaa..bbbbbbb 100644
            --- a/file.txt
            +++ b/file.txt
            @@ -1 +1 @@
            -old
            \ No newline at end of file
            +new
            \ No newline at end of file

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun addedEmptyFileHasHeadersButNoFileSections() {
        val entry = entry(
            path = "empty",
            status = DiffStatus.ADDED,
            oldMode = null,
            newMode = FileMode.REGULAR_FILE,
            oldId = null,
            newId = emptyBlob,
            oldData = null,
            newData = ByteArray(0)
        )
        assertEquals(
            """
            diff --git a/empty b/empty
            new file mode 100644
            index 0000000..e69de29

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun deletedFileUsesDevNullAndZeroId() {
        val entry = entry(
            path = "gone.txt",
            status = DiffStatus.DELETED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = null,
            oldId = idC,
            newId = null,
            oldData = "a\nb\n".encodeToByteArray(),
            newData = null
        )
        assertEquals(
            """
            diff --git a/gone.txt b/gone.txt
            deleted file mode 100644
            index ccccccc..0000000
            --- a/gone.txt
            +++ /dev/null
            @@ -1,2 +0,0 @@
            -a
            -b

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun modeOnlyChangePrintsNoIndexOrHunks() {
        val entry = entry(
            path = "run.sh",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.EXECUTABLE_FILE,
            oldId = idA,
            newId = idA,
            oldData = "#!/bin/sh\n".encodeToByteArray(),
            newData = "#!/bin/sh\n".encodeToByteArray()
        )
        assertEquals(
            """
            diff --git a/run.sh b/run.sh
            old mode 100644
            new mode 100755

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun binaryAddAndModify() {
        val add = entry(
            path = "bin.dat",
            status = DiffStatus.ADDED,
            oldMode = null,
            newMode = FileMode.REGULAR_FILE,
            oldId = null,
            newId = idA,
            oldData = null,
            newData = byteArrayOf('b'.code.toByte(), 0, 'x'.code.toByte())
        )
        assertEquals(
            """
            diff --git a/bin.dat b/bin.dat
            new file mode 100644
            index 0000000..aaaaaaa
            Binary files /dev/null and b/bin.dat differ

            """.trimIndent(),
            format(add)
        )

        val modify = entry(
            path = "bin.dat",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = byteArrayOf(0, 1),
            newData = byteArrayOf(0, 2)
        )
        assertEquals(
            """
            diff --git a/bin.dat b/bin.dat
            index aaaaaaa..bbbbbbb 100644
            Binary files a/bin.dat and b/bin.dat differ

            """.trimIndent(),
            format(modify)
        )
    }

    @Test
    fun renameWithModeChangeEmitsModeLinesBeforeSimilarity() {
        val entry = DiffEntry(
            pathBytes = "b.txt".encodeToByteArray(),
            status = DiffStatus.RENAMED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.EXECUTABLE_FILE,
            oldId = idA,
            newId = idB,
            oldData = "line1\nline2\nline3\nline4\n".encodeToByteArray(),
            newData = "line1\nline2\nline3\nline5\n".encodeToByteArray(),
            similarity = 75,
            oldPathBytes = "a.txt".encodeToByteArray(),
            binary = false
        )
        assertEquals(
            """
            diff --git a/a.txt b/b.txt
            old mode 100644
            new mode 100755
            similarity index 75%
            rename from a.txt
            rename to b.txt
            index aaaaaaa..bbbbbbb
            --- a/a.txt
            +++ b/b.txt
            @@ -1,4 +1,4 @@
             line1
             line2
             line3
            -line4
            +line5

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun renameRespectsDeclaredBinaryAttribute() {
        val entry = DiffEntry(
            pathBytes = "b.txt".encodeToByteArray(),
            status = DiffStatus.RENAMED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = "line1\nline2\n".encodeToByteArray(),
            newData = "line1\nline3\n".encodeToByteArray(),
            similarity = 50,
            oldPathBytes = "a.txt".encodeToByteArray(),
            binary = true
        )
        assertEquals(
            """
            diff --git a/a.txt b/b.txt
            similarity index 50%
            rename from a.txt
            rename to b.txt
            index aaaaaaa..bbbbbbb 100644
            Binary files a/a.txt and b/b.txt differ

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun indexAbbreviationUsesConfiguredLengthAndZeroPadding() {
        val deleted = entry(
            path = "file.txt",
            status = DiffStatus.DELETED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = null,
            oldId = idA,
            newId = null,
            oldData = "old\n".encodeToByteArray(),
            newData = null
        )
        val formatted = runUnderTest {
            UnifiedDiffFormatter(UnifiedDiffOptions(abbreviationLength = 12))
                .formatToString(listOf(deleted))
        }
        assertTrue(formatted.contains("index aaaaaaaaaaaa..000000000000\n"), formatted)

        val modified = entry(
            path = "file.txt",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = "old\n".encodeToByteArray(),
            newData = "new\n".encodeToByteArray()
        )
        val twelve = runUnderTest {
            UnifiedDiffFormatter(UnifiedDiffOptions(abbreviationLength = 12))
                .formatToString(listOf(modified))
        }
        assertTrue(twelve.contains("index aaaaaaaaaaaa..bbbbbbbbbbbb 100644\n"), twelve)
    }

    @Test
    fun ambiguousObjectAbbreviationExtendsUntilUnique() {
        val reader = object : ObjectReader {
            override fun has(id: ObjectId): Boolean = false
            override fun read(id: ObjectId): GitObject = error("unused")
            override fun readRaw(id: ObjectId): RawObject = error("unused")
            override fun resolveAbbrev(prefix: String): List<ObjectId> {
                val other = ObjectId.fromString("aaaaaaaabbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
                val first = idA
                val candidates = listOf(first, other).filter { it.name().startsWith(prefix) }
                return candidates
            }
        }
        val entry = entry(
            path = "file.txt",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = "old\n".encodeToByteArray(),
            newData = "new\n".encodeToByteArray()
        )
        val formatted = runUnderTest {
            UnifiedDiffFormatter(
                UnifiedDiffOptions(abbreviationLength = 7, objectReader = reader)
            ).formatToString(listOf(entry))
        }
        assertTrue(formatted.contains("index aaaaaaaaa..bbbbbbb 100644\n"), formatted)
    }

    @Test
    fun abbreviationLengthRejectsBelowGitMinimumAndExtendsCollisions() {
        for (length in listOf(-1, 0, 1, 2, 3, ObjectId.HEX_CHARS + 1)) {
            assertFailsWith<IllegalArgumentException>("length=$length") {
                UnifiedDiffOptions(abbreviationLength = length)
            }
        }

        val other = ObjectId.fromString("aaaabbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        val reader = object : ObjectReader {
            override fun has(id: ObjectId): Boolean = false
            override fun read(id: ObjectId): GitObject = error("unused")
            override fun readRaw(id: ObjectId): RawObject = error("unused")
            override fun resolveAbbrev(prefix: String): List<ObjectId> {
                require(prefix.length >= 4)
                return listOf(idA, other).filter { it.name().startsWith(prefix) }
            }
        }
        val modified = entry(
            path = "file.txt",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = "old\n".encodeToByteArray(),
            newData = "new\n".encodeToByteArray()
        )
        val formatted = runUnderTest {
            UnifiedDiffFormatter(
                UnifiedDiffOptions(abbreviationLength = 4, objectReader = reader)
            ).formatToString(listOf(modified))
        }
        assertTrue(formatted.contains("index aaaaa..bbbb 100644\n"), formatted)
    }

    @Test
    fun typeChangeIsTwoDeleteAndAddBlocks() {
        val entry = entry(
            path = "f",
            status = DiffStatus.TYPE_CHANGED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.SYMLINK,
            oldId = idA,
            newId = idB,
            oldData = "one".encodeToByteArray(),
            newData = "target".encodeToByteArray()
        )
        assertEquals(
            """
            diff --git a/f b/f
            deleted file mode 100644
            index aaaaaaa..0000000
            --- a/f
            +++ /dev/null
            @@ -1 +0,0 @@
            -one
            \ No newline at end of file
            diff --git a/f b/f
            new file mode 120000
            index 0000000..bbbbbbb
            --- /dev/null
            +++ b/f
            @@ -0,0 +1 @@
            +target
            \ No newline at end of file

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun binaryToSymlinkTypeChangeKeepsTheSymlinkHunk() {
        val entry = entry(
            path = "f",
            status = DiffStatus.TYPE_CHANGED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.SYMLINK,
            oldId = idA,
            newId = idB,
            oldData = "bin\u0000data".encodeToByteArray(),
            newData = "target".encodeToByteArray()
        )
        assertEquals(
            """
            diff --git a/f b/f
            deleted file mode 100644
            index aaaaaaa..0000000
            Binary files a/f and /dev/null differ
            diff --git a/f b/f
            new file mode 120000
            index 0000000..bbbbbbb
            --- /dev/null
            +++ b/f
            @@ -0,0 +1 @@
            +target
            \ No newline at end of file

            """.trimIndent(),
            format(entry)
        )
    }

    @Test
    fun quotesUnicodeQuotesTabsAndAddsSpaceSeparator() {
        val unicode = entry(
            path = "日本.txt",
            status = DiffStatus.ADDED,
            oldMode = null,
            newMode = FileMode.REGULAR_FILE,
            oldId = null,
            newId = idA,
            oldData = null,
            newData = "x\n".encodeToByteArray()
        )
        assertTrue(
            format(unicode).contains(
                "diff --git \"a/\\346\\227\\245\\346\\234\\254.txt\" " +
                    "\"b/\\346\\227\\245\\346\\234\\254.txt\""
            )
        )

        val spaced = entry(
            path = "a b.txt",
            status = DiffStatus.ADDED,
            oldMode = null,
            newMode = FileMode.REGULAR_FILE,
            oldId = null,
            newId = idA,
            oldData = null,
            newData = "x\n".encodeToByteArray()
        )
        assertTrue(format(spaced).contains("--- /dev/null\n+++ b/a b.txt\t\n"))

        val quoted = entry(
            path = "q\"name.txt",
            status = DiffStatus.ADDED,
            oldMode = null,
            newMode = FileMode.REGULAR_FILE,
            oldId = null,
            newId = idA,
            oldData = null,
            newData = "x\n".encodeToByteArray()
        )
        assertTrue(format(quoted).contains("diff --git \"a/q\\\"name.txt\" \"b/q\\\"name.txt\""))
    }

    @Test
    fun multipleHunksUseGitRangeFormattingAndHeadingHeuristic() {
        val old = RawLine.lines(
            "a", "b", "c", "d", "e", "f", "g", "h",
            "i", "j", "k", "l", "m", "n", "o", "p"
        )
        val new = RawLine.lines(
            "A", "b", "c", "d", "e", "f", "g", "h",
            "i", "j", "k", "l", "m", "n", "o", "P"
        )
        val entry = entry(
            path = "f",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = join(old),
            newData = join(new)
        )
        val text = format(entry)
        assertTrue(
            "@@ -1,4 +1,4 @@\n-a\n+A\n b\n c\n d\n" in text,
            text
        )
        assertTrue(
            "@@ -13,4 +13,4 @@ l\n m\n n\n o\n-p\n+P\n" in text,
            text
        )
    }

    @Test
    fun crlfIsPreservedInOutput() {
        val entry = entry(
            path = "crlf.txt",
            status = DiffStatus.MODIFIED,
            oldMode = FileMode.REGULAR_FILE,
            newMode = FileMode.REGULAR_FILE,
            oldId = idA,
            newId = idB,
            oldData = "one\r\ntwo\r\n".encodeToByteArray(),
            newData = "one\r\nTWO\r\n".encodeToByteArray()
        )
        val formatter = UnifiedDiffFormatter()
        val bytes = runUnderTest { formatter.format(listOf(entry)) }
        val text = bytes.decodeToString()
        assertTrue("-two\r\n+TWO\r\n" in text, text)
    }

    @Test
    fun nameOnlyAndNameStatus() {
        val entries = listOf(
            entry(
                "z.txt", DiffStatus.MODIFIED,
                FileMode.REGULAR_FILE, FileMode.REGULAR_FILE,
                idA, idB, "a".encodeToByteArray(), "b".encodeToByteArray()
            ),
            entry(
                "a b.txt", DiffStatus.ADDED,
                null, FileMode.REGULAR_FILE,
                null, idC, null, "c".encodeToByteArray()
            ),
            entry(
                "del.txt", DiffStatus.DELETED,
                FileMode.REGULAR_FILE, null,
                idA, null, "d".encodeToByteArray(), null
            )
        )
        val nameOnly = formatter(UnifiedDiffOptions(nameOnly = true))
        assertEquals(
            "a b.txt\ndel.txt\nz.txt\n",
            runUnderTest { nameOnly.formatToString(entries) }
        )
        val nameStatus = formatter(UnifiedDiffOptions(nameStatus = true))
        assertEquals(
            "A\ta b.txt\nD\tdel.txt\nM\tz.txt\n",
            runUnderTest { nameStatus.formatToString(entries) }
        )
    }

    @Test
    fun statMatchesGitForSmallTextBinaryAndModeOnlyChanges() {
        val entries = listOf(
            entry(
                "a.txt", DiffStatus.MODIFIED,
                FileMode.REGULAR_FILE, FileMode.REGULAR_FILE,
                idA, idB,
                "one\ntwo\nthree\n".encodeToByteArray(),
                "one\nTWO\nthree\n".encodeToByteArray()
            ),
            entry(
                "bin.dat", DiffStatus.ADDED,
                null, FileMode.REGULAR_FILE,
                null, idC,
                null, "bin\u0000ary".encodeToByteArray()
            ),
            entry(
                "mode.txt", DiffStatus.MODIFIED,
                FileMode.REGULAR_FILE, FileMode.EXECUTABLE_FILE,
                idA, idA,
                "x\n".encodeToByteArray(), "x\n".encodeToByteArray()
            )
        )
        val stat = formatter(UnifiedDiffOptions(stat = true))
        assertEquals(
            " a.txt    |   2 +-\n" +
                " bin.dat  | Bin 0 -> 7 bytes\n" +
                " mode.txt |   0\n" +
                " 3 files changed, 1 insertion(+), 1 deletion(-)\n",
            runUnderTest { stat.formatToString(entries) }
        )
    }

    @Test
    fun statAlignsWideUnicodePathsByDisplayColumns() {
        val entries = listOf(
            entry(
                "a.txt", DiffStatus.MODIFIED,
                FileMode.REGULAR_FILE, FileMode.REGULAR_FILE,
                idA, idB, "x\n".encodeToByteArray(), "y\n".encodeToByteArray()
            ),
            entry(
                "日本.txt", DiffStatus.MODIFIED,
                FileMode.REGULAR_FILE, FileMode.REGULAR_FILE,
                idA, idC, "x\n".encodeToByteArray(), "y\n".encodeToByteArray()
            )
        )
        val stat = formatter(UnifiedDiffOptions(stat = true, quotePaths = false))
        assertEquals(
            " a.txt    | 2 +-\n" +
                " 日本.txt | 2 +-\n" +
                " 2 files changed, 2 insertions(+), 2 deletions(-)\n",
            runUnderTest { stat.formatToString(entries) }
        )
    }

    @Test
    fun typeChangeNameStatusIsT() {
        val entry = entry(
            "f", DiffStatus.TYPE_CHANGED,
            FileMode.REGULAR_FILE, FileMode.SYMLINK,
            idA, idB, "x".encodeToByteArray(), "y".encodeToByteArray()
        )
        val nameStatus = formatter(UnifiedDiffOptions(nameStatus = true))
        assertEquals(
            "T\tf\n",
            runUnderTest { nameStatus.formatToString(listOf(entry)) }
        )
    }

    private fun format(entry: DiffEntry): String =
        runUnderTest { UnifiedDiffFormatter().formatToString(listOf(entry)) }

    private fun formatter(options: UnifiedDiffOptions): UnifiedDiffFormatter =
        UnifiedDiffFormatter(options)

    private fun join(lines: List<RawLine>): ByteArray {
        val builder = org.kgit.core.util.ByteArrayBuilder()
        for (line in lines) {
            builder.write(line.content)
            if (line.hasNewline) builder.writeByte('\n'.code)
        }
        return builder.toByteArray()
    }

    private fun entry(
        path: String,
        status: DiffStatus,
        oldMode: FileMode?,
        newMode: FileMode?,
        oldId: ObjectId?,
        newId: ObjectId?,
        oldData: ByteArray?,
        newData: ByteArray?
    ): DiffEntry = DiffEntry(
        pathBytes = path.encodeToByteArray(),
        status = status,
        oldMode = oldMode,
        newMode = newMode,
        oldId = oldId,
        newId = newId,
        oldData = oldData,
        newData = newData,
        binary = (oldData?.any { it == 0.toByte() } ?: false) ||
            (newData?.any { it == 0.toByte() } ?: false)
    )
}
