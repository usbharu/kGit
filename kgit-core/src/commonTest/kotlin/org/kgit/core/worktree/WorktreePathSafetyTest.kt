package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.repo.ResetMode
import org.kgit.core.repo.ResetService
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * Checkout, reset and path restore must never write or delete below `.git`,
 * even when a tree object or the index contains such a path.
 */
@MutationTest
class WorktreePathSafetyTest {
    @Test
    fun rejectsEveryGitDirectorySpellingButAllowsGitignore() {
        val invalid = listOf(
            ".git/config",
            ".git/hooks/pre-commit",
            "dir/.git/config",
            ".GIT/config",
            ".git./config",
            ".git /config",
            ".g\u200Cit/config",
            "git~1/config",
            "dir/GIT~1/config",
            ".git:foo",
            ".git:foo/config",
            "dir/.git:foo/config",
            ".git::\$INDEX_ALLOCATION",
            ".git::\$DATA",
            ".GIT:stream",
            ".git.:stream",
            ".git :stream",
            "git~1:stream",
            "dir/git~1::\$INDEX_ALLOCATION/config",
            "dir/../.git/config",
            "./.git/config",
            "/.git/config",
            "C:/.git/config",
            "dir//config"
        )

        for (path in invalid) {
            assertFailsWith<UnrepresentablePathException>(path) {
                runUnderTest {
                    WorktreePathValidator.validate(listOf(path.encodeToByteArray()), "test checkout")
                }
            }
        }

        runUnderTest {
            WorktreePathValidator.validate(
                listOf(
                    ".gitignore".encodeToByteArray(),
                    "dir/.gitignore".encodeToByteArray(),
                    ".gitattributes".encodeToByteArray()
                ),
                "test checkout"
            )
        }
    }

