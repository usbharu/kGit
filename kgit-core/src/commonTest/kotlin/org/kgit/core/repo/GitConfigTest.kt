package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class GitConfigTest {
    @Test
    fun parsesSectionsSubsectionsAndValues() {
        val config = runUnderTest { GitConfig.parse(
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
        ) }

        assertEquals("0", runUnderTest { config.getString("core", null, "repositoryformatversion") })
        assertEquals(true, runUnderTest { config.getBoolean("CORE", null, "FILEMODE") })
        assertEquals(false, runUnderTest { config.getBoolean("core", null, "bare") })
        assertEquals(
            "https://example.com/repo.git",
            runUnderTest { config.getString("remote", "origin", "url") }
        )
        assertEquals("Alice", runUnderTest { config.getString("user", null, "name") })
        assertNull(runUnderTest { config.getString("remote", "ORIGIN", "url") })
        assertNull(runUnderTest { config.getString("core", null, "missing") })
    }

    @Test
    fun overridesTakePriorityAndRemainReadOnly() {
        val local = runUnderTest { GitConfig.parse(
            """
            [core]
                foo = local
                shared = local
            [remote "origin"]
                url = local
            """.trimIndent()
        ) }
        val global = runUnderTest { GitConfig.parse(
            """
            [core]
                foo = global
                shared = global
            """.trimIndent()
        ) }
        val worktree = runUnderTest { GitConfig.parse(
            """
            [core]
                foo = worktree
                bar = worktree
            [remote "work"]
                url = worktree
            """.trimIndent()
        ) }

        runUnderTest {
            local.withFallbacks(listOf(global)).withOverrides(listOf(worktree))
        }
        assertEquals("worktree", runUnderTest { local.getString("core", null, "foo") })
        assertEquals("local", runUnderTest { local.getString("core", null, "shared") })
        assertEquals("worktree", runUnderTest { local.getString("core", null, "bar") })
        assertEquals(
            listOf("global", "local", "worktree"),
            runUnderTest { local.getAll("core", null, "foo") }
        )
        assertEquals(listOf("origin", "work"), runUnderTest { local.subsections("remote") })
        assertEquals(
            listOf("local"),
            runUnderTest { local.listEntries() }.filter { it.key == "foo" }.map { it.value }
        )
        assertFalse(runUnderTest { local.render() }.contains("worktree"))

        runUnderTest { local.setString("core", null, "foo", "changed") }
        assertEquals("worktree", runUnderTest { local.getString("core", null, "foo") })
        assertTrue(runUnderTest { local.render() }.contains("foo = changed"))
    }

    @Test
    fun acceptsAllGitBooleanSpellings() {
        val config = GitConfig()
        val trueValues = listOf("true", "yes", "on", "1", "TRUE", "2", "-1", "1k", "0x10")
        val falseValues = listOf("false", "no", "off", "0", "No", "", "0k", "0x0")
        var index = 0
        for (value in trueValues) {
            runUnderTest { config.setString("flags", null, "v${index++}", value) }
            assertEquals(true, runUnderTest { config.getBoolean("flags", null, "v${index - 1}") })
        }
        for (value in falseValues) {
            runUnderTest { config.setString("flags", null, "v${index++}", value) }
            assertEquals(false, runUnderTest { config.getBoolean("flags", null, "v${index - 1}") })
        }
        runUnderTest { config.setString("flags", null, "bad", "maybe") }
        assertFailsWith<IllegalArgumentException> { runUnderTest { config.getBoolean("flags", null, "bad") } }
    }

    @Test
    fun parsesIntegersAndRejectsInvalidOnes() {
        val config = runUnderTest { GitConfig.parse(
            "[core]\n\trepositoryformatversion = 0\n\tcount = 42\n" +
                "\tsmall = 1k\n\tmedium = 2m\n\tlarge = 1g\n\thex = 0x10\n" +
                "\toctal = 010\n\tnegative = -1k\n"
        ) }
        assertEquals(0, runUnderTest { config.getInt("core", null, "repositoryformatversion") })
        assertEquals(42, runUnderTest { config.getInt("core", null, "count") })
        assertEquals(1024, runUnderTest { config.getInt("core", null, "small") })
        assertEquals(2 * 1024 * 1024, runUnderTest { config.getInt("core", null, "medium") })
        assertEquals(1024L * 1024L * 1024L, runUnderTest { config.getLong("core", null, "large") })
        assertEquals(16, runUnderTest { config.getInt("core", null, "hex") })
        assertEquals(8, runUnderTest { config.getInt("core", null, "octal") })
        assertEquals(-1024, runUnderTest { config.getInt("core", null, "negative") })

        runUnderTest { config.setString("core", null, "count", "many") }
        assertFailsWith<IllegalArgumentException> { runUnderTest { config.getInt("core", null, "count") } }
        runUnderTest { config.setString("core", null, "count", "") }
        assertFailsWith<IllegalArgumentException> { runUnderTest { config.getInt("core", null, "count") } }
        runUnderTest { config.setString("core", null, "count", "08") }
        assertFailsWith<IllegalArgumentException> { runUnderTest { config.getInt("core", null, "count") } }
    }

    @Test
    fun stripsCommentsAndKeepsQuotedCommentCharacters() {
        val config = runUnderTest { GitConfig.parse(
            """
            ; leading comment
            # another comment
            [core]
                a = value ; trailing comment
                b = value # trailing comment
                c = "quoted # not a comment ; still text"
                d = "  spaces  "
            """.trimIndent()
        ) }
        assertEquals("value", runUnderTest { config.getString("core", null, "a") })
        assertEquals("value", runUnderTest { config.getString("core", null, "b") })
        assertEquals("quoted # not a comment ; still text", runUnderTest { config.getString("core", null, "c") })
        assertEquals("  spaces  ", runUnderTest { config.getString("core", null, "d") })
    }

    @Test
    fun handlesQuotesEscapesAndContinuations() {
        val config = runUnderTest { GitConfig.parse(
            """
            [values]
                quoted = "hello world"
                escaped = "a\"b\\c\nd\te\bf"
                continued = one \
            two \
            three
                implicitTrue
            """.trimIndent()
        ) }
        assertEquals("hello world", runUnderTest { config.getString("values", null, "quoted") })
        assertEquals("a\"b\\c\nd\te\bf", runUnderTest { config.getString("values", null, "escaped") })
        assertEquals("one two three", runUnderTest { config.getString("values", null, "continued") })
        assertEquals("true", runUnderTest { config.getString("values", null, "implicitTrue") })
    }

    @Test
    fun commentLinesEndingInBackslashDoNotContinue() {
        val config = runUnderTest { GitConfig.parse(
            "# Windows path C:\\\n" +
                "[core]\n" +
                "\tfilemode = false\n" +
                "; another C:\\\n" +
                "[other]\n" +
                "\tkey = value\n"
        ) }
        assertEquals(false, runUnderTest { config.getBoolean("core", null, "filemode") })
        assertEquals("value", runUnderTest { config.getString("other", null, "key") })
    }

    @Test
    fun continuationsPreserveIndentationAndTabsInsideValues() {
        val config = runUnderTest { GitConfig.parse(
            "[values]\n" +
                "\tjoined = one \\\n" +
                "\t\ttwo\tthree\n" +
                "\tinline = a\tb   c\n"
        ) }
        assertEquals("one \t\ttwo\tthree", runUnderTest { config.getString("values", null, "joined") })
        assertEquals("a\tb   c", runUnderTest { config.getString("values", null, "inline") })
    }

    @Test
    fun oldStyleSubsectionsAreLowercasedButQuotedOnesAreCaseSensitive() {
        val config = runUnderTest { GitConfig.parse(
            "[foo.BAR.Baz]\n" +
                "\tkey = old\n" +
                "[foo \"BAR\"]\n" +
                "\tkey = quoted\n"
        ) }
        assertEquals("old", runUnderTest { config.getString("foo", "bar.baz", "key") })
        assertEquals("quoted", runUnderTest { config.getString("foo", "BAR", "key") })
        assertNull(runUnderTest { config.getString("foo", "bar", "key") })
    }

    @Test
    fun loadAcceptsBomAndNonUtf8ValuesAndPreservesOriginalBytes() {
        val store = MemoryFileStore()
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "[core]\n\tfilemode = false\n\tlabel = caf".encodeToByteArray() +
            byteArrayOf(0xE9.toByte()) +
            "\n".encodeToByteArray()
        store.write("config", original)

        val config = runUnderTest { GitConfig.load(store, "config") }
        assertEquals(false, runUnderTest { config.getBoolean("core", null, "filemode") })
        assertEquals("caf\uFFFD", runUnderTest { config.getString("core", null, "label") })

        // An untouched load keeps the original bytes, including the BOM and the
        // Latin-1 value, so saving a repository config does not corrupt it.
        runUnderTest { config.save(store, "config") }
        assertContentEquals(original, store.read("config"))
    }

    @Test
    fun editingAnotherKeyPreservesNonUtf8ValueBytes() {
        val store = MemoryFileStore()
        val original = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n\tother = old\n".encodeToByteArray()
        store.write("config", original)

        val config = runUnderTest { GitConfig.load(store, "config") }
        runUnderTest { config.setString("x", null, "other", "new") }
        runUnderTest { config.save(store, "config") }

        val expected = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n\tother = new\n".encodeToByteArray()
        assertContentEquals(expected, store.read("config"))
        assertEquals("new", runUnderTest { GitConfig.load(store, "config") }.getString("x", null, "other"))
    }

    @Test
    fun removingAnotherKeyPreservesNonUtf8ValueBytes() {
        val store = MemoryFileStore()
        val original = "[x]\n\ty=".encodeToByteArray() +
            byteArrayOf(0xFF.toByte()) +
            "\n\tother = old\n".encodeToByteArray()
        store.write("config", original)

        val config = runUnderTest { GitConfig.load(store, "config") }
        assertTrue(runUnderTest { config.remove("x", null, "other") })
        runUnderTest { config.save(store, "config") }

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

        val config = runUnderTest { GitConfig.load(store, "config") }
        runUnderTest { config.setString("x", null, "added", "new") }
        runUnderTest { config.setString("added", "sub", "key", "value") }
        runUnderTest { config.save(store, "config") }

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

        val config = runUnderTest { GitConfig.load(store, "config") }
        assertEquals("caf\uFFFD", runUnderTest { config.getString("x", null, "label") })
        runUnderTest { config.setString("x", null, "label", "café") }
        runUnderTest { config.save(store, "config") }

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

        val config = runUnderTest { GitConfig.load(store, "config") }
        assertEquals("one \ttwo", runUnderTest { config.getString("x", null, "joined") })
        runUnderTest { config.setString("x", null, "other", "v") }
        runUnderTest { config.save(store, "config") }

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

        val config = runUnderTest { GitConfig.load(store, "config") }
        assertTrue(runUnderTest { config.remove("x", null, "a") })
        runUnderTest { config.save(store, "config") }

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

        val config = runUnderTest { GitConfig.load(store, "config") }
        assertTrue(runUnderTest { config.remove("x", null, "a") })
        runUnderTest { config.save(store, "config") }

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

        val expanded = runUnderTest {
            GitConfig.load(store, "config").expandIncludes { _, _, _ ->
                GitConfig.load(store, "inc")
            }
        }
        runUnderTest { expanded.setString("x", null, "other", "v") }
        runUnderTest { expanded.save(store, "expanded") }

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
        val config = runUnderTest { GitConfig.parse("[section.sub]\n\tkey = value\n") }
        assertEquals("value", runUnderTest { config.getString("section", "sub", "key") })
    }

    @Test
    fun preservesInsertionOrderAndUnknownKeysAcrossRoundTrip() {
        val text = "[core]\n\ta = 1\n\tb = 2\n[unknown]\n\tz = 9\n"
        val config = runUnderTest { GitConfig.parse(text) }
        assertEquals(text, runUnderTest { config.render() })

        runUnderTest { config.setString("core", null, "c", "3") }
        val reparsed = runUnderTest { GitConfig.parse(config.render()) }
        assertEquals("1", runUnderTest { reparsed.getString("core", null, "a") })
        assertEquals("2", runUnderTest { reparsed.getString("core", null, "b") })
        assertEquals("3", runUnderTest { reparsed.getString("core", null, "c") })
        assertEquals("9", runUnderTest { reparsed.getString("unknown", null, "z") })
        assertTrue(
            runUnderTest { reparsed.render() }.indexOf("[core]") < runUnderTest { reparsed.render() }.indexOf("[unknown]")
        )
    }

    @Test
    fun setStringUpdatesTheLastMatchingKeyInPlace() {
        val config = runUnderTest { GitConfig.parse("[core]\n\ta = 1\n\tb = 2\n\ta = 3\n") }
        assertEquals("3", runUnderTest { config.getString("core", null, "a") })
        runUnderTest { config.setString("core", null, "a", "4") }
        assertEquals("[core]\n\ta = 1\n\tb = 2\n\ta = 4\n", runUnderTest { config.render() })
        assertEquals("4", runUnderTest { GitConfig.parse(config.render()) }.getString("core", null, "a"))
    }

    @Test
    fun repeatedSectionsAreSearchedInFileOrderWithTheLastValueWinning() {
        val config = runUnderTest { GitConfig.parse("[core]\n\tbare = true\n[core]\n\tbare = false\n") }
        assertEquals("false", runUnderTest { config.getString("core", null, "bare") })
        assertEquals(false, runUnderTest { config.getBoolean("core", null, "bare") })

        // A key that exists only in an earlier duplicate still resolves.
        runUnderTest { config.setString("core", null, "filemode", "true") }
        val text = runUnderTest { config.render() }
        assertEquals("true", runUnderTest { GitConfig.parse(text) }.getString("core", null, "filemode"))
        assertTrue(text.indexOf("bare = true") < text.indexOf("filemode"))
    }

    @Test
    fun setStringUpdatesTheLastMatchingSectionAndCreatesTheKeyThere() {
        val config = runUnderTest { GitConfig.parse("[core]\n\ta = 1\n[core]\n\tb = 2\n") }
        runUnderTest { config.setString("core", null, "a", "3") }

        val sections = runUnderTest { config.render() }.split("[core]").filter { it.isNotBlank() }
        assertEquals(2, sections.size)
        assertTrue("a = 1" in sections[0])
        assertTrue("a = 3" in sections[1])
        assertEquals("3", runUnderTest { GitConfig.parse(config.render()) }.getString("core", null, "a"))
    }

    @Test
    fun removeDeletesAllValuesAndEmptySections() {
        val config = runUnderTest { GitConfig.parse("[core]\n\ta = 1\n\ta = 2\n\tb = 3\n") }
        assertTrue(runUnderTest { config.remove("core", null, "a") })
        assertNull(runUnderTest { config.getString("core", null, "a") })
        assertEquals("3", runUnderTest { config.getString("core", null, "b") })
        assertFalse(runUnderTest { config.remove("core", null, "a") })
        assertTrue(runUnderTest { config.remove("core", null, "b") })
        assertEquals("", runUnderTest { config.render() })
    }

    @Test
    fun removeDeletesKeysFromEveryDuplicateSectionAndDropsEmptySections() {
        val config = runUnderTest { GitConfig.parse(
            "[core]\n\ta = 1\n\tb = 2\n[core]\n\ta = 3\n\tc = 4\n[other]\n\ta = 5\n"
        ) }
        assertTrue(runUnderTest { config.remove("core", null, "a") })
        assertNull(runUnderTest { config.getString("core", null, "a") })
        assertEquals("5", runUnderTest { config.getString("other", null, "a") })
        assertEquals("[core]\n\tb = 2\n[core]\n\tc = 4\n[other]\n\ta = 5\n", runUnderTest { config.render() })
    }

    @Test
    fun renderQuotesValuesThatNeedItAndRoundTrips() {
        val config = GitConfig()
        val tricky = " leading and trailing  \nwith \"quotes\" and \\slashes\\ #;"
        runUnderTest { config.setString("section", "sub", "value", tricky) }
        val rendered = runUnderTest { config.render() }
        val reparsed = runUnderTest { GitConfig.parse(rendered) }
        assertEquals(tricky, runUnderTest { reparsed.getString("section", "sub", "value") })
    }

    @Test
    fun loadAndSaveUseFileStore() {
        val store = MemoryFileStore()
        assertEquals("", runUnderTest { GitConfig.load(store, "config") }.render())
        assertFailsWith<NoSuchFileException> {
            runUnderTest { GitConfig.load(store, "config", missingOk = false) }
        }

        val config = GitConfig()
        runUnderTest { config.setString("core", null, "repositoryformatversion", "0") }
        runUnderTest { config.save(store, "config") }
        assertTrue(store.exists("config"))
        val loaded = runUnderTest { GitConfig.load(store, "config") }
        assertEquals("0", runUnderTest { loaded.getString("core", null, "repositoryformatversion") })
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
        runUnderTest { local.withFallbacks(listOf(system, global)) }

        assertEquals("Local", runUnderTest { local.getString("user", null, "name") })
        assertEquals("global@example.com", runUnderTest { local.getString("user", null, "email") })
        assertEquals(false, runUnderTest { local.getBoolean("core", null, "filemode") })
        assertFalse(runUnderTest { local.render() }.contains("global@example.com"))

        runUnderTest { local.setString("user", null, "email", "local@example.com") }
        assertEquals("local@example.com", runUnderTest { local.getString("user", null, "email") })
        assertFalse(runUnderTest { local.render() }.contains("system@example.com"))
    }

    @Test
    fun expandIncludesKeepsFileOrderAroundTheDirective() {
        val config = runUnderTest { GitConfig.parse(
            """
            [user]
                email = before@example.com
            [include]
                path = included
            [user]
                email = after@example.com
            """.trimIndent()
        ) }
        val included = runUnderTest { GitConfig.parse("[user]\n\temail = included@example.com\n\tname = Included\n") }
        var calls = 0
        val expanded = runUnderTest {
            config.expandIncludes { section, subsection, value ->
                assertEquals("include", section)
                assertNull(subsection)
                assertEquals("included", value)
                calls++
                included
            }
        }

        assertEquals(1, calls)
        // The later local value wins over included content, while included
        // content comes after the earlier local value.
        assertEquals("after@example.com", runUnderTest { expanded.getString("user", null, "email") })
        assertEquals("Included", runUnderTest { expanded.getString("user", null, "name") })
        assertTrue(runUnderTest { expanded.render() }.contains("[include]"))
    }

    @Test
    fun includesOnlyReturnsPulledInContentWithoutLocalValues() {
        val local = runUnderTest { GitConfig.parse(
            "[user]\n\tname = Local\n[includeIf \"gitdir:/repo/\"]\n\tpath = conditional\n"
        ) }
        val included = runUnderTest { GitConfig.parse("[user]\n\tname = Included\n") }
        val result = runUnderTest {
            local.includesOnly { section, subsection, value ->
                assertTrue(section.equals("includeif", ignoreCase = true), section)
                assertEquals("gitdir:/repo/", subsection)
                assertEquals("conditional", value)
                included
            }
        }

        assertEquals("Included", runUnderTest { result.getString("user", null, "name") })
        assertFalse(runUnderTest { result.render() }.contains("[includeIf"))
        assertFalse(runUnderTest { result.render() }.contains("Local"))
    }

    @Test
    fun inlineIncludesApplyAtDirectivePositionForReads() {
        val local = runUnderTest { GitConfig.parse(
            """
            [user]
                name = Before
            [kgit]
                order = before
            [include]
                path = inc
            [user]
                name = After
            [kgit]
                order = after
            """.trimIndent()
        ) }
        val included = runUnderTest { GitConfig.parse(
            """
            [user]
                name = Included
                email = included@example.com
            [kgit]
                order = included
            """.trimIndent()
        ) }
        val config = runUnderTest {
            local.withInlineIncludes { section, subsection, value ->
                assertEquals("include", section)
                assertNull(subsection)
                assertEquals("inc", value)
                included
            }
        }

        assertEquals("After", runUnderTest { config.getString("user", null, "name") })
        assertEquals(
            listOf("Before", "Included", "After"),
            runUnderTest { config.getAll("user", null, "name") }
        )
        assertEquals("after", runUnderTest { config.getString("kgit", null, "order") })
        assertEquals(
            listOf("before", "included", "after"),
            runUnderTest { config.getAll("kgit", null, "order") }
        )
        // A key defined only by included content resolves regardless of whether
        // the include sits after local values.
        assertEquals(
            "included@example.com",
            runUnderTest { config.getString("user", null, "email") }
        )

        // An include at the end overrides an earlier local value, as in Git's
        // inline expansion, unlike a lower-priority fallback layer.
        val trailingLocal = runUnderTest { GitConfig.parse(
            "[user]\n\tname = Local\n[include]\n\tpath = inc\n"
        ) }
        val trailing = runUnderTest {
            trailingLocal.withInlineIncludes { _, _, _ -> included }
        }
        assertEquals("Included", runUnderTest { trailing.getString("user", null, "name") })
        assertEquals(
            listOf("Local", "Included"),
            runUnderTest { trailing.getAll("user", null, "name") }
        )

        // Reads never render included entries into the local file.
        val rendered = runUnderTest { trailing.render() }
        assertTrue(rendered.contains("[include]"))
        assertTrue(rendered.contains("path = inc"))
        assertFalse(rendered.contains("Included"))
        assertFalse(rendered.contains("included@example.com"))
    }

    @Test
    fun inlineIncludesKeepMutationsAndSaveLocalOnly() {
        val store = MemoryFileStore()
        store.write(
            "config",
            (
                "[core]\n\trepositoryformatversion = 0\n\tfilemode = false\n" +
                    "[user]\n\tname = Local\n" +
                    "[include]\n\tpath = inc\n" +
                    "[extra]\n\tremovable = yes\n"
                ).encodeToByteArray()
        )
        store.write(
            "inc",
            (
                "[user]\n\tname = Included\n\temail = included@example.com\n" +
                    "[kgit]\n\tfromInclude = yes\n"
                ).encodeToByteArray()
        )
        val config = runUnderTest {
            GitConfig.load(store, "config").withInlineIncludes { section, subsection, value ->
                if (section.equals("include", ignoreCase = true) &&
                    subsection == null &&
                    value == "inc"
                ) {
                    GitConfig.load(store, "inc")
                } else {
                    null
                }
            }
        }

        assertEquals("Included", runUnderTest { config.getString("user", null, "name") })
        assertEquals("included@example.com", runUnderTest { config.getString("user", null, "email") })
        assertEquals("yes", runUnderTest { config.getString("kgit", null, "fromInclude") })

        runUnderTest { config.setString("core", null, "filemode", "true") }
        assertTrue(runUnderTest { config.remove("extra", null, "removable") })
        // Mutations invalidate the expanded view and still leave included
        // values resolvable, without adding them to the local entries.
        assertEquals(true, runUnderTest { config.getBoolean("core", null, "filemode") })
        assertEquals("included@example.com", runUnderTest { config.getString("user", null, "email") })
        assertEquals(
            listOf("Local", "Included"),
            runUnderTest { config.getAll("user", null, "name") }
        )

        runUnderTest { config.save(store, "config") }
        val savedBytes = store.read("config")
        val savedText = savedBytes.decodeToString()
        assertTrue(savedText.contains("path = inc"))
        assertFalse(savedText.contains("Included"))
        assertFalse(savedText.contains("fromInclude"))
        assertFalse(savedText.contains("included@example.com"))

        val saved = runUnderTest { GitConfig.load(store, "config") }
        assertEquals(true, runUnderTest { saved.getBoolean("core", null, "filemode") })
        assertEquals("Local", runUnderTest { saved.getString("user", null, "name") })
        assertNull(runUnderTest { saved.getString("user", null, "email") })
        assertNull(runUnderTest { saved.getString("kgit", null, "fromInclude") })
        assertNull(runUnderTest { saved.getString("extra", null, "removable") })
    }

    @Test
    fun malformedInputIsRejected() {
        assertFailsWith<IllegalArgumentException> { runUnderTest { GitConfig.parse("key = value\n") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { GitConfig.parse("[unterminated\n") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { GitConfig.parse("[core]\nkey value\n") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { GitConfig.parse("[core]\nkey = \"unterminated\n") } }
        assertFailsWith<IllegalArgumentException> { runUnderTest { GitConfig.parse("[core]\nkey = bad\\qescape\n") } }
    }

    @Test
    fun longParsingAcceptsTheFullSignedRange() {
        val config = runUnderTest { GitConfig.parse(
            "[x]\n\tmin = -9223372036854775808\n\tmax = 9223372036854775807\n"
        ) }
        assertEquals(Long.MIN_VALUE, runUnderTest { config.getLong("x", null, "min") })
        assertEquals(Long.MAX_VALUE, runUnderTest { config.getLong("x", null, "max") })
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { GitConfig.parse("[x]\n\tover = -9223372036854775809\n") }
                .getLong("x", null, "over")
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { GitConfig.parse("[x]\n\tover = 9223372036854775808\n") }
                .getLong("x", null, "over")
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { GitConfig.parse("[x]\n\tover = 9007199254740992k\n") }.getLong("x", null, "over")
        }
    }

    @Test
    fun listEntriesKeepsFileOrderDuplicatesAndBareValues() {
        val config = runUnderTest { GitConfig.parse(
            "[core]\n\ta = 1\n[other \"Sub\"]\n\tflag\n\ta = 2\n"
        ) }
        val entries = runUnderTest { config.listEntries() }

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
    fun bareVariablesReadAsTrueWhileEntriesKeepTheirImplicitForm() {
        val config = runUnderTest { GitConfig.parse(
            "[feature]\n\tenabled\n\tlegacy = true\n\tenabled = true\n"
        ) }

        assertEquals("true", runUnderTest { config.getString("feature", null, "enabled") })
        assertEquals(true, runUnderTest { config.getBoolean("feature", null, "enabled") })
        assertEquals(
            listOf("true", "true"),
            runUnderTest { config.getAll("feature", null, "enabled") }
        )
        val entries = runUnderTest { config.listEntries() }
        assertEquals(listOf("enabled", "legacy", "enabled"), entries.map { it.key })
        assertEquals(listOf("true", "true", "true"), entries.map { it.value })
        assertEquals(listOf(false, true, true), entries.map { it.hasValue })
        assertEquals(
            "[feature]\n\tenabled\n\tlegacy = true\n\tenabled = true\n",
            runUnderTest { config.render() }
        )
    }

    @Test
    fun getAllReturnsFallbacksBeforeLocalValuesInFileOrder() {
        val system = GitConfig().apply { setString("user", null, "email", "system@example.com") }
        val global = GitConfig().apply {
            addString("user", null, "email", "global-one@example.com")
            addString("user", null, "email", "global-two@example.com")
        }
        val local = GitConfig().apply { setString("user", null, "email", "local@example.com") }
        runUnderTest { local.withFallbacks(listOf(system, global)) }

        assertEquals(
            listOf(
                "system@example.com",
                "global-one@example.com",
                "global-two@example.com",
                "local@example.com"
            ),
            runUnderTest { local.getAll("USER", null, "EMAIL") }
        )
        val localOnly = GitConfig()
        runUnderTest { localOnly.setString("user", null, "email", "local@example.com") }
        assertEquals(listOf("local@example.com"), runUnderTest { localOnly.getAll("user", null, "email") })
    }

    @Test
    fun addStringAppendsInsteadOfReplacing() {
        val config = runUnderTest { GitConfig.parse("[core]\n\ta = 1\n") }
        runUnderTest { config.addString("core", null, "a", "2") }
        runUnderTest { config.addString("core", null, "a", "3") }

        assertEquals(
            "[core]\n\ta = 1\n\ta = 2\n\ta = 3\n",
            runUnderTest { config.render() }
        )
        assertEquals(listOf("1", "2", "3"), runUnderTest { config.getAll("core", null, "a") })
    }

    @Test
    fun renameSectionRerendersHeadersAndKeepsEntryValues() {
        val config = runUnderTest { GitConfig.parse(
            "[a]\n\tk = 1\n[a \"Sub\"]\n\tx = 2\n[b]\n\ty = 3\n"
        ) }

        assertTrue(runUnderTest { config.renameSection("A", "Sub", "renamed", "Other") })
        assertEquals(
            "[a]\n\tk = 1\n[renamed \"Other\"]\n\tx = 2\n[b]\n\ty = 3\n",
            runUnderTest { config.render() }
        )
        assertEquals("2", runUnderTest { config.getString("renamed", "Other", "x") })
        assertFalse(runUnderTest { config.renameSection("missing", null, "no", null) })
        assertTrue(runUnderTest { config.renameSection("A", null, "c", null) })
        assertEquals("1", runUnderTest { config.getString("c", null, "k") })
    }

    @Test
    fun removeSectionDropsOnlyMatchingSections() {
        val config = runUnderTest { GitConfig.parse(
            "[a]\n\tk = 1\n[a \"Sub\"]\n\tx = 2\n[b]\n\ty = 3\n[a]\n\tz = 4\n"
        ) }

        assertTrue(runUnderTest { config.removeSection("a", null) })
        assertEquals("[a \"Sub\"]\n\tx = 2\n[b]\n\ty = 3\n", runUnderTest { config.render() })
        assertFalse(runUnderTest { config.removeSection("a", null) })
        assertFalse(runUnderTest { config.removeSection("a", "sub") })
        assertTrue(runUnderTest { config.removeSection("a", "Sub") })
        assertEquals("[b]\n\ty = 3\n", runUnderTest { config.render() })
    }
}
