package org.kgit.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The CLI is Kotlin Multiplatform at the source level. Only `jvmMain` is allowed
 * to use JVM APIs; a `java.*` import in commonMain would silently compile while
 * the module has just a JVM target and block the Phase 2 JS / Native / Wasm
 * hosts.
 */
class CommonSourcePurityTest {
    @Test
    fun commonMainHasNoJvmImports() {
        val commonMain = findCommonMain()
        assertTrue(
            Files.isDirectory(commonMain),
            "expected commonMain at $commonMain (test working directory: ${System.getProperty("user.dir")})"
        )

        val violations = mutableListOf<String>()
        Files.walk(commonMain).use { stream ->
            stream.filter { it.toString().endsWith(".kt") }.forEach { file ->
                Files.readAllLines(file).forEachIndexed { index, line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("import java.") ||
                        trimmed.startsWith("import javax.")
                    ) {
                        violations.add("${file.fileName}:${index + 1}: $trimmed")
                    }
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "commonMain must not import JVM APIs:\n${violations.joinToString("\n")}"
        )
    }

    private fun findCommonMain(): Path {
        var directory = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (true) {
            val direct = directory.resolve("src/commonMain")
            if (Files.isDirectory(direct)) return direct
            val nested = directory.resolve("kgit-cli/src/commonMain")
            if (Files.isDirectory(nested)) return nested
            directory = directory.parent ?: return direct
        }
    }
}
