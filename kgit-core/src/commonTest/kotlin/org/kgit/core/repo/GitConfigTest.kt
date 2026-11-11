package org.kgit.core.repo

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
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
    fun acceptsAllGitBooleanSpellings() {
        val config = GitConfig()
        val trueValues = listOf("true", "yes", "on", "1", "TRUE")
        val falseValues = listOf("false", "no", "off", "0", "No")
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
        val config = GitConfig.parse("[core]\n\trepositoryformatversion = 0\n\tcount = 42\n")
        assertEquals(0, config.getInt("core", null, "repositoryformatversion"))
        assertEquals(42, config.getInt("core", null, "count"))

        config.setString("core", null, "count", "many")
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
    fun malformedInputIsRejected() {
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("key = value\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[unterminated\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[core]\nkey value\n") }
        assertFailsWith<IllegalArgumentException> { GitConfig.parse("[core]\nkey = \"unterminated\n") }
    }
}
