package org.kgit.core.worktree

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.kgit.core.ObjectType
import org.kgit.core.objects.FileMode
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class IndexBuilderTest {
    @Test
    fun buildsAStageZeroIndexWithTreeModesAndIds() {
        val fixture = WorktreeFixture()
        val executable = TestFile.text("bin/run", "#!/bin/sh\n", executable = true)
        val link = TestFile.symlink("link", "a.txt")
        val tree = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                executable,
                link
            )
        )

        val index = runUnderTest { IndexBuilder.fromTree(fixture.objects, tree) }

        assertEquals(
            listOf("a.txt", "bin/run", "link"),
            index.entries.map { it.path }
        )
        assertTrue(index.entries.all { it.stage == 0 })
        assertEquals(FileMode.REGULAR_FILE, index.getEntry("a.txt")!!.mode)
        assertEquals(FileMode.EXECUTABLE_FILE, index.getEntry("bin/run")!!.mode)
        assertEquals(FileMode.SYMLINK, index.getEntry("link")!!.mode)
        assertEquals(
            fixture.objects.insert(ObjectType.BLOB, "a\n".encodeToByteArray()),
            index.getEntry("a.txt")!!.objectId
        )
        for (entry in index.entries) {
            assertEquals(0L, entry.size)
            assertEquals(0, entry.mtimeSeconds)
            assertEquals(0, entry.mtimeNanos)
            assertEquals(0, entry.ctimeSeconds)
        }
    }

    @Test
    fun fromTreeCarriesFlagsOnlyForPathsThatStillExist() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(
            listOf(
                TestFile.text("a.txt", "a\n"),
                TestFile.text("b.txt", "b\n")
            )
        )
        val previous = org.kgit.core.index.DirCache(
            listOf(
                org.kgit.core.index.DirCacheEntry(
                    path = "a.txt",
                    objectId = fixture.objects.insert(ObjectType.BLOB, "old\n".encodeToByteArray()),
                    mode = FileMode.REGULAR_FILE,
                    skipWorktree = true
                ),
                org.kgit.core.index.DirCacheEntry(
                    path = "gone.txt",
                    objectId = fixture.objects.insert(ObjectType.BLOB, "gone\n".encodeToByteArray()),
                    mode = FileMode.REGULAR_FILE,
                    assumeValid = true
                )
            ),
            version = 3,
            extensions = listOf(org.kgit.core.index.IndexExtension("ZZZZ", byteArrayOf(1)))
        )

        val index = runUnderTest { IndexBuilder.fromTree(fixture.objects, tree, previous) }

        assertTrue(index.getEntry("a.txt")!!.skipWorktree)
        assertTrue(index.getEntry("b.txt")!!.let { !it.skipWorktree && !it.assumeValid })
        assertEquals(null, index.getEntry("gone.txt"))
        assertEquals(listOf(org.kgit.core.index.IndexExtension("ZZZZ", byteArrayOf(1))), index.extensions)
    }

    @Test
    fun changedContentOrModeClearsAssumeUnchangedButKeepsSkipWorktree() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(
            listOf(
                TestFile.text("same.txt", "same\n"),
                TestFile.text("content.txt", "new\n"),
                TestFile.text("mode.txt", "same\n", executable = true),
                TestFile.symlink("type.txt", "target")
            )
        )
        val oldBlob = fixture.objects.insert(ObjectType.BLOB, "old\n".encodeToByteArray())
        val sameBlob = fixture.objects.insert(ObjectType.BLOB, "same\n".encodeToByteArray())
        val previous = org.kgit.core.index.DirCache(
            listOf(
                org.kgit.core.index.DirCacheEntry(
                    path = "same.txt",
                    objectId = sameBlob,
                    mode = FileMode.REGULAR_FILE,
                    assumeValid = true,
                    skipWorktree = true
                ),
                org.kgit.core.index.DirCacheEntry(
                    path = "content.txt",
                    objectId = oldBlob,
                    mode = FileMode.REGULAR_FILE,
                    assumeValid = true,
                    skipWorktree = true
                ),
                org.kgit.core.index.DirCacheEntry(
                    path = "mode.txt",
                    objectId = sameBlob,
                    mode = FileMode.REGULAR_FILE,
                    assumeValid = true,
                    skipWorktree = false
                ),
                org.kgit.core.index.DirCacheEntry(
                    path = "type.txt",
                    objectId = sameBlob,
                    mode = FileMode.REGULAR_FILE,
                    assumeValid = true,
                    skipWorktree = false
                )
            ),
            version = 3
        )

        val index = runUnderTest { IndexBuilder.fromTree(fixture.objects, tree, previous) }

        val same = index.getEntry("same.txt")!!
        assertTrue(same.assumeValid)
        assertTrue(same.skipWorktree)
        val contentChanged = index.getEntry("content.txt")!!
        assertTrue(!contentChanged.assumeValid)
        assertTrue(contentChanged.skipWorktree)
        val modeChanged = index.getEntry("mode.txt")!!
        assertTrue(!modeChanged.assumeValid)
        assertTrue(!modeChanged.skipWorktree)
        val typeChanged = index.getEntry("type.txt")!!
        assertTrue(!typeChanged.assumeValid)
        assertEquals(FileMode.SYMLINK, typeChanged.mode)
    }

    @Test
    fun anEmptyTreeProducesAnEmptyIndex() {
        val fixture = WorktreeFixture()
        val index = runUnderTest {
            IndexBuilder.fromTree(fixture.objects, TreeBuilder.EMPTY_TREE_ID)
        }
        assertEquals(0, index.size)
        assertEquals(2, index.version)
    }
}
