package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.TreeBuilder
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class CloneServiceTest {
    @Test
    fun clonesBranchesTagsRefsConfigWorktreeAndIndex() {
        val source = repositoryWithHistory()
        val stagedOnly = stageOnlyBlob(source.fixture)
        val reflogOnly = source.fixture.objects.insert(
            ObjectType.BLOB,
            "only in reflog\n".encodeToByteArray()
        )
        source.fixture.repository.writeReflog(
            "HEAD",
            ObjectId.ZERO,
            reflogOnly,
            source.fixture.ident,
            "recoverable"
        )

        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/repo"
        ) }
        val target = result.repository

        assertEquals("main", result.headBranch)
        assertEquals(source.second, result.headCommitId)
        assertEquals("refs/heads/main", (target.refDatabase.head() as SymbolicRef).target)
        assertEquals(source.second, target.refDatabase.resolve("refs/heads/main"))
        assertNull(target.refDatabase.resolve("refs/heads/side"))
        assertEquals(source.tag, target.refDatabase.resolve("refs/tags/v1"))
        assertEquals(source.second, target.refDatabase.resolve("refs/remotes/origin/main"))
        assertEquals(source.first, target.refDatabase.resolve("refs/remotes/origin/side"))
        assertEquals(
            "refs/remotes/origin/main",
            (target.refDatabase.get("refs/remotes/origin/HEAD") as SymbolicRef).target
        )

        val config = GitConfig.load(targetGit, "config")
        assertEquals("/source/repo", config.getString("remote", "origin", "url"))
        assertEquals(
            "+refs/heads/*:refs/remotes/origin/*",
            config.getString("remote", "origin", "fetch")
        )
        assertEquals("origin", config.getString("branch", "main", "remote"))
        assertEquals("refs/heads/main", config.getString("branch", "main", "merge"))
        assertEquals("false", config.getString("core", null, "bare"))

        // Every ref root is present, but index-only and reflog-only objects are
        // not part of a clone.
        for (id in listOf(source.first, source.second, source.tag)) {
            assertTrue(target.objectDatabase.has(id), "missing ${id.name()}")
        }
        assertFalse(target.objectDatabase.has(stagedOnly))
        assertFalse(target.objectDatabase.has(reflogOnly))
        assertContentEquals(
            source.fixture.objects.readRaw(source.second).data,
            target.objectDatabase.readRaw(source.second).data
        )

        // Working tree and index match the source HEAD tree.
        val headCommit = Commit.parse(target.objectDatabase.readRaw(source.second).data)
        val items = TreeFlattener(target.objectDatabase).flatten(headCommit.tree)
        val index = target.indexFile.read()
        assertEquals(items.size, index.entries.size)
        for (item in items) {
            assertEquals(item.id, index.getEntry(item.path)?.objectId)
            if (item.mode.isBlob) {
                assertContentEquals(
                    target.objectDatabase.readRaw(item.id).data,
                    targetWork.read(item.path)
                )
            }
        }
        assertTrue(targetGit.isFile("logs/HEAD"))
        assertTrue(targetGit.read("logs/HEAD").decodeToString().contains("clone: from /source/repo"))
        assertTrue(targetGit.isFile("logs/refs/heads/main"))
        assertTrue(targetGit.isFile("logs/refs/remotes/origin/HEAD"))
        assertTrue(result.checkoutUpdated > 0)
    }

    @Test
    fun branchOptionFallsBackToLightweightAndAnnotatedTagsWithADetachedHead() {
        val source = repositoryWithHistory()
        source.fixture.repository.refDatabase.update(
            "refs/tags/light",
            source.first,
            ObjectId.ZERO
        )
        for ((tagName, expected) in listOf("v1" to source.second, "light" to source.first)) {
            val targetGit = MemoryFileStore()
            val targetWork = MemoryFileStore()
            val result = runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo",
                branch = tagName
            ) }

            assertNull(result.headBranch)
            assertEquals(expected, result.headCommitId)
            assertTrue(result.repository.refDatabase.head() is DirectRef)
            assertEquals(expected, result.repository.refDatabase.resolve("HEAD"))
            assertTrue(result.repository.refDatabase.list("refs/heads/").isEmpty())
            assertEquals(
                "refs/remotes/origin/main",
                (result.repository.refDatabase.get("refs/remotes/origin/HEAD") as SymbolicRef).target
            )
            assertEquals(
                if (tagName == "v1") "second\n" else "first\n",
                targetWork.read("file.txt").decodeToString()
            )
        }
    }

    @Test
    fun branchOptionPrefersABranchOverATagOfTheSameName() {
        val source = repositoryWithHistory()
        source.fixture.repository.refDatabase.update(
            "refs/heads/v1",
            source.first,
            ObjectId.ZERO
        )
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = MemoryFileStore(),
            targetWorkTree = MemoryFileStore(),
            bare = false,
            sourceUrl = "/source/repo",
            branch = "v1"
        ) }

        assertEquals("v1", result.headBranch)
        assertEquals(source.first, result.headCommitId)
    }

    @Test
    fun branchOptionRejectsATagThatDoesNotPeelToACommit() {
        val source = repositoryWithHistory()
        val blob = source.fixture.objects.insert(
            ObjectType.BLOB,
            "not a commit\n".encodeToByteArray()
        )
        source.fixture.repository.refDatabase.update("refs/tags/blob-tag", blob, ObjectId.ZERO)

        val failure = assertFailsWith<IllegalArgumentException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = MemoryFileStore(),
                targetWorkTree = MemoryFileStore(),
                bare = false,
                sourceUrl = "/source/repo",
                branch = "blob-tag",
                ownsDestination = true
            ) }
        }
        assertTrue("not a commit" in failure.message!!, failure.message)
    }

    @Test
    fun createsEmptyDirectoriesForGitlinkEntriesWithoutInitialisingSubmodules() {
        val source = repositoryWithHistory()
        val gitlinkTree = TreeBuilder(source.fixture.objects).writeTree(
            DirCache(
                listOf(
                    DirCacheEntry(
                        path = "file.txt",
                        objectId = source.fixture.objects.insert(
                            ObjectType.BLOB,
                            "second\n".encodeToByteArray()
                        ),
                        mode = FileMode.REGULAR_FILE
                    ),
                    DirCacheEntry(
                        path = "sub",
                        objectId = source.first,
                        mode = FileMode.GITLINK
                    )
                )
            )
        )
        val gitlinkCommit = source.fixture.commit(
            gitlinkTree,
            listOf(source.second),
            message = "with submodule"
        )
        source.fixture.setMain(gitlinkCommit)

        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/repo"
        ) }

        assertEquals(gitlinkCommit, result.headCommitId)
        assertEquals("second\n", targetWork.read("file.txt").decodeToString())
        assertTrue(targetWork.isDirectory("sub"))
        assertFalse(targetWork.exists("sub/.git"))
        val entry = result.repository.indexFile.read().getEntry("sub")!!
        assertEquals(FileMode.GITLINK, entry.mode)
        assertEquals(source.first, entry.objectId)
    }

    @Test
    fun clonesBareRepositoriesWithoutAWorktreeOrIndex() {
        val source = repositoryWithHistory()
        val targetGit = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = targetGit,
            targetWorkTree = null,
            bare = true,
            sourceUrl = "/source/repo"
        ) }
        val target = result.repository

        assertTrue(target.isBare)
        assertNull(target.workTree)
        assertEquals("main", result.headBranch)
        assertEquals(source.second, target.refDatabase.resolve("refs/heads/main"))
        assertEquals(source.first, target.refDatabase.resolve("refs/heads/side"))
        assertEquals(source.tag, target.refDatabase.resolve("refs/tags/v1"))
        assertNull(target.refDatabase.resolve("refs/remotes/origin/main"))
        assertFalse(targetGit.isFile("index"))
        assertFalse(targetGit.isFile("logs/HEAD"))
        val config = GitConfig.load(targetGit, "config")
        assertEquals("/source/repo", config.getString("remote", "origin", "url"))
        assertNull(config.getString("remote", "origin", "fetch"))
        assertNull(config.getString("branch", "main", "remote"))
        assertEquals("true", config.getString("core", null, "bare"))
    }

    @Test
    fun clonesFromAPackedOnlySourceAndAttachesADetachedHeadToAMatchingBranch() {
        val source = repositoryWithHistory()
        GcService(source.fixture.repository).gc()
        assertTrue(
            ObjectStorageScan.scan(source.fixture.gitStore).loose.isEmpty(),
            "source should contain only packs"
        )
        source.fixture.repository.refDatabase.setHeadDetached(source.first)

        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/repo"
        ) }

        assertEquals("side", result.headBranch)
        assertEquals("refs/heads/side", (result.repository.refDatabase.head() as SymbolicRef).target)
        assertEquals(source.first, result.headCommitId)
        assertEquals("first\n", targetWork.read("file.txt").decodeToString())
        assertEquals(source.first, result.repository.refDatabase.resolve("refs/heads/side"))
        assertNull(result.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(
            source.second,
            result.repository.refDatabase.resolve("refs/remotes/origin/main")
        )
    }

    @Test
    fun clonesABareSourceRepositoryWithoutAWorkTree() {
        val source = repositoryWithHistory()
        val bareGit = MemoryFileStore()
        val bare = Repository.init(bareGit, null)
        for (id in Reachability(source.fixture.repository).collectAll()) {
            val raw = source.fixture.objects.readRaw(id)
            bare.objectDatabase.insert(raw.type, raw.data)
        }
        for (ref in source.fixture.repository.refDatabase.list("refs/")) {
            val id = when (ref) {
                is DirectRef -> ref.objectId
                is SymbolicRef -> source.fixture.repository.refDatabase.resolve(ref.name) ?: continue
            }
            bare.refDatabase.update(ref.name, id, ObjectId.ZERO)
        }
        bare.refDatabase.setHeadSymbolic("refs/heads/main")

        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = bare,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/bare.git"
        ) }

        assertEquals(source.second, result.headCommitId)
        assertEquals("main", result.headBranch)
        assertEquals("second\n", targetWork.read("file.txt").decodeToString())
        assertTrue(result.repository.indexFile.read().entries.isNotEmpty())
        assertEquals(source.second, result.repository.refDatabase.resolve("refs/heads/main"))
    }

    @Test
    fun clonesADetachedHeadWithoutAMatchingBranchAsDetached() {
        val source = repositoryWithHistory()
        val detachedTree = source.fixture.tree(
            listOf(TestFile.text("detached.txt", "detached\n"))
        )
        val detachedCommit = source.fixture.commit(
            detachedTree,
            listOf(source.second),
            message = "detached"
        )
        source.fixture.repository.refDatabase.setHeadDetached(detachedCommit)

        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/repo"
        ) }

        assertNull(result.headBranch)
        assertEquals(detachedCommit, result.headCommitId)
        assertTrue(result.repository.refDatabase.head() is DirectRef)
        assertEquals(detachedCommit, result.repository.refDatabase.resolve("HEAD"))
        assertEquals("detached\n", targetWork.read("detached.txt").decodeToString())
    }

    @Test
    fun rejectsANonEmptyDestinationAndAnEmptySourceClonesSuccessfully() {
        val source = repositoryWithHistory()
        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        targetWork.write("occupied.txt", "occupied\n".encodeToByteArray())
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo"
            ) }
        }
        assertEquals("occupied\n", targetWork.read("occupied.txt").decodeToString())

        val emptySource = Repository.init(MemoryFileStore(), MemoryFileStore())
        val emptyTargetGit = MemoryFileStore()
        val emptyTargetWork = MemoryFileStore()
        val empty = runUnderTest { CloneService.clone(
            source = emptySource,
            targetGitDir = emptyTargetGit,
            targetWorkTree = emptyTargetWork,
            bare = false,
            sourceUrl = "/empty"
        ) }
        assertNull(empty.headCommitId)
        assertEquals("main", empty.headBranch)
        assertEquals(0, empty.copiedObjects)
        assertTrue(emptyTargetWork.list("").isEmpty())
        assertTrue(emptyTargetGit.isFile("HEAD"))
    }

    @Test
    fun rejectsUrlsInTheServiceAsWellAsTheCli() {
        val source = repositoryWithHistory()
        assertFailsWith<IllegalArgumentException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = MemoryFileStore(),
                targetWorkTree = MemoryFileStore(),
                bare = false,
                sourceUrl = "https://example.com/repo.git"
            ) }
        }
    }

    @Test
    fun mapsSourceHeadsToOriginAndDoesNotCopyRemoteOrCustomRefs() {
        val source = repositoryWithHistory()
        val remoteTree = source.fixture.tree(
            listOf(TestFile.text("remote-only.txt", "remote only\n"))
        )
        val remoteOnly = source.fixture.commit(remoteTree, message = "remote only")
        val remoteBlob = Tree.parse(source.fixture.objects.readRaw(remoteTree).data)
            .entries.single().id
        source.fixture.repository.refDatabase.update(
            "refs/remotes/origin/ghost",
            remoteOnly,
            ObjectId.ZERO
        )
        source.fixture.repository.refDatabase.update(
            "refs/custom/thing",
            remoteOnly,
            ObjectId.ZERO
        )

        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()
        val result = runUnderTest { CloneService.clone(
            source = source.fixture.repository,
            targetGitDir = targetGit,
            targetWorkTree = targetWork,
            bare = false,
            sourceUrl = "/source/repo"
        ) }

        assertEquals(
            listOf("refs/heads/main"),
            result.repository.refDatabase.list("refs/heads/").map { it.name }
        )
        assertEquals(
            listOf(
                "refs/remotes/origin/HEAD",
                "refs/remotes/origin/main",
                "refs/remotes/origin/side"
            ),
            result.repository.refDatabase.list("refs/remotes/").map { it.name }
        )
        assertEquals(
            listOf("refs/tags/v1"),
            result.repository.refDatabase.list("refs/tags/").map { it.name }
        )
        assertNull(result.repository.refDatabase.resolve("refs/custom/thing"))
        assertFalse(result.repository.objectDatabase.has(remoteOnly))
        assertFalse(result.repository.objectDatabase.has(remoteBlob))
    }

    @Test
    fun removesEverythingItCreatedWhenItOwnsTheDestinationAndAnObjectIsMissing() {
        val source = repositoryWithHistory()
        source.fixture.gitStore.delete(ObjectStorageScan.loosePath(source.tag))
        val targetGit = MemoryFileStore()
        val targetWork = MemoryFileStore()

        assertFailsWith<NoSuchObjectException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo",
                ownsDestination = true
            ) }
        }
        assertTrue(targetGit.list("").isEmpty())
        assertTrue(targetWork.list("").isEmpty())
    }

    @Test
    fun removesEverythingItCreatedWhenItOwnsTheDestinationAndARefUpdateFails() {
        val source = repositoryWithHistory()
        val targetGit = FailingStore(MemoryFileStore()) { path ->
            path.startsWith("refs/") && path.endsWith(".lock")
        }
        val targetWork = MemoryFileStore()

        assertFailsWith<IllegalStateException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo",
                ownsDestination = true
            ) }
        }
        assertTrue(targetGit.list("").isEmpty())
        assertTrue(targetWork.list("").isEmpty())
    }

    @Test
    fun removesEverythingItCreatedWhenItOwnsTheDestinationAndCheckoutFails() {
        val source = repositoryWithHistory()
        val targetGit = MemoryFileStore()
        val targetWork = FailingStore(MemoryFileStore()) { path ->
            path == "file.txt" || path.endsWith("/file.txt")
        }

        assertFailsWith<RuntimeException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo",
                ownsDestination = true
            ) }
        }
        assertTrue(targetGit.list("").isEmpty())
        assertTrue(targetWork.list("").isEmpty())
    }

    @Test
    fun aNonOwnedFailureKeepsAConcurrentGitDestinationFileAndReportsPartialContents() {
        val source = repositoryWithHistory()
        val delegateGit = MemoryFileStore()
        val targetGit = ConcurrentWriteStore(
            delegateGit,
            failPath = "HEAD",
            concurrentPath = "concurrent.txt",
            concurrentData = "keep\n"
        )
        val targetWork = MemoryFileStore()

        val failure = assertFailsWith<CloneDestinationNotOwnedException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo"
            ) }
        }

        assertEquals("keep\n", delegateGit.read("concurrent.txt").decodeToString())
        assertTrue(delegateGit.isFile("config"), "partial clone contents must remain")
        assertTrue(
            failure.partialContents.any { it.contains("concurrent.txt") },
            failure.partialContents.toString()
        )
        assertTrue("not owned" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun aNonOwnedFailureKeepsAConcurrentWorktreeFileAndReportsPartialContents() {
        val source = repositoryWithHistory()
        val targetGit = MemoryFileStore()
        val delegateWork = MemoryFileStore()
        val targetWork = ConcurrentWriteStore(
            delegateWork,
            failPath = "file.txt",
            concurrentPath = "intruder.txt",
            concurrentData = "keep\n"
        )

        val failure = assertFailsWith<CloneDestinationNotOwnedException> {
            runUnderTest { CloneService.clone(
                source = source.fixture.repository,
                targetGitDir = targetGit,
                targetWorkTree = targetWork,
                bare = false,
                sourceUrl = "/source/repo"
            ) }
        }

        assertEquals("keep\n", delegateWork.read("intruder.txt").decodeToString())
        assertTrue(targetGit.isFile("config"), "partial clone contents must remain")
        assertFalse(delegateWork.exists("file.txt"))
        assertTrue(
            failure.partialContents.any { it.contains("intruder.txt") },
            failure.partialContents.toString()
        )
    }

    private class ConcurrentWriteStore(
        private val delegate: FileStore,
        private val failPath: String,
        private val concurrentPath: String,
        private val concurrentData: String
    ) : FileStore by delegate {
        override fun write(path: String, data: ByteArray, executable: Boolean) {
            if (path == failPath) {
                // Simulate another process creating a file between the clone's
                // emptiness check and its cleanup.
                delegate.write(concurrentPath, concurrentData.encodeToByteArray())
                throw IllegalStateException("injected failure at $path")
            }
            delegate.write(path, data, executable)
        }
    }

    private class FailingStore(
        private val delegate: FileStore,
        private val shouldFail: (String) -> Boolean
    ) : FileStore by delegate {
        override fun write(path: String, data: ByteArray, executable: Boolean) {
            if (shouldFail(path)) throw IllegalStateException("injected write failure: $path")
            delegate.write(path, data, executable)
        }

        override fun createNew(path: String, data: ByteArray, executable: Boolean): Boolean {
            if (shouldFail(path)) {
                throw IllegalStateException("injected create failure: $path")
            }
            return delegate.createNew(path, data, executable)
        }
    }

    private data class SourceRepository(
        val fixture: WorktreeFixture,
        val first: ObjectId,
        val second: ObjectId,
        val tag: ObjectId
    )

    private fun repositoryWithHistory(): SourceRepository {
        val fixture = WorktreeFixture()
        val firstTree = fixture.tree(listOf(TestFile.text("file.txt", "first\n")))
        val first = fixture.commit(firstTree, message = "first")
        fixture.setMain(first)
        fixture.repository.refDatabase.update("refs/heads/side", first, ObjectId.ZERO)

        val secondTree = fixture.tree(
            listOf(
                TestFile.text("file.txt", "second\n"),
                TestFile.text("dir/nested.txt", "nested\n"),
                TestFile.text("run.sh", "#!/bin/sh\n", executable = true)
            )
        )
        val second = fixture.commit(secondTree, listOf(first), message = "second")
        fixture.setMain(second)
        val tag = fixture.objects.insert(
            Tag(second, ObjectType.COMMIT, "v1", fixture.ident, "release\n")
        )
        fixture.repository.refDatabase.update("refs/tags/v1", tag, ObjectId.ZERO)
        fixture.setIndex(secondTree)
        return SourceRepository(fixture, first, second, tag)
    }

    private fun stageOnlyBlob(fixture: WorktreeFixture): ObjectId {
        val stagedTree = fixture.tree(
            listOf(TestFile.text("staged-only.txt", "staged only\n"))
        )
        fixture.setIndex(stagedTree)
        return Tree.parse(fixture.objects.readRaw(stagedTree).data).entries.single().id
    }
}
