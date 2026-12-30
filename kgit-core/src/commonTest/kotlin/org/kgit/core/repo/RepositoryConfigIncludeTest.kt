package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class RepositoryConfigIncludeTest {
    @Test
    fun repositoryOpenEvaluatesIncludesInlineAndSavesOnlyLocalEntries() {
        val gitDir = MemoryFileStore()
        val workTree = MemoryFileStore()
        runUnderTest { Repository.init(gitDir, workTree) }
        gitDir.write(
            "config",
            (
                "[core]\n\trepositoryformatversion = 0\n\tfilemode = true\n\tbare = false\n" +
                    "[user]\n\tname = Before\n" +
                    "[kgit]\n\torder = before\n\tincludeWins = local\n" +
                    "[include]\n\tpath = extra.inc\n" +
                    "[user]\n\tname = After\n" +
                    "[kgit]\n\torder = after\n"
                ).encodeToByteArray()
        )
        gitDir.write(
            "extra.inc",
            (
                "[user]\n\tname = Included\n\temail = inc@example.com\n" +
                    "[kgit]\n\torder = included\n\tincludeWins = included\n\tfromInclude = yes\n"
                ).encodeToByteArray()
        )
        val global = runUnderTest {
            GitConfig.parse(
                "[user]\n\tname = Global\n\temail = global@example.com\n" +
                    "[kgit]\n\tfromInclude = global\n\tglobalOnly = yes\n"
            )
        }
        val resolver = object : RepositoryConfigIncludeResolver {
            override fun resolve(section: String, subsection: String?, value: String): GitConfig? =
                if (section.equals("include", ignoreCase = true) &&
                    subsection == null &&
                    value == "extra.inc"
                ) {
                    GitConfig.load(gitDir, "extra.inc")
                } else {
                    null
                }

            override fun forWorktreeConfig(): RepositoryConfigIncludeResolver = this
        }

        val repository = runUnderTest {
            Repository.open(
                gitDir,
                workTree,
                externalConfigs = listOf(global),
                localConfigIncludeResolver = resolver
            )
        }
        val config = repository.config

        // Later local entries override included content ...
        assertEquals("After", runUnderTest { config.getString("user", null, "name") })
        assertEquals("after", runUnderTest { config.getString("kgit", null, "order") })
        // ... while included content overrides earlier local values and
        // lower-priority external layers.
        assertEquals("included", runUnderTest { config.getString("kgit", null, "includeWins") })
        assertEquals("yes", runUnderTest { config.getString("kgit", null, "fromInclude") })
        assertEquals("inc@example.com", runUnderTest { config.getString("user", null, "email") })
        assertEquals("yes", runUnderTest { config.getString("kgit", null, "globalOnly") })
        assertEquals(
            listOf("before", "included", "after"),
            runUnderTest { config.getAll("kgit", null, "order") }
        )
        assertEquals(
            listOf("Global", "Before", "Included", "After"),
            runUnderTest { config.getAll("user", null, "name") }
        )
        // The include directive itself stays visible to writes and renders;
        // included sections do not leak into listEntries.
        assertTrue(
            runUnderTest { config.listEntries() }.any {
                it.section.equals("include", ignoreCase = true) && it.value == "extra.inc"
            }
        )
        assertTrue(
            runUnderTest { config.listEntries() }.none { it.key == "fromInclude" }
        )

        runUnderTest { config.setString("kgit", null, "added", "local") }
        runUnderTest { repository.saveConfig() }

        val savedBytes = gitDir.read("config")
        val savedText = savedBytes.decodeToString()
        assertTrue(savedText.contains("path = extra.inc"))
        assertTrue(savedText.contains("added = local"))
        assertFalse(savedText.contains("Included"))
        assertFalse(savedText.contains("inc@example.com"))
        assertFalse(savedText.contains("fromInclude"))

        val saved = runUnderTest { GitConfig.load(gitDir, "config") }
        assertEquals("After", runUnderTest { saved.getString("user", null, "name") })
        assertNull(runUnderTest { saved.getString("user", null, "email") })
        assertNull(runUnderTest { saved.getString("kgit", null, "fromInclude") })
        assertEquals("local", runUnderTest { saved.getString("kgit", null, "added") })
        assertEquals("local", runUnderTest { saved.getString("kgit", null, "includeWins") })
    }
}
