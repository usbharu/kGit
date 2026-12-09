package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class ReachabilityTest {
    @Test
    fun followsCommitsTreesTagsAndTheIndexButSkipsGitlinks() {
        val fixture = WorktreeFixture()
        val hello = fixture.objects.insert(ObjectType.BLOB, "hello\n".encodeToByteArray())
        val nested = fixture.objects.insert(ObjectType.BLOB, "nested\n".encodeToByteArray())
        val gitlink = ObjectId(ByteArray(20) { 0x42 })
        // A second tree node exercises recursive tree walking.
        val subTree = Tree(
            listOf(TreeEntry(FileMode.REGULAR_FILE, "nested.txt".encodeToByteArray(), nested))
        )
        val subTreeId = fixture.objects.insert(subTree)
        val root = Tree(
            listOf(
                TreeEntry(FileMode.TREE, "dir".encodeToByteArray(), subTreeId),
                TreeEntry(FileMode.REGULAR_FILE, "hello.txt".encodeToByteArray(), hello),
                TreeEntry(FileMode.GITLINK, "submodule".encodeToByteArray(), gitlink)
            )
        )
        val rootId = fixture.objects.insert(root)
        val first = fixture.commit(rootId, message = "first")
        fixture.setMain(first)

        val annotated = fixture.objects.insert(
            Tag(first, ObjectType.COMMIT, "v1", fixture.ident, "release\n")
        )
        fixture.repository.refDatabase.update("refs/tags/v1", annotated, ObjectId.ZERO)

        // Staged but never committed: the index is a reachability root.
        val stagedTree = fixture.tree(
            listOf(TestFile.text("staged.txt", "staged\n"))
        )
        fixture.setIndex(stagedTree)
        val stagedBlob = Tree.parse(fixture.objects.readRaw(stagedTree).data)
            .entries.single().id

        // Reflog-only object: recoverable through the reflog, not from a ref.
        val reflogOnly = fixture.objects.insert(
            ObjectType.BLOB,
            "recoverable\n".encodeToByteArray()
        )
        fixture.repository.writeReflog(
            "HEAD",
            ObjectId.ZERO,
            reflogOnly,
            fixture.ident,
            "test: recoverable object"
        )

        val unreachable = fixture.objects.insert(
            ObjectType.BLOB,
            "unreachable\n".encodeToByteArray()
        )

        val reachable = runUnderTest { Reachability(fixture.repository).collectAll() }

        assertTrue(first in reachable)
        assertTrue(rootId in reachable)
        assertTrue(subTreeId in reachable)
        assertTrue(hello in reachable)
        assertTrue(nested in reachable)
        assertTrue(annotated in reachable)
        assertTrue(stagedBlob in reachable)
        assertTrue(reflogOnly in reachable)
        assertFalse(gitlink in reachable, "gitlink targets are submodule objects")
        assertFalse(unreachable in reachable)

        // Explicit roots do not accidentally pull in the index or reflogs.
        val fromCommit = runUnderTest { Reachability.collect(fixture.repository, listOf(first)) }
        assertTrue(first in fromCommit)
        assertFalse(stagedBlob in fromCommit)
        assertFalse(reflogOnly in fromCommit)
    }

    @Test
    fun treatsBothOldAndNewReflogIdsAsRoots() {
        val fixture = WorktreeFixture()
        val oldTree = fixture.tree(listOf(TestFile.text("old.txt", "old\n")))
        val oldCommit = fixture.commit(oldTree, message = "old")
        val newTree = fixture.tree(listOf(TestFile.text("new.txt", "new\n")))
        val newCommit = fixture.commit(newTree, message = "new")
        fixture.setMain(newCommit)
        fixture.repository.writeReflog(
            "refs/heads/main",
            oldCommit,
            newCommit,
            fixture.ident,
            "reset: moving to new"
        )

        val reachable = runUnderTest { Reachability(fixture.repository).collectAll() }
        assertTrue(oldCommit in reachable)
        assertTrue(newCommit in reachable)
        assertEquals(oldCommit, fixture.objects.readRaw(oldCommit).id)
    }

    @Test
    fun followsParentCommitsAndAnnotatedTagTargets() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val first = fixture.commit(tree, message = "first")
        val second = fixture.commit(tree, listOf(first), message = "second")
        val tagOnFirst = fixture.objects.insert(
            Tag(first, ObjectType.COMMIT, "old", fixture.ident, "old\n")
        )
        val tagOnTag = fixture.objects.insert(
            Tag(tagOnFirst, ObjectType.TAG, "older", fixture.ident, "older\n")
        )

        val reachable = runUnderTest {
            Reachability.collect(
                fixture.repository,
                listOf(second, tagOnTag)
            )
        }
        assertTrue(first in reachable)
        assertTrue(second in reachable)
        assertTrue(tagOnFirst in reachable)
        assertTrue(tagOnTag in reachable)
        assertTrue(tree in reachable)
    }

    @Test
    fun reportsMissingObjectsInsteadOfSilentlyCompletingTheGraph() {
        val fixture = WorktreeFixture()
        val missing = ObjectId(ByteArray(20) { 0x33 })
        val tree = fixture.objects.insert(
            Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "missing".encodeToByteArray(), missing)))
        )
        val commit = fixture.commit(tree, message = "broken")
        fixture.repository.refDatabase.update("refs/heads/broken", commit, ObjectId.ZERO)

        assertFailsWith<NoSuchObjectException> {
            runUnderTest { Reachability(fixture.repository).collectAll() }
        }
    }

    @Test
    fun exposesBothInstanceAndConvenienceCollectionEntryPoints() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        assertEquals(
            runUnderTest { Reachability(fixture.repository).collect(listOf(commit)) },
            runUnderTest { Reachability.collect(fixture.repository, listOf(commit)) }
        )
    }

    @Test
    fun boundsHostileObjectGraphs() {
        val fixture = WorktreeFixture()
        val tree = fixture.tree(listOf(TestFile.text("a.txt", "a\n")))
        val commit = fixture.commit(tree)
        fixture.setMain(commit)
        assertFailsWith<IllegalStateException> {
            runUnderTest { Reachability(fixture.repository, maxObjects = 1).collectAll() }
        }
    }
}
