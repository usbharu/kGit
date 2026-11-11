package org.kgit.core.repo

import org.kgit.core.ObjectType
import org.kgit.core.objects.Tag
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TagServiceTest {
    private class Fixture {
        val base = WorktreeFixture()
        val tree = base.tree(
            listOf(
                TestFile.text("a.txt", "A\n"),
                TestFile.text("dir/b.txt", "B\n")
            )
        )
        val commit = base.commit(tree, message = "A")

        fun service() = TagService(base.repository)
    }

    @Test
    fun createsLightweightTagsPointingAtTheTargetObject() {
        val fixture = Fixture()
        val result = fixture.service().createLightweight("v1", fixture.commit)

        assertEquals(fixture.commit, result.refObjectId)
        assertEquals(fixture.commit, result.targetId)
        assertEquals(null, result.previousId)
        assertEquals(
            fixture.commit,
            fixture.base.repository.refDatabase.resolve("refs/tags/v1")
        )
        assertEquals(listOf("v1"), fixture.service().list().map { it.name })
    }

    @Test
    fun createsAnAnnotatedTagObjectWithCleanMessageAndTagger() {
        val fixture = Fixture()
        val result = fixture.service().createAnnotated(
            name = "v2",
            target = fixture.commit,
            messageBytes = "  spaced  ".encodeToByteArray(),
            tagger = fixture.base.ident
        )

        assertNotEquals(fixture.commit, result.refObjectId)
        assertEquals(fixture.commit, result.targetId)
        val raw = fixture.base.objects.readRaw(result.refObjectId)
        assertEquals(ObjectType.TAG, raw.type)
        val tag = Tag.parse(raw.data)
        assertEquals(fixture.commit, tag.objectId)
        assertEquals(ObjectType.COMMIT, tag.objectType)
        assertEquals("v2", tag.tagName)
        assertEquals(fixture.base.ident, tag.tagger)
        assertEquals("  spaced\n", tag.message)
        assertEquals(
            result.refObjectId,
            fixture.base.repository.refDatabase.resolve("refs/tags/v2")
        )
    }

    @Test
    fun duplicateTagsRequireForceAndForceReportsThePreviousId() {
        val fixture = Fixture()
        val service = fixture.service()
        val first = service.createLightweight("v1", fixture.commit)

        assertFailsWith<TagAlreadyExistsException> {
            service.createLightweight("v1", fixture.commit)
        }
        val secondTree = fixture.base.tree(listOf(TestFile.text("a.txt", "other\n")))
        val secondCommit = fixture.base.commit(secondTree, listOf(fixture.commit), message = "other")
        val forced = service.createLightweight("v1", secondCommit, force = true)
        assertEquals(first.refObjectId, forced.previousId)
        assertEquals(secondCommit, forced.refObjectId)
        assertTrue(forced.forced)
    }

    @Test
    fun listsFiltersAndDeletesTags() {
        val fixture = Fixture()
        val service = fixture.service()
        service.createLightweight("v1", fixture.commit)
        service.createLightweight("v2", fixture.commit)
        service.createAnnotated(
            "release/1.0",
            fixture.commit,
            "message".encodeToByteArray(),
            fixture.base.ident
        )

        assertEquals(
            listOf("release/1.0", "v1", "v2"),
            service.list().map { it.name }
        )
        assertEquals(listOf("v2"), service.list("v2").map { it.name })
        assertEquals(
            listOf("release/1.0"),
            service.list("release/*").map { it.name }
        )

        assertEquals(fixture.commit, service.delete("v1"))
        assertEquals(null, fixture.base.repository.refDatabase.resolve("refs/tags/v1"))
        assertFailsWith<TagNotFoundException> { service.delete("missing") }
    }

    @Test
    fun tagsCanPointAtOtherTags() {
        val fixture = Fixture()
        val service = fixture.service()
        val annotated = service.createAnnotated(
            "inner",
            fixture.commit,
            "inner message".encodeToByteArray(),
            fixture.base.ident
        )
        val nested = service.createAnnotated(
            "outer",
            annotated.refObjectId,
            "outer message".encodeToByteArray(),
            fixture.base.ident
        )
        val outer = Tag.parse(fixture.base.objects.readRaw(nested.refObjectId).data)
        assertEquals(annotated.refObjectId, outer.objectId)
        assertEquals(ObjectType.TAG, outer.objectType)

        val lightweight = service.createLightweight("light-outer", annotated.refObjectId)
        assertEquals(annotated.refObjectId, lightweight.refObjectId)
    }

    @Test
    fun lightAndAnnotatedTagsCanPointAtTreesAndBlobs() {
        val fixture = Fixture()
        val service = fixture.service()
        val blob = fixture.base.objects.insert(ObjectType.BLOB, "blob\n".encodeToByteArray())

        val lightweight = service.createLightweight("blob-tag", blob)
        assertEquals(blob, lightweight.refObjectId)
        val annotated = service.createAnnotated(
            "tree-tag",
            fixture.tree,
            "tree message".encodeToByteArray(),
            fixture.base.ident
        )
        assertEquals(fixture.tree, annotated.targetId)
        val tag = Tag.parse(fixture.base.objects.readRaw(annotated.refObjectId).data)
        assertEquals(ObjectType.TREE, tag.objectType)
    }
}
