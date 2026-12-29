package org.kgit.core.revwalk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.repo.ReflogWriter
import org.kgit.core.repo.Repository
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class RevisionParserTest {
    private class Fixture {
        val gitStore = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(gitStore, workTree)
        val objects = repository.objectDatabase
        val parser = RevisionParser(repository)

        val fileBlob = objects.insert(ObjectType.BLOB, "file\n".encodeToByteArray())
        val innerBlob = objects.insert(ObjectType.BLOB, "inner\n".encodeToByteArray())
        val dirTree = objects.insert(
            Tree(listOf(TreeEntry(FileMode.REGULAR_FILE, "inner.txt", innerBlob)))
        )
        val rootTree = objects.insert(
            Tree(
                listOf(
                    TreeEntry(FileMode.REGULAR_FILE, "file.txt", fileBlob),
                    TreeEntry(FileMode.TREE, "dir", dirTree)
                )
            )
        )

        fun commit(
            time: Long,
            parents: List<ObjectId> = emptyList(),
            tree: ObjectId = rootTree,
            message: String = "commit $time"
        ): ObjectId = objects.insert(
            Commit(
                tree = tree,
                parents = parents,
                author = PersonIdent("A", "a@example.com", time, 0),
                committer = PersonIdent("A", "a@example.com", time, 0),
                message = message
            )
        )

        fun tag(target: ObjectId, name: String): ObjectId = objects.insert(
            Tag(
                objectId = target,
                objectType = ObjectType.COMMIT,
                tagName = name,
                tagger = PersonIdent("A", "a@example.com", 500, 0),
                message = "tag $name\n"
            )
        )

        val first = commit(100)
        val second = commit(200, listOf(first))
        val head = commit(300, listOf(second))
        val annotated = tag(second, "v1")

        init {
            repository.refDatabase.update("refs/heads/main", head)
            repository.refDatabase.update("refs/tags/v1", annotated)
        }
    }

    @Test
    fun resolvesHeadFullAndAbbreviatedIds() {
        val fixture = Fixture()
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("HEAD") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("@") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve(fixture.head.name()) })
        assertEquals(
            fixture.head,
            runUnderTest { fixture.parser.resolve(fixture.head.name().substring(0, 7)) }
        )
        assertEquals("refs/heads/main", runUnderTest { fixture.parser.resolveRefName("main") })
    }

    @Test
    fun resolvesParentAndFirstParentSuffixes() {
        val fixture = Fixture()
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("HEAD^") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("HEAD^0") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("HEAD^1") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("HEAD~2") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("HEAD^1~1") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolveCommit("HEAD") })

        val tooManyParents = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD^2") }
        }
        assertTrue("parent" in tooManyParents.message!!)
        val tooManyFirstParents = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD~9") }
        }
        assertTrue("parent" in tooManyFirstParents.message!!)
    }

    @Test
    fun resolvesNumericReflogSelectorsAndTheirSuffixes() {
        val fixture = Fixture()
        val writer = ReflogWriter(fixture.gitStore, fixture.repository.config)
        val ident = PersonIdent("A", "a@example.com", 900, 0)
        writer.append("HEAD", ObjectId.ZERO, fixture.first, ident, "one")
        writer.append("HEAD", fixture.first, fixture.second, ident, "two")
        writer.append("HEAD", fixture.second, fixture.head, ident, "three")
        writer.append("refs/heads/main", ObjectId.ZERO, fixture.second, ident, "one")
        writer.append("refs/heads/main", fixture.second, fixture.head, ident, "two")

        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("HEAD@{0}") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("HEAD@{1}") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("HEAD@{2}") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("@{0}") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("main@{0}") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("main@{1}") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("HEAD@{1}~1") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("main@{0}^{commit}") })

        val tooOld = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD@{3}") }
        }
        assertTrue("only has 3 entries" in tooOld.message!!, tooOld.message)

        fixture.repository.refDatabase.update("refs/heads/nolog", fixture.head)
        val missingLog = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("nolog@{0}") }
        }
        assertTrue("unknown revision" in missingLog.message!!, missingLog.message)
    }

    @Test
    fun resolvesUpstreamSelectorAndRejectsMissingLogs() {
        val fixture = Fixture()
        fixture.repository.config.setString("branch", "main", "remote", ".")
        fixture.repository.config.setString("branch", "main", "merge", "refs/heads/main")
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("main@{upstream}") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("main@{u}") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("HEAD@{upstream}") })

        val noLog = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("refs/heads/missing@{0}") }
        }
        assertTrue("unknown revision" in noLog.message!!, noLog.message)
        val badSelector = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD@{now}") }
        }
        assertTrue("unknown revision" in badSelector.message!!, badSelector.message)
    }

    @Test
    fun resolvesPreviousCheckoutSelectorsFromHeadReflog() {
        val fixture = Fixture()
        fixture.repository.refDatabase.update("refs/heads/topic", fixture.second, ObjectId.ZERO)
        val writer = ReflogWriter(fixture.gitStore, fixture.repository.config)
        val ident = PersonIdent("A", "a@example.com", 900, 0)
        writer.append("HEAD", ObjectId.ZERO, fixture.first, ident, "commit (initial): one")
        writer.append(
            "HEAD",
            fixture.head,
            fixture.second,
            ident,
            "checkout: moving from main to topic"
        )
        writer.append(
            "HEAD",
            fixture.second,
            fixture.head,
            ident,
            "checkout: moving from topic to main"
        )

        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("@{-1}") })
        assertEquals(fixture.head, runUnderTest { fixture.parser.resolve("@{-2}") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("@{-1}~1") })
        assertEquals(
            fixture.fileBlob,
            runUnderTest { fixture.parser.resolve("@{-1}:file.txt") }
        )
        assertEquals(
            fixture.annotated,
            runUnderTest { fixture.parser.resolve("v1") }
        )

        for (invalid in listOf("@{-0}", "@{-3}", "@{-x}", "@{-}")) {
            assertFailsWith<IllegalArgumentException> {
                runUnderTest { fixture.parser.resolve(invalid) }
            }
        }

        fixture.repository.refDatabase.update("refs/heads/gone", fixture.first, ObjectId.ZERO)
        writer.append(
            "HEAD",
            fixture.head,
            fixture.head,
            ident,
            "checkout: moving from gone to main"
        )
        fixture.repository.refDatabase.delete("refs/heads/gone", fixture.first)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("@{-1}") }
        }
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("@{-2}") })
    }

    @Test
    fun expandsParentAndNotParentRevisionSets() {
        val fixture = Fixture()
        val left = fixture.commit(400, listOf(fixture.head), message = "left")
        val right = fixture.commit(500, listOf(fixture.head), message = "right")
        val merge = fixture.commit(600, listOf(left, right), message = "merge")
        val annotatedMerge = fixture.tag(merge, "v2")
        fixture.repository.refDatabase.update("refs/heads/merge", merge, ObjectId.ZERO)
        fixture.repository.refDatabase.update("refs/tags/v2", annotatedMerge, ObjectId.ZERO)

        assertEquals(
            RevisionSet(includes = listOf(merge)),
            runUnderTest { fixture.parser.resolveRevisionSet("merge") }
        )
        assertEquals(
            RevisionSet(includes = listOf(left, right)),
            runUnderTest { fixture.parser.resolveRevisionSet("merge^@") }
        )
        assertEquals(
            RevisionSet(includes = listOf(merge), excludes = listOf(left, right)),
            runUnderTest { fixture.parser.resolveRevisionSet("merge^!") }
        )
        assertEquals(
            RevisionSet(includes = listOf(fixture.head)),
            runUnderTest { fixture.parser.resolveRevisionSet("merge^2^@") }
        )
        assertEquals(
            RevisionSet(includes = listOf(left, right)),
            runUnderTest { fixture.parser.resolveRevisionSet("v2^@") }
        )
        assertEquals(
            RevisionSet(includes = listOf(annotatedMerge), excludes = listOf(left, right)),
            runUnderTest { fixture.parser.resolveRevisionSet("v2^!") }
        )
        assertEquals(
            RevisionSet(includes = emptyList()),
            runUnderTest {
                fixture.parser.resolveRevisionSet("${fixture.first.name()}^@")
            }
        )
        assertEquals(
            RevisionSet(includes = listOf(fixture.first)),
            runUnderTest {
                fixture.parser.resolveRevisionSet("${fixture.first.name()}^!")
            }
        )
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                fixture.parser.resolveRevisionSet("${fixture.fileBlob.name()}^@")
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolveRevisionSet("merge^@^") }
        }
    }

    @Test
    fun resolvesUpstreamThroughCustomFetchRefspec() {
        val fixture = Fixture()
        fixture.repository.config.setString("branch", "main", "remote", "origin")
        fixture.repository.config.setString("branch", "main", "merge", "refs/heads/feature")
        fixture.repository.config.setString(
            "remote",
            "origin",
            "fetch",
            "+refs/heads/*:refs/remotes/origin/mirror/*"
        )
        fixture.repository.refDatabase.update(
            "refs/remotes/origin/feature",
            fixture.first,
            ObjectId.ZERO
        )
        fixture.repository.refDatabase.update(
            "refs/remotes/origin/mirror/feature",
            fixture.second,
            ObjectId.ZERO
        )

        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("main@{u}") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("HEAD@{upstream}") })
    }

    @Test
    fun peelsAnnotatedTagsAndKeepsObjectIdentity() {
        val fixture = Fixture()
        assertEquals(fixture.annotated, runUnderTest { fixture.parser.resolve("v1") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("v1^{}") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("v1^{commit}") })
        assertEquals(fixture.annotated, runUnderTest { fixture.parser.resolve("v1^{tag}") })
        assertEquals(fixture.annotated, runUnderTest { fixture.parser.resolve("v1^{object}") })
        assertEquals(fixture.rootTree, runUnderTest { fixture.parser.resolve("v1^{tree}") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("v1^0") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("v1^") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("v1~1") })

        val wrongType = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD^{tag}") }
        }
        assertTrue("not a tag" in wrongType.message!!)
    }

    @Test
    fun readsTreePathsIncludingEmptyAndSubdirectories() {
        val fixture = Fixture()
        assertEquals(fixture.rootTree, runUnderTest { fixture.parser.resolve("HEAD:") })
        assertEquals(fixture.rootTree, runUnderTest { fixture.parser.resolve("HEAD^{tree}:") })
        assertEquals(fixture.fileBlob, runUnderTest { fixture.parser.resolve("HEAD:file.txt") })
        assertEquals(fixture.dirTree, runUnderTest { fixture.parser.resolve("HEAD:dir") })
        assertEquals(fixture.innerBlob, runUnderTest { fixture.parser.resolve("HEAD:dir/inner.txt") })
        assertEquals(
            fixture.innerBlob,
            runUnderTest { fixture.parser.resolve("HEAD^{tree}:dir/inner.txt") }
        )

        val missing = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD:nope") }
        }
        assertTrue("does not exist" in missing.message!!)
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("HEAD:file.txt/child") }
        }
    }

    @Test
    fun parsesRangesAndExclusions() {
        val fixture = Fixture()
        val range = runUnderTest {
            fixture.parser.resolveRange("${fixture.first.name()}..${fixture.head.name()}")
        }
        assertEquals(fixture.first, range.fromExclusive)
        assertEquals(fixture.head, range.toInclusive)
        assertEquals(false, range.symmetric)

        val symmetric = runUnderTest {
            fixture.parser.resolveRange(
                "${fixture.first.name()}...${fixture.head.name()}"
            )
        }
        assertEquals(true, symmetric.symmetric)
        assertEquals(fixture.first, symmetric.fromExclusive)
        assertEquals(fixture.head, symmetric.toInclusive)

        val defaulted = runUnderTest {
            fixture.parser.resolveRange("${fixture.first.name()}..")
        }
        assertEquals(fixture.head, defaulted.toInclusive)

        assertEquals(
            fixture.second,
            runUnderTest { fixture.parser.resolveExclusion("^${fixture.second.name()}") }
        )
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolveExclusion("HEAD") }
        }
    }

    @Test
    fun fullHexIdsAreAcceptedWithoutObjectsButSuffixesNeedThem() {
        val fixture = Fixture()
        val missing = ObjectId.fromString("1234567890123456789012345678901234567890")
        assertEquals(missing, runUnderTest { fixture.parser.resolve(missing.name()) })
        assertFailsWith<NoSuchObjectException> {
            runUnderTest { fixture.parser.resolve("${missing.name()}^{}") }
        }
        assertFailsWith<NoSuchObjectException> {
            runUnderTest { fixture.parser.resolve("${missing.name()}:file") }
        }
    }

    @Test
    fun refPrecedenceMatchesGitDwwimOrder() {
        val fixture = Fixture()
        fixture.repository.refDatabase.update("refs/tags/main", fixture.first)
        // refs/tags/main has higher precedence than refs/heads/main.
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("main") })
        assertEquals("refs/tags/main", runUnderTest { fixture.parser.resolveRefName("main") })
    }

    @Test
    fun missingAbbreviationsAndRefsFailClearly() {
        val fixture = Fixture()
        val missing = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("deadbeef") }
        }
        assertTrue("unknown revision" in missing.message!!)
        val dangling = assertFailsWith<IllegalArgumentException> {
            runUnderTest { fixture.parser.resolve("no-such-branch") }
        }
        assertTrue("unknown revision" in dangling.message!!)
    }

    @Test
    fun resolvesOneLevelPseudoRefs() {
        val fixture = Fixture()
        fixture.repository.refDatabase.update("ORIG_HEAD", fixture.second)
        fixture.gitStore.write(
            "FETCH_HEAD",
            ("${fixture.first.name()}\t\tbranch 'main' of https://example.com/repo\n")
                .encodeToByteArray()
        )

        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("ORIG_HEAD") })
        assertEquals("ORIG_HEAD", runUnderTest { fixture.parser.resolveRefName("ORIG_HEAD") })
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("FETCH_HEAD") })
        assertEquals(fixture.second, runUnderTest { fixture.parser.resolve("ORIG_HEAD^{commit}") })
    }

    @Test
    fun packedRefsAreVisibleToTheRevisionParser() {
        val fixture = Fixture()
        fixture.gitStore.write(
            "packed-refs",
            ("# pack-refs with: peeled fully-peeled sorted\n" +
                "${fixture.first.name()} refs/heads/packed\n").encodeToByteArray()
        )
        assertEquals(fixture.first, runUnderTest { fixture.parser.resolve("packed") })
        assertEquals("refs/heads/packed", runUnderTest { fixture.parser.resolveRefName("packed") })
    }

    @Test
    fun refCommitsSelectsOneNamespaceAndPeelsTags() {
        val fixture = Fixture()
        fixture.repository.refDatabase.update("refs/heads/topic", fixture.first)
        fixture.repository.refDatabase.update("refs/remotes/origin/main", fixture.second)

        assertEquals(
            listOf(fixture.head, fixture.first),
            runUnderTest { fixture.parser.refCommits("refs/heads/") }
        )
        assertEquals(
            listOf(fixture.second),
            runUnderTest { fixture.parser.refCommits("refs/remotes/") }
        )
        // refs/tags/v1 points at an annotated tag; the selector yields the
        // tagged commit rather than the tag object.
        assertEquals(
            listOf(fixture.second),
            runUnderTest { fixture.parser.refCommits("refs/tags/") }
        )
    }

    @Test
    fun allRefCommitsIncludesTagsBranchesAndDetachedHead() {
        val fixture = Fixture()
        val detached = fixture.commit(400, listOf(fixture.head), message = "detached")
        fixture.repository.refDatabase.setHeadDetached(detached)

        val all = runUnderTest { fixture.parser.allRefCommits() }
        assertEquals(
            listOf(fixture.head, fixture.second, detached),
            all
        )
        assertTrue(fixture.annotated !in all)
    }
}
