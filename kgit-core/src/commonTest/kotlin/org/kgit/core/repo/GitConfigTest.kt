package org.kgit.core.repo

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitConfigTest {
    @Test
    fun parsesSectionsSubsectionsAndValues() {
        val config = GitConfig.parse(
            """
            [core]
                repositoryformatversion = 0
                filemode = true
                bare = no
            [remote "origin"]
                url = https://example.com/repo.git
                fetch = +refs/heads/*:refs/remotes/origin/*
            [User]
                Name = Alice
            """.trimIndent()
        )

        assertEquals("0", config.getString("core", null, "repositoryformatversion"))
        assertEquals(true, config.getBoolean("CORE", null, "FILEMODE"))
        assertEquals(false, config.getBoolean("core", null, "bare"))
        assertEquals(
            "https://example.com/repo.git",
            config.getString("remote", "origin", "url")
        )
        assertEquals("Alice", config.getString("user", null, "name"))
        assertNull(config.getString("remote", "ORIGIN", "url"))
        assertNull(config.getString("core", null, "missing"))
    }

    @Test
    fun overridesTakePriorityAndRemainReadOnly() {
        val local = GitConfig.parse(
            """
            [core]
                foo = local
                shared = local
            [remote "origin"]
                url = local
            """.trimIndent()
        )
        val global = GitConfig.parse(
            """
            [core]
                foo = global
                shared = global
            """.trimIndent()
        )
        val worktree = GitConfig.parse(
            """
            [core]
                foo = worktree
                bar = worktree
            [remote "work"]
                url = worktree
            """.trimIndent()
        )

        local.withFallbacks(listOf(global)).withOverrides(listOf(worktree))
        assertEquals("worktree", local.getString("core", null, "foo"))
        assertEquals("local", local.getString("core", null, "shared"))
        assertEquals("worktree", local.getString("core", null, "bar"))
        assertEquals(
            listOf("global", "local", "worktree"),
            local.getAll("core", null, "foo")
        )
        assertEquals(listOf("origin", "work"), local.subsections("remote"))
        assertEquals(
            listOf("local"),
            local.listEntries().filter { it.key == "foo" }.map { it.value }
        )
        assertFalse(local.render().contains("worktree"))

        local.setString("core", null, "foo", "changed")
        assertEquals("worktree", local.getString("core", null, "foo"))
        assertTrue(local.render().contains("foo = changed"))
    }

    @Test
    fun acceptsAllGitBooleanSpellings() {
        val config = GitConfig()
        val trueValues = listOf("true", "yes", "on", "1", "TRUE", "2", "-1", "1k", "0x10")
        val falseValues = listOf("false", "no", "off", "0", "No", "", "0k", "0x0")
        var index = 0
        for (value in trueValues) {
            config.setString("flags", null, "v${index++}", value)
            assertEquals(true, config.getBoolean("flags", null, "v${index - 1}"))
        }
        for (value in falseValues) {
            config.setString("flags", null, "v${index++}", value)
            assertEquals(false, config.getBoolean("flags", null, "v${index - 1}"))
        }
        config.setString("flags", null, "bad", "maybe")
        assertFailsWith<IllegalArgumentException> { config.getBoolean("flags", null, "bad") }
    }

    @Test
    fun parsesIntegersAndRejectsInvalidOnes() {
        val config = GitConfig.parse(
            "[core]\n\trepositoryformatversion = 0\n\tcount = 42\n" +
                "\tsmall = 1k\n\tmedium = 2m\n\tlarge = 1g\n\thex = 0x10\n" +
                "\toctal = 010\n\tnegative = -1k\n"
        )
        assertEquals(0, config.getInt("core", null, "repositoryformatversion"))
        assertEquals(42, config.getInt("core", null, "count"))
        assertEquals(1024, config.getInt("core", null, "small"))
        assertEquals(2 * 1024 * 1024, config.getInt("core", null, "medium"))
        assertEquals(1024L * 1024L * 1024L, config.getLong("core", null, "large"))
        assertEquals(16, config.getInt("core", null, "hex"))
        assertEquals(8, config.getInt("core", null, "octal"))
        assertEquals(-1024, config.getInt("core", null, "negative"))

        config.setString("core", null, "count", "many")
        assertFailsWith<IllegalArgumentException> { config.getInt("core", null, "count") }
        config.setString("core", null, "count", "")
        assertFailsWith<IllegalArgumentException> { config.getInt("core", null, "count") }
        config.setString("core", null, "count", "08")
        assertFailsWith<IllegalArgumentException> { config.getInt("core", null, "count") }
    }

    @Test
    fun stripsCommentsAndKeepsQuotedCommentCharacters() {
        val config = GitConfig.parse(
            """
            ; leading comment
            # another comment
            [core]
                a = value ; trailing comment
                b = value # trailing comment
                c = "quoted # not a comment ; still text"
                d = "  spaces  "
            """.trimIndent()
        )
        assertEquals("value", config.getString("core", null, "a"))
        assertEquals("value", config.getString("core", null, "b"))
        assertEquals("quoted # not a comment ; still text", config.getString("core", null, "c"))
        assertEquals("  spaces  ", config.getString("core", null, "d"))
    }

    @Test
    fun handlesQuotesEscapesAndContinuations() {
        val config = GitConfig.parse(
            """
            [values]
                quoted = "hello world"
                escaped = "a\"b\\c\nd\te\bf"
                continued = one \
            two \
            three
                implicitTrue
            """.trimIndent()
        )
        assertEquals("hello world", config.getString("values", null, "quoted"))
        assertEquals("a\"b\\c\nd\te\bf", config.getString("values", null, "escaped"))
        assertEquals("one two three", config.getString("values", null, "continued"))
        assertEquals("true", config.getString("values", null, "implicitTrue"))
    }

    @Test
    fun commentLinesEndingInBackslashDoNotContinue() {
        val config = GitConfig.parse(
            "# Windows path C:\\\n" +
                "[core]\n" +
                "\tfilemode = false\n" +
                "; another C:\\\n" +
                "[other]\n" +
                "\tkey = value\n"
        )
        assertEquals(false, config.getBoolean("core", null, "filemode"))
        assertEquals("value", config.getString("other", null, "key"))
    }

    @Test
    fun continuationsPreserveIndentationAndTabsInsideValues() {
        val config = GitConfig.parse(
            "[values]\n" +
                "\tjoined = one \\\n" +
                "\t\ttwo\tthree\n" +
                "\tinline = a\tb   c\n"
        )
        assertEquals("one \t\ttwo\tthree", config.getString("values", null, "joined"))
        assertEquals("a\tb   c", config.getString("values", null, "inline"))
    }

    @Test
    fun oldStyleSubsectionsAreLowercasedButQuotedOnesAreCaseSensitive() {
        val config = GitConfig.parse(
            "[foo.BAR.Baz]\n" +
                "\tkey = old\n" +
                "[foo \"BAR\"]\n" +
                "\tkey = quoted\n"
        )
        assertEquals("old", config.getString("foo", "bar.baz", "key"))
        assertEquals("quoted", config.getString("foo", "BAR", "key"))
        assertNull(config.getString("foo", "bar", "key"))
    }

    @Test
    fun loadAcceptsBomAndNonUtf8ValuesAndPreservesOriginalBytes() {
        val store = MemoryFileStore()
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "[core]\n\tfilemode = false\n\tlabel = caf".encodeToByteArray() +
            byteArrayOf(0xE9.toByte()) +
            "\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        assertEquals(false, config.getBoolean("core", null, "filemode"))
        assertEquals("caf\uFFFD", config.getString("core", null, "label"))

        // An untouched load keeps the original bytes, including the BOM and the
        // Latin-1 value, so saving a repository config does not corrupt it.
        config.save(store, "config")
        assertContentEquals(original, store.read("config"))
    }

    @Test
    fun editingAnotherKeyPreservesNonUtf8ValueBytes() {
        val store = MemoryFileStore()
        val original = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n\tother = old\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        config.setString("x", null, "other", "new")
        config.save(store, "config")

        val expected = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n\tother = new\n".encodeToByteArray()
        assertContentEquals(expected, store.read("config"))
        assertEquals("new", GitConfig.load(store, "config").getString("x", null, "other"))
    }

    @Test
    fun removingAnotherKeyPreservesNonUtf8ValueBytes() {
        val store = MemoryFileStore()
        val original = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n\tother = old\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        assertTrue(config.remove("x", null, "other"))
        config.save(store, "config")

        val expected = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n".encodeToByteArray()
        assertContentEquals(expected, store.read("config"))
    }

    @Test
    fun addingEntriesAndSectionsKeepsCommentsBomAndCrlf() {
        val store = MemoryFileStore()
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val original = bom +
            "# leading comment\r\n[x]\r\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\r\n\t# keep me\r\n[z]\r\n\tvalue = 1\r\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        config.setString("x", null, "added", "new")
        config.setString("added", "sub", "key", "value")
        config.save(store, "config")

        val expected = bom +
            "# leading comment\r\n[x]\r\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\r\n\tadded = new\r\n\t# keep me\r\n".encodeToByteArray() +
            "[z]\r\n\tvalue = 1\r\n[added \"sub\"]\r\n\tkey = value\r\n".encodeToByteArray()
        assertContentEquals(expected, store.read("config"))
    }

    @Test
    fun replacingANonUtf8ValueWritesItsUtf8Replacement() {
        val store = MemoryFileStore()
        val original = "[x]\n\tlabel = caf".encodeToByteArray() +
            byteArrayOf(0xE9.toByte()) +
            "\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        assertEquals("caf\uFFFD", config.getString("x", null, "label"))
        config.setString("x", null, "label", "café")
        config.save(store, "config")

        assertContentEquals(
            "[x]\n\tlabel = café\n".encodeToByteArray(),
            store.read("config")
        )
    }

    @Test
    fun addingAnEntryPreservesContinuationsAndMissingFinalNewline() {
        val store = MemoryFileStore()
        val original = "[x]\n\t# comment\n\tjoined = one \\\n\ttwo".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        assertEquals("one \ttwo", config.getString("x", null, "joined"))
        config.setString("x", null, "other", "v")
        config.save(store, "config")

        assertContentEquals(
            original + "\n\tother = v\n".encodeToByteArray(),
            store.read("config")
        )
    }

    @Test
    fun removeKeepsCommentsThatPrecededDeletedEntries() {
        val store = MemoryFileStore()
        val original = "[x]\n\t# describes a\n\ta = 1\n\tb = 2\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        assertTrue(config.remove("x", null, "a"))
        config.save(store, "config")

        assertContentEquals(
            "[x]\n\t# describes a\n\tb = 2\n".encodeToByteArray(),
            store.read("config")
        )
    }

    @Test
    fun removingTheLastEntryOfASectionKeepsItsComments() {
        val store = MemoryFileStore()
        val original = "[x]\n\t# note\n\ta = 1\n[y]\n\tb = 2\n".encodeToByteArray()
        store.write("config", original)

        val config = GitConfig.load(store, "config")
        assertTrue(config.remove("x", null, "a"))
        config.save(store, "config")

        assertContentEquals(
            "\t# note\n[y]\n\tb = 2\n".encodeToByteArray(),
            store.read("config")
        )
    }

    @Test
    fun expandIncludesKeepsRawBytesOfLocalAndIncludedEntries() {
        val store = MemoryFileStore()
        store.write(
            "config",
            "[x]\n\ty=".encodeToByteArray() +
                byteArrayOf(0xFF.toByte()) +
                "\n[include]\n\tpath = inc\n".encodeToByteArray()
        )
        store.write(
            "inc",
            "[z]\n\tq=".encodeToByteArray() +
                byteArrayOf(0xFE.toByte()) +
                "\n".encodeToByteArray()
        )

        val expanded = GitConfig.load(store, "config").expandIncludes { _, _, _ ->
            GitConfig.load(store, "inc")
        }
        expanded.setString("x", null, "other", "v")
        expanded.save(store, "expanded")

        assertContentEquals(
            "[x]\n\ty=".encodeToByteArray() +
                byteArrayOf(0xFF.toByte()) +
                "\n\tother = v\n[include]\n\tpath = inc\n[z]\n\tq=".encodeToByteArray() +
                byteArrayOf(0xFE.toByte()) +
                "\n".encodeToByteArray(),
            store.read("expanded")
        )
    }

    @Test
    fun supportsOldStyleSubsectionHeaders() {
        val config = GitConfig.parse("[section.sub]\n\tkey = value\n")
        assertEquals("value", config.getString("section", "sub", "key"))
    }

    @Test
    fun preservesInsertionOrderAndUnknownKeysAcrossRoundTrip() {
        val text = "[core]\n\ta = 1\n\tb = 2\n[unknown]\n\tz = 9\n"
        val config = GitConfig.parse(text)
        assertEquals(text, config.render())

        config.setString("core", null, "c", "3")
        val reparsed = GitConfig.parse(config.render())
        assertEquals("1", reparsed.getString("core", null, "a"))
        assertEquals("2", reparsed.getString("core", null, "b"))
        assertEquals("3", reparsed.getString("core", null, "c"))
        assertEquals("9", reparsed.getString("unknown", null, "z"))
        assertTrue(
            reparsed.render().indexOf("[core]") < reparsed.render().indexOf("[unknown]")
        )
    }

    @Test
    fun setStringUpdatesTheLastMatchingKeyInPlace() {
        val config = GitConfig.parse("[core]\n\ta = 1\n\tb = 2\n\ta = 3\n")
        assertEquals("3", config.getString("core", null, "a"))
        config.setString("core", null, "a", "4")
        assertEquals("[core]\n\ta = 1\n\tb = 2\n\ta = 4\n", config.render())
        assertEquals("4", GitConfig.parse(config.render()).getString("core", null, "a"))
    }

    @Test
    fun repeatedSectionsAreSearchedInFileOrderWithTheLastValueWinning() {
        val config = GitConfig.parse("[core]\n\tbare = true\n[core]\n\tbare = false\n")
        assertEquals("false", config.getString("core", null, "bare"))
        assertEquals(false, config.getBoolean("core", null, "bare"))

        // A key that exists only in an earlier duplicate still resolves.
        config.setString("core", null, "filemode", "true")
        val text = config.render()
        assertEquals("true", GitConfig.parse(text).getString("core", null, "filemode"))
        assertTrue(text.indexOf("bare = true") < text.indexOf("filemode"))
    }

    @Test
    fun setStringUpdatesTheLastMatchingSectionAndCreatesTheKeyThere() {
        val config = GitConfig.parse("[core]\n\ta = 1\n[core]\n\tb = 2\n")
        config.setString("core", null, "a", "3")

        val sections = config.render().split("[core]").filter { it.isNotBlank() }
        assertEquals(2, sections.size)
        assertTrue("a = 1" in sections[0])
        assertTrue("a = 3" in sections[1])
        assertEquals("3", GitConfig.parse(config.render()).getString("core", null, "a"))
    }

    @Test
    fun removeDeletesAllValuesAndEmptySections() {
        val config = GitConfig.parse("[core]\n\ta = 1\n\ta = 2\n\tb = 3\n")
        assertTrue(config.remove("core", null, "a"))
        assertNull(config.getString("core", null, "a"))
        assertEquals("3", config.getString("core", null, "b"))
        assertFalse(config.remove("core", null, "a"))
        assertTrue(config.remove("core", null, "b"))
        assertEquals("", config.render())
    }

    @Test
    fun removeDeletesKeysFromEveryDuplicateSectionAndDropsEmptySections() {
        val config = GitConfig.parse(
            "[core]\n\ta = 1\n\tb = 2\n[core]\n\ta = 3\n\tc = 4\n[other]\n\ta = 5\n"
        )
        assertTrue(config.remove("core", null, "a"))
        assertNull(config.getString("core", null, "a"))
        assertEquals("5", config.getString("other", null, "a"))
        assertEquals("[core]\n\tb = 2\n[core]\n\tc = 4\n[other]\n\ta = 5\n", config.render())
    }

    @Test
    fun renderQuotesValuesThatNeedItAndRoundTrips() {
        val config = GitConfig()
        val tricky = " leading and trailing  \nwith \"quotes\" and \\slashes\\ #;"
        config.setString("section", "sub", "value", tricky)
        val rendered = config.render()
        val reparsed = GitConfig.parse(rendered)
        assertEquals(tricky, reparsed.getString("section", "sub", "value"))
    }

    @Test
    fun loadAndSaveUseFileStore() {
        val store = MemoryFileStore()
        assertEquals("", GitConfig.load(store, "config").render())
        assertFailsWith<NoSuchFileException> {
            GitConfig.load(store, "config", missingOk = false)
        }

        val config = GitConfig()
        config.setString("core", null, "repositoryformatversion", "0")
        config.save(store, "config")
        assertTrue(store.exists("config"))
        val loaded = GitConfig.load(store, "config")
        assertEquals("0", loaded.getString("core", null, "repositoryformatversion"))
    }

    @Test
    fun fallbacksAreReadOnlyAndLaterConfigsWin() {
        val system = GitConfig().apply {
            setString("user", null, "email", "system@example.com")
            setString("core", null, "filemode", "false")
        }
        val global = GitConfig().apply {
            setString("user", null, "name", "Global")
            setString("user", null, "email", "global@example.com")
        }
        val local = GitConfig().apply {
            setString("user", null, "name", "Local")
        }
        local.withFallbacks(listOf(system, global))

        assertEquals("Local", local.getString("user", null, "name"))
        assertEquals("global@example.com", local.getString("user", null, "email"))
        assertEquals(false, local.getBoolean("core", null, "filemode"))
        assertFalse(local.render().contains("global@example.com"))

        local.setString("user", null, "email", "local@example.com")
        assertEquals("local@example.com", local.getString("user", null, "email"))
        assertFalse(local.render().contains("system@example.com"))
    }

    @Test
    fun expandIncludesKeepsFileOrderAroundTheDirective() {
        val config = GitConfig.parse(
            """
            [user]
                email = before@example.com
            [include]
                path = included
            [user]
                email = after@example.com
            """.trimIndent()
        )
        val included = GitConfig.parse("[user]\n\temail = included@example.com\n\tname = Included\n")
        var calls = 0
        val expanded = config.expandIncludes { section, subsection, value ->
            assertEquals("include", section)
            assertNull(subsection)
            assertEquals("included", value)
            calls++
            included
        }

        assertEquals(1, calls)
        // The later local value wins over included content, while included
        // content comes after the earlier local value.
        assertEquals("after@example.com", expanded.getString("user", null, "email"))
        assertEquals("Included", expanded.getString("user", null, "name"))
        assertTrue(expanded.render().contains("[include]"))
    }

    @Test
    fun includesOnlyReturnsPulledInContentWithoutLocalValues() {
        val local = GitConfig.parse(
            "[user]\n\tname = Local\n[includeIf \"gitdir:/repo/\"]\n\tpath = conditional\n"
        )
        val included = GitConfig.parse("[user]\n\tname = Included\n")
        val result = local.includesOnly { section, subsection, value ->
            assertTrue(section.equals("includeif", ignoreCase = true), section)
            assertEquals("gitdir:/repo/", subsection)
            assertEquals("conditional", value)
            included
        }

        assertEquals("Included", result.getString("user", null, "name"))
        assertFalse(result.render().contains("[includeIf"))
        assertFalse(result.render().contains("Local"))
    }

    @Test
    fun malformedInputIsRejected() {
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("key = value\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[unterminated\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[core]\nkey value\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[core]\nkey = \"unterminated\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[core]\nkey = bad\\qescape\n") }
    }

    @Test
    fun longParsingAcceptsTheFullSignedRange() {
        val config = GitConfig.parse(
            "[x]\n\tmin = -9223372036854775808\n\tmax = 9223372036854775807\n"
        )
        assertEquals(Long.MIN_VALUE, config.getLong("x", null, "min"))
        assertEquals(Long.MAX_VALUE, config.getLong("x", null, "max"))
        assertFailsWith<IllegalArgumentException> {
            GitConfig.parse("[x]\n\tover = -9223372036854775809\n")
                .getLong("x", null, "over")
        }
        assertFailsWith<IllegalArgumentException> {
            GitConfig.parse("[x]\n\tover = 9223372036854775808\n")
                .getLong("x", null, "over")
        }
        assertFailsWith<IllegalArgumentException> {
            GitConfig.parse("[x]\n\tover = 9007199254740992k\n").getLong("x", null, "over")
        }
    }

    @Test
    fun listEntriesKeepsFileOrderDuplicatesAndBareValues() {
        val config = GitConfig.parse(
            "[core]\n\ta = 1\n[other \"Sub\"]\n\tflag\n\ta = 2\n"
        )
        val entries = config.listEntries()

        assertEquals(
            listOf("core", "other", "other"),
            entries.map { it.section }
        )
        assertEquals(listOf("a", "flag", "a"), entries.map { it.key })
        assertEquals(listOf(null, "Sub", "Sub"), entries.map { it.subsection })
        assertEquals(listOf("1", "true", "2"), entries.map { it.value })
        assertEquals(listOf(true, false, true), entries.map { it.hasValue })
    }

    @Test
    fun getAllReturnsFallbacksBeforeLocalValuesInFileOrder() {
        val system = GitConfig().apply { setString("user", null, "email", "system@example.com") }
        val global = GitConfig().apply {
            addString("user", null, "email", "global-one@example.com")
            addString("user", null, "email", "global-two@example.com")
        }
        val local = GitConfig().apply { setString("user", null, "email", "local@example.com") }
        local.withFallbacks(listOf(system, global))

        assertEquals(
            listOf(
                "system@example.com",
                "global-one@example.com",
                "global-two@example.com",
                "local@example.com"
            ),
            local.getAll("USER", null, "EMAIL")
        )
        val localOnly = GitConfig()
        localOnly.setString("user", null, "email", "local@example.com")
        assertEquals(listOf("local@example.com"), localOnly.getAll("user", null, "email"))
    }

    @Test
    fun addStringAppendsInsteadOfReplacing() {
        val config = GitConfig.parse("[core]\n\ta = 1\n")
        config.addString("core", null, "a", "2")
        config.addString("core", null, "a", "3")

        assertEquals(
            "[core]\n\ta = 1\n\ta = 2\n\ta = 3\n",
            config.render()
        )
        assertEquals(listOf("1", "2", "3"), config.getAll("core", null, "a"))
    }

    @Test
    fun renameSectionRerendersHeadersAndKeepsEntryValues() {
        val config = GitConfig.parse(
            "[a]\n\tk = 1\n[a \"Sub\"]\n\tx = 2\n[b]\n\ty = 3\n"
        )

        assertTrue(config.renameSection("A", "Sub", "renamed", "Other"))
        assertEquals(
            "[a]\n\tk = 1\n[renamed \"Other\"]\n\tx = 2\n[b]\n\ty = 3\n",
            config.render()
        )
        assertEquals("2", config.getString("renamed", "Other", "x"))
        assertFalse(config.renameSection("missing", null, "no", null))
        assertTrue(config.renameSection("A", null, "c", null))
        assertEquals("1", config.getString("c", null, "k"))
    }

    @Test
    fun removeSectionDropsOnlyMatchingSections() {
        val config = GitConfig.parse(
            "[a]\n\tk = 1\n[a \"Sub\"]\n\tx = 2\n[b]\n\ty = 3\n[a]\n\tz = 4\n"
        )

        assertTrue(config.removeSection("a", null))
        assertEquals("[a \"Sub\"]\n\tx = 2\n[b]\n\ty = 3\n", config.render())
        assertFalse(config.removeSection("a", null))
        assertFalse(config.removeSection("a", "sub"))
        assertTrue(config.removeSection("a", "Sub"))
        assertEquals("[b]\n\ty = 3\n", config.render())
    }
}
