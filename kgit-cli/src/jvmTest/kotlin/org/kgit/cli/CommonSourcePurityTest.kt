package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The CLI and core are Kotlin Multiplatform at the source level. Only
 * platform-specific source sets may depend on JVM, POSIX/Native or Okio APIs;
 * importing them (or using them fully qualified) from `commonMain` would
 * silently compile on a JVM-only build while blocking the JS / Native / Wasm
 * hosts.
 */
class CommonSourcePurityTest {
    @Test
    fun commonMainHasNoPlatformSpecificImportsOrReferences() {
        val violations = mutableListOf<String>()
        for (module in listOf("kgit-cli", "kgit-core")) {
            val commonMain = findCommonMain(module)
            assertTrue(
                Files.isDirectory(commonMain),
                "expected $module commonMain at $commonMain " +
                    "(test working directory: ${System.getProperty("user.dir")})"
            )
            Files.walk(commonMain).use { stream ->
                stream.filter { it.toString().endsWith(".kt") }
                    .sorted()
                    .forEach { file ->
                        val relative = commonMain.relativize(file)
                        findForbiddenReferences(Files.readString(file)).forEach { reference ->
                            violations.add(
                                "$module/$relative:${reference.line}: " +
                                    "${reference.pattern} in ${reference.lineText}"
                            )
                        }
                    }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "commonMain must not use platform-specific APIs:\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun detectorFlagsForbiddenImportsAndFullyQualifiedReferences() {
        val source = listOf(
            "import java.nio.file.Files",
            "import javax.annotation.Resource",
            "import platform.posix.read",
            "import kotlinx.cinterop.addressOf",
            "import okio.Buffer",
            "val path: java.nio.file.Path? = null",
            "val home = platform.posix.getenv(\"HOME\")",
            "val pinned = kotlinx.cinterop.usePinned { }",
            "val buffer = okio.Buffer()",
            "val javaxThing = javax.inject.Inject()"
        ).joinToString("\n")

        val references = findForbiddenReferences(source)

        assertEquals(
            listOf(
                "java.@1",
                "javax.@2",
                "platform.@3",
                "kotlinx.cinterop@4",
                "okio.@5",
                "java.@6",
                "platform.@7",
                "kotlinx.cinterop@8",
                "okio.@9",
                "javax.@10"
            ),
            references.map { "${it.pattern}@${it.line}" }
        )
    }

    @Test
    fun detectorIgnoresCommentsStringLiteralsAndCharLiterals() {
        val source = listOf(
            "// import java.nio.file.Files",
            "// okio.Buffer platform.posix.read kotlinx.cinterop.addressOf",
            "/*",
            " * javax.inject.Inject and java.time.Instant",
            " /* nested okio.Buffer */",
            " */",
            "val text = \"java.nio.file.Path and platform.posix.read\"",
            "val raw = \"\"\"okio.Buffer kotlinx.cinterop.memScoped\"\"\"",
            "val quote = \"escaped \\\" java.lang.String\"",
            "val ch = '\"'",
            "val notPrefixed = myjava.Foo()",
            "val ordinary = \"plain text\""
        ).joinToString("\n")

        assertEquals(emptyList(), findForbiddenReferences(source))
    }

    private fun findCommonMain(module: String): Path {
        var directory = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (true) {
            if (directory.fileName?.toString() == module) {
                val direct = directory.resolve("src/commonMain")
                if (Files.isDirectory(direct)) return direct
            }
            val nested = directory.resolve("$module/src/commonMain")
            if (Files.isDirectory(nested)) return nested
            directory = directory.parent ?: return directory.resolve("$module/src/commonMain")
        }
    }

    private data class ForbiddenReference(
        val line: Int,
        val pattern: String,
        val lineText: String
    )

    private fun findForbiddenReferences(source: String): List<ForbiddenReference> {
        val codeOnly = stripCommentsAndStringLiterals(source)
        val originalLines = source.split('\n')
        val references = mutableListOf<ForbiddenReference>()
        for (match in FORBIDDEN_API.findAll(codeOnly)) {
            val line = codeOnly.lineNumberAt(match.range.first)
            references.add(
                ForbiddenReference(
                    line = line,
                    pattern = match.value,
                    lineText = originalLines.getOrElse(line - 1) { "" }.trim()
                )
            )
        }
        return references
    }

    /**
     * Replaces comments and string/char literals with spaces while preserving
     * newlines, so line numbers stay accurate and prose such as
     * `` `java.nio.file.Path` `` in KDoc is not mistaken for a reference.
     */
    private fun stripCommentsAndStringLiterals(source: String): String {
        val output = StringBuilder(source.length)
        var index = 0

        fun blank(char: Char) {
            output.append(if (char == '\n') '\n' else ' ')
        }

        while (index < source.length) {
            val char = source[index]
            val next = source.getOrNull(index + 1)

            if (char == '/' && next == '/') {
                while (index < source.length && source[index] != '\n') {
                    blank(source[index])
                    index++
                }
                continue
            }
            if (char == '/' && next == '*') {
                var depth = 1
                blank('/')
                blank('*')
                index += 2
                while (index < source.length && depth > 0) {
                    val current = source[index]
                    if (current == '/' && source.getOrNull(index + 1) == '*') {
                        depth++
                        blank('/')
                        blank('*')
                        index += 2
                    } else if (current == '*' && source.getOrNull(index + 1) == '/') {
                        depth--
                        blank('*')
                        blank('/')
                        index += 2
                    } else {
                        blank(current)
                        index++
                    }
                }
                continue
            }
            if (char == '"' && next == '"' && source.getOrNull(index + 2) == '"') {
                blank('"')
                blank('"')
                blank('"')
                index += 3
                while (index < source.length) {
                    if (source[index] == '"' &&
                        source.getOrNull(index + 1) == '"' &&
                        source.getOrNull(index + 2) == '"'
                    ) {
                        blank('"')
                        blank('"')
                        blank('"')
                        index += 3
                        break
                    }
                    blank(source[index])
                    index++
                }
                continue
            }
            if (char == '"' || char == '\'') {
                val quote = char
                blank(quote)
                index++
                while (index < source.length) {
                    val current = source[index]
                    if (current == '\\') {
                        blank(current)
                        index++
                        if (index < source.length) {
                            blank(source[index])
                            index++
                        }
                    } else {
                        blank(current)
                        index++
                        if (current == quote) break
                    }
                }
                continue
            }
            output.append(char)
            index++
        }
        return output.toString()
    }

    private fun String.lineNumberAt(offset: Int): Int {
        var line = 1
        for (index in 0 until offset) {
            if (this[index] == '\n') line++
        }
        return line
    }

    private companion object {
        val FORBIDDEN_API = Regex(
            """(?<![A-Za-z0-9_$])(?:java\.|javax\.|platform\.|okio\.|kotlinx\.cinterop(?![A-Za-z0-9_$]))"""
        )
    }
}
