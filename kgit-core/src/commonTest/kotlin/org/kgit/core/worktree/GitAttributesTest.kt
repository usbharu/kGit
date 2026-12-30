package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.repo.GitConfig
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class GitAttributesTest {
    private val store = MemoryFileStore()

    private fun write(path: String, text: String) {
        store.write(path, text.encodeToByteArray())
    }

    private fun attributes(
        configure: GitConfig.() -> Unit = {}
    ): GitAttributes {
        val config = GitConfig()
        config.configure()
        return GitAttributes(store, config)
    }

    private fun assertConverted(
        attributes: GitAttributes,
        path: String,
        eol: LineEnding,
        text: Boolean = true
    ) {
        val resolved = runUnderTest { attributes.attributesFor(path, "line\n".encodeToByteArray()) }
        assertEquals(text, resolved.isText, "isText for $path")
        assertEquals(if (text) eol else null, resolved.eol, "eol for $path")
    }

    @Test
    fun laterPatternsAndDeeperAttributeFilesOverrideEarlierOnes() {
        write(
            ".gitattributes",
            """
            *.txt text eol=crlf
            root.txt text eol=lf
            !keep.md text eol=crlf
            # a comment is ignored
            *.log text eol=lf
            """.trimIndent()
        )
        write(
            "sub/.gitattributes",
            """
            *.txt text eol=lf
            special.txt text eol=crlf
            *.log -text
            """.trimIndent()
        )
        val attributes = attributes()

        // The root pattern has no slash, so it also matches below sub/.
        assertConverted(attributes, "root.txt", LineEnding.LF)
        assertConverted(attributes, "sub/root.txt", LineEnding.LF)
        // Last matching line in the root file wins.
        assertConverted(attributes, "other/deep/x.txt", LineEnding.CRLF)
        // The deeper file overrides the root for its directory.
        assertConverted(attributes, "sub/a.txt", LineEnding.LF)
        assertConverted(attributes, "sub/deep/a.txt", LineEnding.LF)
        // A later line in the deeper file overrides its own earlier pattern.
        assertConverted(attributes, "sub/special.txt", LineEnding.CRLF)
        // A deeper -text overrides a shallower text attribute.
        assertConverted(attributes, "sub/x.log", LineEnding.LF, text = false)
        assertConverted(attributes, "x.log", LineEnding.LF)
        // Negative patterns are forbidden in attributes files and are ignored.
        assertFalse(runUnderTest { attributes.attributesFor("keep.md") }.isText)
    }

    @Test
    fun binaryAndMinusMergeDisableThreeWayTextMerge() {
        write(
            ".gitattributes",
            """
            *.bin binary
            *.txt -merge
            *.md merge
            override.txt -merge merge
            """.trimIndent()
        )
        val attributes = attributes()

        assertTrue(runUnderTest { attributes.isMergeDisabled("x.bin") })
        assertTrue(runUnderTest { attributes.isMergeDisabled("x.txt") })
        assertFalse(runUnderTest { attributes.isMergeDisabled("x.md") })
        assertFalse(runUnderTest { attributes.isMergeDisabled("override.txt") })
        // `binary` implies -merge, but -diff is tracked separately.
        assertTrue(runUnderTest { attributes.isDiffDisabled("x.bin") })
    }

    @Test
    fun unsetMergeAndUnsetBinaryFollowGitAttributeStack() {
        write(
            ".gitattributes",
            """
            *.unset-binary binary !binary
            *.explicit-text text eol=crlf
            *.explicit-text !binary
            *.binary-minus-merge binary -merge !binary
            *.binary-unset-merge binary !merge
            *.binary-then-text binary text eol=crlf
            *.text-then-binary text binary
            *.minus-merge -merge
            *.unset-merge !merge
            *.merge-text merge=text
            *.override-merge -merge merge
            *.override-unset -merge !merge
            """.trimIndent()
        )
        val inputAttributes = GitAttributes(
            store,
            GitConfig().apply { setString("core", null, "autocrlf", "input") }
        )
        val lf = "a\n".encodeToByteArray()

        // `!binary` removes the macro's -text/-diff/-merge; text becomes
        // unspecified again, so core.autocrlf=input applies.
        assertTrue(runUnderTest { inputAttributes.attributesFor("x.unset-binary", lf) }.isText)
        assertFalse(runUnderTest { inputAttributes.isDiffDisabled("x.unset-binary") })
        assertFalse(runUnderTest { inputAttributes.isMergeDisabled("x.unset-binary") })

        // Explicit assignments made before the macro survive !binary.
        val explicitText = runUnderTest {
            attributes { setString("core", null, "eol", "lf") }
                .attributesFor("x.explicit-text", lf)
        }
        assertTrue(explicitText.isText)
        assertEquals(LineEnding.CRLF, explicitText.eol)

        val binaryThenMinusMerge = "x.binary-minus-merge"
        assertTrue(runUnderTest { inputAttributes.attributesFor(binaryThenMinusMerge, lf) }.isText)
        assertFalse(runUnderTest { inputAttributes.isDiffDisabled(binaryThenMinusMerge) })
        assertTrue(runUnderTest { inputAttributes.isMergeDisabled(binaryThenMinusMerge) })

        // `!merge` restores unspecified merge while leaving text/diff alone.
        assertFalse(runUnderTest { inputAttributes.attributesFor("x.binary-unset-merge", lf) }.isText)
        assertTrue(runUnderTest { inputAttributes.isDiffDisabled("x.binary-unset-merge") })
        assertFalse(runUnderTest { inputAttributes.isMergeDisabled("x.binary-unset-merge") })

        // A field after `binary` overrides only that attribute; later `binary`
        // overrides fields that appeared before it.
        val binaryThenText = runUnderTest {
            inputAttributes.attributesFor("x.binary-then-text", lf)
        }
        assertTrue(binaryThenText.isText)
        assertEquals(LineEnding.CRLF, binaryThenText.eol)
        assertTrue(runUnderTest { inputAttributes.isDiffDisabled("x.binary-then-text") })
        assertTrue(runUnderTest { inputAttributes.isMergeDisabled("x.binary-then-text") })
        assertFalse(runUnderTest { inputAttributes.attributesFor("x.text-then-binary", lf) }.isText)
        assertTrue(runUnderTest { inputAttributes.isDiffDisabled("x.text-then-binary") })

        assertTrue(runUnderTest { inputAttributes.isMergeDisabled("x.minus-merge") })
        assertFalse(runUnderTest { inputAttributes.isMergeDisabled("x.unset-merge") })
        assertFalse(runUnderTest { inputAttributes.isMergeDisabled("x.merge-text") })
        assertFalse(runUnderTest { inputAttributes.isMergeDisabled("x.override-merge") })
        assertFalse(runUnderTest { inputAttributes.isMergeDisabled("x.override-unset") })
    }

    @Test
    fun unionAndCustomMergeDriversFailClosedInsteadOfTextMerging() {
        write(
            ".gitattributes",
            """
            *.union merge=union
            *.custom merge=my-driver
            *.cleared merge=union !merge
            *.cleared-custom merge=my-driver -merge
            """.trimIndent()
        )
        val attributes = attributes()

        for ((path, driver) in listOf(
            "f.union" to "union",
            "f.custom" to "my-driver"
        )) {
            val failure = assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { attributes.isMergeDisabled(path) }
            }
            assertEquals(path, failure.path)
            assertEquals("merge", failure.attribute)
            assertEquals(driver, failure.value)
            assertTrue(failure.message!!.contains("merge=$driver"))
        }
        assertFalse(runUnderTest { attributes.isMergeDisabled("f.cleared") })
        // `-merge` after a custom driver selects the built-in binary driver,
        // which Git gives priority over the custom driver.
        assertTrue(runUnderTest { attributes.isMergeDisabled("f.cleared-custom") })
        // The unsupported driver only blocks merging; clean/smudge stay usable.
        assertContentEquals(
            "a\n".encodeToByteArray(),
            runUnderTest { attributes.clean("f.union", "a\n".encodeToByteArray()) }
        )
    }

    @Test
    fun attributePatternsSupportPosixCharacterClasses() {
        write(
            ".gitattributes",
            """
            data[[:digit:]].txt text eol=crlf
            data[[:alpha:]].log -text
            """.trimIndent()
        )
        val attributes = attributes()

        assertConverted(attributes, "data1.txt", LineEnding.CRLF)
        assertConverted(attributes, "sub/data9.txt", LineEnding.CRLF)
        assertConverted(attributes, "datax.txt", LineEnding.LF, text = false)
        assertConverted(attributes, "datax.log", LineEnding.LF, text = false)
        assertConverted(attributes, "data1.log", LineEnding.LF, text = false)
    }

    @Test
    fun cQuotedAttributePatternsAcceptSpacesAndEscapes() {
        write(
            ".gitattributes",
            """
            "a b.txt" text eol=crlf
            "tab\tname.txt" text eol=crlf
            """.trimIndent()
        )
        val attributes = attributes()

        assertConverted(attributes, "a b.txt", LineEnding.CRLF)
        assertConverted(attributes, "tab\tname.txt", LineEnding.CRLF)
        assertConverted(attributes, "a", LineEnding.LF, text = false)
        assertConverted(attributes, "b.txt", LineEnding.LF, text = false)
    }

    @Test
    fun binaryMinusTextAndAutoDetectionSkipConversion() {
        write(
            ".gitattributes",
            """
            *.bin binary
            *.raw -text
            *.auto text=auto
            *.text text
            """.trimIndent()
        )
        val attributes = attributes()
        val crlf = "a\r\nb\r\n".encodeToByteArray()
        val lf = "a\nb\n".encodeToByteArray()

        assertContentEquals(crlf, runUnderTest { attributes.clean("x.bin", crlf) })
        assertContentEquals(crlf, runUnderTest { attributes.clean("x.raw", crlf) })
        assertContentEquals(lf, runUnderTest { attributes.clean("x.auto", crlf) })
        assertContentEquals(lf, runUnderTest { attributes.clean("x.text", crlf) })

        val binary = byteArrayOf('a'.code.toByte(), 0, '\r'.code.toByte(), '\n'.code.toByte())
        assertContentEquals(binary, runUnderTest { attributes.clean("x.auto", binary) })
        assertContentEquals(binary, runUnderTest { attributes.smudge("x.auto", binary) })

        assertFalse(runUnderTest { attributes.attributesFor("x.bin", crlf) }.isText)
        assertFalse(runUnderTest { attributes.attributesFor("x.raw", crlf) }.isText)
        assertTrue(runUnderTest { attributes.attributesFor("x.auto", crlf) }.isText)
        assertFalse(runUnderTest { attributes.attributesFor("x.auto", binary) }.isText)
        // The binary macro also implies -diff even without NUL bytes.
        assertTrue(runUnderTest { attributes.isDiffDisabled("x.bin") })
        assertFalse(runUnderTest { attributes.isDiffDisabled("x.text") })

        // eol=crlf enables conversion on its own, even with autocrlf=false.
        write("eol/.gitattributes", "*.dat eol=crlf\n")
        val eolAttributes = attributes()
        assertContentEquals(
            "a\r\nb\r\n".encodeToByteArray(),
            runUnderTest { eolAttributes.smudge("eol/x.dat", lf) }
        )
        assertContentEquals(lf, runUnderTest { eolAttributes.clean("eol/x.dat", crlf) })
        // -text wins over an eol attribute regardless of order.
        write("eol/.gitattributes", "*.dat eol=crlf -text\n")
        val minusTextAttributes = attributes()
        assertContentEquals(lf, runUnderTest { minusTextAttributes.smudge("eol/x.dat", lf) })
    }

    @Test
    fun textAutoWithExplicitEolSkipsBinaryDetectionBeforeEol() {
        write(
            ".gitattributes",
            """
            *.auto-crlf text=auto eol=crlf
            *.auto-lf text=auto eol=lf
            """.trimIndent()
        )
        val attributes = attributes()
        val binary = byteArrayOf(
            'a'.code.toByte(),
            0,
            'b'.code.toByte(),
            '\r'.code.toByte(),
            '\n'.code.toByte(),
            'c'.code.toByte(),
            '\n'.code.toByte()
        )
        val crlf = "one\r\ntwo\r\n".encodeToByteArray()
        val lf = "one\ntwo\n".encodeToByteArray()

        for (path in listOf("x.auto-crlf", "x.auto-lf")) {
            val resolved = runUnderTest { attributes.attributesFor(path, binary) }
            assertFalse(resolved.isText, "$path binary isText")
            assertEquals(null, resolved.eol, "$path binary eol")
            assertContentEquals(binary, runUnderTest { attributes.clean(path, binary) })
            assertContentEquals(binary, runUnderTest { attributes.smudge(path, binary) })
            assertContentEquals(lf, runUnderTest { attributes.clean(path, crlf) })
        }
        assertTrue(runUnderTest { attributes.attributesFor("x.auto-crlf", crlf) }.isText)
        assertEquals(
            LineEnding.CRLF,
            runUnderTest { attributes.attributesFor("x.auto-crlf", crlf) }.eol
        )
        assertEquals(
            LineEnding.LF,
            runUnderTest { attributes.attributesFor("x.auto-lf", crlf) }.eol
        )
        assertFalse(runUnderTest { attributes.attributesFor("x.auto-crlf", null) }.isText)
        assertContentEquals(
            crlf,
            runUnderTest { attributes.smudge("x.auto-crlf", lf) }
        )
        assertContentEquals(
            lf,
            runUnderTest { attributes.smudge("x.auto-lf", lf) }
        )
    }

    @Test
    fun autocrlfAndCoreEolFollowGitPrecedence() {
        val crlf = "a\r\nb\r\n".encodeToByteArray()
        val lf = "a\nb\n".encodeToByteArray()

        val trueConfig = GitConfig().apply {
            setString("core", null, "autocrlf", "true")
        }
        val trueAttributes = GitAttributes(store, trueConfig)
        assertContentEquals(lf, runUnderTest { trueAttributes.clean("f.txt", crlf) })
        assertContentEquals(crlf, runUnderTest { trueAttributes.smudge("f.txt", lf) })
        assertContentEquals(
            "a\r\nb\r\n".encodeToByteArray(),
            runUnderTest { trueAttributes.smudge("f.txt", "a\r\nb\n".encodeToByteArray()) }
        )
        // NUL bytes mark the content as binary when text comes from autocrlf.
        val binary = byteArrayOf('a'.code.toByte(), 0, '\r'.code.toByte(), '\n'.code.toByte())
        assertContentEquals(binary, runUnderTest { trueAttributes.clean("b.bin", binary) })

        val inputConfig = GitConfig().apply {
            setString("core", null, "autocrlf", "input")
        }
        val inputAttributes = GitAttributes(store, inputConfig)
        assertContentEquals(lf, runUnderTest { inputAttributes.clean("f.txt", crlf) })
        assertContentEquals(lf, runUnderTest { inputAttributes.smudge("f.txt", lf) })

        val falseConfig = GitConfig().apply {
            setString("core", null, "autocrlf", "false")
        }
        val falseAttributes = GitAttributes(store, falseConfig)
        assertContentEquals(crlf, runUnderTest { falseAttributes.clean("f.txt", crlf) })
        assertContentEquals(lf, runUnderTest { falseAttributes.smudge("f.txt", lf) })

        // core.eol does not override autocrlf=true for explicitly text paths.
        trueConfig.setString("core", null, "eol", "lf")
        write(".gitattributes", "*.txt text\n")
        assertContentEquals(
            crlf,
            runUnderTest { GitAttributes(store, trueConfig).smudge("a.txt", lf) }
        )

        // core.eol applies to explicitly text paths when autocrlf is false.
        store.write(".gitattributes", "*.txt text\n".encodeToByteArray())
        falseConfig.setString("core", null, "eol", "crlf")
        val coreEolAttributes = GitAttributes(store, falseConfig)
        assertContentEquals(crlf, runUnderTest { coreEolAttributes.smudge("a.txt", lf) })
        assertContentEquals(lf, runUnderTest { coreEolAttributes.clean("a.txt", crlf) })

        // The platform default is used when core.eol is unset.
        val windows = GitAttributes(store, GitConfig(), isWindows = true)
        assertContentEquals(crlf, runUnderTest { windows.smudge("a.txt", lf) })
    }

    @Test
    fun patternsSupportDirectoryGlobsClassesAndDoubleStars() {
        write(
            ".gitattributes",
            """
            dir/*.txt text eol=crlf
            docs/**/*.md text eol=crlf
            file?[0-9].dat text eol=crlf
            literal[.]txt text eol=crlf
            /anchored.txt text eol=crlf
            star/a**b.txt text eol=crlf
            directory-only/ text eol=crlf
            """.trimIndent()
        )
        val attributes = attributes()

        assertConverted(attributes, "dir/a.txt", LineEnding.CRLF)
        // A single * does not cross a directory boundary.
        assertConverted(attributes, "dir/deep/a.txt", LineEnding.LF, text = false)
        assertConverted(attributes, "docs/a.md", LineEnding.CRLF)
        assertConverted(attributes, "docs/x/y/a.md", LineEnding.CRLF)
        assertConverted(attributes, "file12.dat", LineEnding.CRLF)
        assertConverted(attributes, "file1A.dat", LineEnding.LF, text = false)
        assertConverted(attributes, "literal.txt", LineEnding.CRLF)
        // A leading slash anchors the pattern at the attributes file's directory.
        assertConverted(attributes, "anchored.txt", LineEnding.CRLF)
        assertConverted(attributes, "sub/anchored.txt", LineEnding.LF, text = false)
        // Non-special consecutive asterisks behave like a single `*`.
        assertConverted(attributes, "star/axxb.txt", LineEnding.CRLF)
        assertConverted(attributes, "star/a/x/b.txt", LineEnding.LF, text = false)
        // Git documents trailing-slash patterns as pointless in attributes
        // files; they never match files below the directory.
        assertConverted(
            attributes,
            "directory-only/x.txt",
            LineEnding.LF,
            text = false
        )
    }

    @Test
    fun attributesFileItselfIsSubjectToConversion() {
        write(".gitattributes", "* text eol=crlf\n")
        val attributes = attributes()
        val lf = "*.css text\n".encodeToByteArray()
        val crlf = "*.css text\r\n".encodeToByteArray()

        assertTrue(runUnderTest { attributes.attributesFor(".gitattributes", crlf) }.isText)
        assertContentEquals(lf, runUnderTest { attributes.clean(".gitattributes", crlf) })
        assertContentEquals(crlf, runUnderTest { attributes.smudge(".gitattributes", lf) })
    }

    @Test
    fun identAttributeFailsClosedInsteadOfSilentlyIgnoringKeywordExpansion() {
        write(".gitattributes", "*.id ident\n*.plain -ident\n")
        val attributes = attributes()
        val data = "\$Id\$\n".encodeToByteArray()

        val failure = assertFailsWith<UnsupportedGitAttributeException> {
            runUnderTest { attributes.clean("f.id", data) }
        }
        assertEquals("f.id", failure.path)
        assertEquals("ident", failure.attribute)
        assertFailsWith<UnsupportedGitAttributeException> {
            runUnderTest { attributes.smudge("f.id", data) }
        }
        // An explicit `-ident` unsets the attribute and stays usable.
        assertContentEquals(data, runUnderTest { attributes.clean("f.plain", data) })
    }

    @Test
    fun attrMacroDefinitionsFailClosedAndAreNeverAppliedAsPatterns() {
        write(
            ".gitattributes",
            """
            [attr]mine -text -diff
            *.txt mine
            """.trimIndent()
        )
        val attributes = attributes()
        val data = "a\nb\n".encodeToByteArray()

        val failure = assertFailsWith<UnsupportedGitAttributeException> {
            runUnderTest { attributes.clean("a.txt", data) }
        }
        assertEquals("a.txt", failure.path)
        assertEquals("[attr]", failure.attribute)
        assertEquals("mine", failure.value)

        // A macro line is not compiled as a pattern: a path that would match
        // the broken character-class interpretation must fail instead of
        // silently receiving -text/-diff.
        write(".gitattributes", "[attr]mine -text\n")
        val macroOnly = attributes()
        val other = assertFailsWith<UnsupportedGitAttributeException> {
            runUnderTest { macroOnly.clean("amine", data) }
        }
        assertEquals("[attr]", other.attribute)
    }

    @Test
    fun filterAndWorkingTreeEncodingFailClosedInsteadOfBeingIgnored() {
        write(
            ".gitattributes",
            """
            *.dat filter=up
            *.bare-filter filter
            *.enc working-tree-encoding=UTF-16
            *.enc2 working-tree-encoding
            *.plain text eol=lf
            """.trimIndent()
        )
        val attributes = attributes()
        val data = "hello\r\n".encodeToByteArray()

        val filterFailure = assertFailsWith<UnsupportedGitAttributeException> {
            runUnderTest { attributes.clean("f.dat", data) }
        }
        assertEquals("f.dat", filterFailure.path)
        assertEquals("filter", filterFailure.attribute)
        assertEquals("up", filterFailure.value)
        assertTrue(filterFailure.message!!.contains("filter=up"))
        assertTrue(filterFailure.message!!.contains("f.dat"))

        // smudge is equally unsafe: writing the blob as-is would lose the
        // conversion Git would perform on checkout.
        assertEquals(
            "filter",
            assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { attributes.smudge("f.dat", data) }
            }.attribute
        )
        assertEquals(
            "",
            assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { attributes.clean("f.bare-filter", data) }
            }.value
        )
        assertEquals(
            "working-tree-encoding=UTF-16",
            assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { attributes.clean("f.enc", data) }
            }.let { "${it.attribute}=${it.value}" }
        )
        assertEquals(
            "",
            assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { attributes.clean("f.enc2", data) }
            }.value
        )

        // Unaffected paths keep their ordinary end-of-line conversion.
        assertContentEquals(
            "hello\n".encodeToByteArray(),
            runUnderTest { attributes.clean("f.plain", data) }
        )

        // Git's attribute stack lets a later line unset the unsupported value.
        write(
            ".gitattributes",
            """
            *.dat filter=up
            *.dat -filter
            *.enc working-tree-encoding=UTF-16
            *.enc !working-tree-encoding
            """.trimIndent()
        )
        val unset = attributes()
        assertContentEquals(data, runUnderTest { unset.clean("f.dat", data) })
        assertContentEquals(data, runUnderTest { unset.clean("f.enc", data) })
    }

    @Test
    fun infoAttributesOverrideWorkTreeFilesAndCanUnsetUnsupportedValues() {
        val gitDir = MemoryFileStore()
        write(".gitattributes", "*.dat -filter\na.txt text eol=crlf\n")
        gitDir.write(
            "info/attributes",
            "*.dat filter=up\n*.enc working-tree-encoding=UTF-16\na.txt -text\n"
                .encodeToByteArray()
        )
        val attributes = GitAttributes(store, GitConfig(), gitDir = gitDir)
        val data = "hello\r\n".encodeToByteArray()

        // info/attributes wins over the root .gitattributes, even when the
        // latter unsets the filter.
        val filterFailure = assertFailsWith<UnsupportedGitAttributeException> {
            runUnderTest { attributes.clean("deep/f.dat", data) }
        }
        assertEquals("filter", filterFailure.attribute)
        assertEquals("up", filterFailure.value)
        assertEquals(
            "working-tree-encoding",
            assertFailsWith<UnsupportedGitAttributeException> {
                runUnderTest { attributes.clean("f.enc", data) }
            }.attribute
        )
        // The same precedence applies to ordinary attributes: info's -text
        // overrides the working tree's eol=crlf.
        assertFalse(runUnderTest { attributes.attributesFor("a.txt") }.isText)

        // A later -filter in info/attributes clears a filter set by the
        // working-tree file, not just one set by the same info file.
        write(".gitattributes", "*.dat filter=up\n")
        gitDir.write("info/attributes", "*.dat -filter\n".encodeToByteArray())
        assertContentEquals(
            data,
            runUnderTest { GitAttributes(store, GitConfig(), gitDir = gitDir).clean("f.dat", data) }
        )
    }
}