    @Test
    fun checkoutAndPathCheckoutTreatBackslashAsSeparatorOnWindows() {
        val fixture = WorktreeFixture()
        fixture.repository.isWindows = true
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val malicious = fixture.tree(
            listOf(
                TestFile.text("keep.txt", "keep\n"),
                TestFile.text(".git\\config", "[core]\n")
            )
        )

        assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(malicious) }
        }
        assertEquals("keep\n", fixture.read("keep.txt"))

        val blob = fixture.objects.insert(
            ObjectType.BLOB,
            "evil\n".encodeToByteArray()
        )
        val entry = org.kgit.core.index.DirCacheEntry(
            path = ".git\\hooks\\pre-commit",
            objectId = blob,
            mode = org.kgit.core.objects.FileMode.REGULAR_FILE
        )
        fixture.repository.indexFile.update { index ->
            org.kgit.core.index.DirCache(index.entries + entry)
        }
        assertFailsWith<UnrepresentablePathException> {
            runUnderTest {
                WorktreeUpdater(fixture.repository).restorePaths(listOf("."))
            }
        }
        assertTrue(!fixture.workTree.exists(".git/hooks/pre-commit"))
    }

    @Test
    fun checkoutRejectsTreeEntriesThatWouldWriteIntoTheGitDirectory() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val before = snapshot(fixture.gitStore)

        val malicious = fixture.tree(
            listOf(
                TestFile.text("keep.txt", "keep\n"),
                TestFile.text(".git/config", "[core]\n\tevil = true\n"),
                TestFile.text(".git/hooks/pre-commit", "#!/bin/sh\n", executable = true)
            )
        )
        val failure = assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(malicious) }
        }

        assertTrue(failure.message!!.contains(".git"), failure.message)
        assertEquals(before, snapshot(fixture.gitStore))
        assertEquals("keep\n", fixture.read("keep.txt"))
        assertEquals(
            listOf("keep.txt"),
            fixture.repository.indexFile.read().entries.map { it.path }
        )
    }

    @Test
    fun resetHardRejectsTreeEntriesThatWouldWriteIntoTheGitDirectory() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val malicious = fixture.tree(
            listOf(
                TestFile.text("keep.txt", "keep\n"),
                TestFile.text(".git/config", "[core]\n\tevil = true\n")
            )
        )
        val maliciousCommit = fixture.commit(malicious, listOf(baseCommit), message = "evil")
        fixture.setBranch("evil", maliciousCommit)
        val before = snapshot(fixture.gitStore)

        assertFailsWith<UnrepresentablePathException> {
            runUnderTest {
                ResetService(fixture.repository).reset(
                    ResetMode.HARD,
                    maliciousCommit,
                    "evil",
                    fixture.ident
                )
            }
        }

        assertEquals(before, snapshot(fixture.gitStore))
        assertEquals(baseCommit, fixture.headId())
        assertEquals("keep\n", fixture.read("keep.txt"))
        assertEquals(
            listOf("keep.txt"),
            fixture.repository.indexFile.read().entries.map { it.path }
        )
    }

    @Test
    fun checkoutValidatesTheHeadBaselineBeforeRemovingItsPaths() {
        val fixture = WorktreeFixture()
        val maliciousTree = fixture.tree(
            listOf(
                TestFile.text(".git/config", "[core]\n\tevil = true\n"),
                TestFile.text("keep.txt", "keep\n")
            )
        )
        val maliciousCommit = fixture.commit(maliciousTree, message = "evil")
        val safeIndex = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        fixture.setMain(maliciousCommit)
        fixture.setIndex(safeIndex)
        fixture.workTree.write("keep.txt", "keep\n".encodeToByteArray())
        val target = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val before = snapshot(fixture.gitStore)

        // The target and index are safe; only the HEAD baseline contains
        // `.git/config`, which a naive checkout would delete as a removal.
        assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }
        }

        assertEquals(before, snapshot(fixture.gitStore))
        assertEquals("keep\n", fixture.read("keep.txt"))
    }

    @Test
    fun checkoutValidatesCurrentIndexPathsBeforeRemovingThem() {
        val fixture = WorktreeFixture()
        val safeTree = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val safeCommit = fixture.commit(safeTree, message = "safe")
        fixture.setMain(safeCommit)
        val maliciousIndex = fixture.tree(
            listOf(
                TestFile.text("keep.txt", "keep\n"),
                TestFile.text(".git/config", "[core]\n\tevil = true\n")
            )
        )
        fixture.setIndex(maliciousIndex)
        fixture.workTree.write("keep.txt", "keep\n".encodeToByteArray())
        val target = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val before = snapshot(fixture.gitStore)

        assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target, force = true) }
        }

        assertEquals(before, snapshot(fixture.gitStore))
        assertEquals("keep\n", fixture.read("keep.txt"))
    }

    @Test
    fun pathCheckoutRejectsGitPathsInTheSourceTreeBeforeMutation() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val malicious = fixture.tree(
            listOf(
                TestFile.text("keep.txt", "keep\n"),
                TestFile.text(".git/config", "[core]\n\tevil = true\n")
            )
        )
        val before = snapshot(fixture.gitStore)

        assertFailsWith<UnrepresentablePathException> {
            runUnderTest { WorktreeUpdater(fixture.repository).restorePaths(listOf("."), malicious) }
        }

        assertEquals(before, snapshot(fixture.gitStore))
        assertEquals("keep\n", fixture.read("keep.txt"))
    }

    @Test
    fun checkoutStillWritesGitignoreFiles() {
        val fixture = WorktreeFixture()
        val base = fixture.tree(listOf(TestFile.text("keep.txt", "keep\n")))
        val baseCommit = fixture.commit(base, message = "base")
        fixture.initialise(baseCommit, base)
        val target = fixture.tree(
            listOf(
                TestFile.text("keep.txt", "keep\n"),
                TestFile.text(".gitignore", "*.tmp\n")
            )
        )

        runUnderTest { WorktreeUpdater(fixture.repository).updateToTree(target) }

        assertEquals("*.tmp\n", fixture.read(".gitignore"))
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "*.tmp\n".encodeToByteArray()),
            fixture.indexEntry(".gitignore")!!.objectId
        )
    }

    /**
     * Files that describe the repository itself. The object database and
     * reflogs are excluded because building the malicious fixtures and aborting
     * a reset legitimately touch them; no checkout target may change the files
     * captured here.
     */
    private fun snapshot(store: FileStore): Map<String, String> {
        val result = mutableMapOf<String, String>()
        fun visit(directory: String) {
            for (info in store.list(directory)) {
                val path = if (directory.isEmpty()) info.name else "$directory/${info.name}"
                if (directory.isEmpty() && info.name in IGNORED_TOP_LEVEL) continue
                when {
                    info.isDirectory -> visit(path)
                    info.isSymbolicLink -> {
                        result[path] = "link:${store.readSymbolicLink(path)}"
                    }
                    else -> {
                        result[path] = "file:" + hex(store.read(path)) +
                            ":executable=${store.isExecutable(path)}"
                    }
                }
            }
        }
        visit("")
        return result
    }

    private fun hex(bytes: ByteArray): String = buildString {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4])
            append(HEX[value and 0x0F])
        }
    }

    private companion object {
        const val HEX = "0123456789abcdef"
        val IGNORED_TOP_LEVEL = setOf("objects", "logs")
    }
}
