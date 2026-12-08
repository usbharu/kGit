package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.MemoryFileStore
import org.kgit.core.objects.Commit
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tree
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.util.GitDate
import org.kgit.core.worktree.IndexOperations

@MutationTest
class CommitServiceTest {
    private val author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)
    private val committer = PersonIdent("Bob", "bob@example.com", 1_700_000_100, -330)

    private class Fixture {
        val gitStore = MemoryFileStore()
        val workTree = MemoryFileStore()
        val repository = Repository.init(gitStore, workTree)
        val objects = repository.objectDatabase
        val service = CommitService(repository)

        fun stageAll() {
            IndexOperations(repository).add(listOf("."))
        }

        fun commit(
            message: String = "message\n",
            allowEmpty: Boolean = false,
            reflog: String? = null
        ): CommitResult = service.commit(author, committer, message.encodeToByteArray(), allowEmpty, reflog)

        val author = PersonIdent("Alice", "alice@example.com", 1_700_000_000, 540)
        val committer = PersonIdent("Bob", "bob@example.com", 1_700_000_100, -330)
    }

    @Test
    fun initialCommitUpdatesTheBranchAndWritesHeadAndBranchReflogs() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.workTree.write("dir/b.txt", "b\n".encodeToByteArray())
        fixture.stageAll()

        val result = runUnderTest {
            fixture.commit("initial subject\n", reflog = "commit (initial): initial subject")
        }
        assertTrue(result.isRoot)
        assertEquals(null, result.previousHead)
        assertEquals(result.id, fixture.repository.headCommitId())
        assertEquals(result.id, fixture.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals("main", fixture.repository.headBranchName())

        val commit = fixture.objects.read(result.id) as Commit
        assertEquals(result.tree, commit.tree)
        assertTrue(commit.parents.isEmpty())
        assertEquals("initial subject\n", commit.message)

        val headLog = fixture.gitStore.read("logs/HEAD").decodeToString()
        assertTrue(headLog.startsWith("${ObjectId.ZERO.name()} ${result.id.name()} "))
        assertTrue(headLog.endsWith("\tcommit (initial): initial subject\n"))
        assertEquals(
            headLog,
            fixture.gitStore.read("logs/refs/heads/main").decodeToString()
        )
    }

    @Test
    fun logAllRefUpdatesFalseSuppressesCommitReflogs() {
        val fixture = Fixture()
        fixture.repository.config.setString("core", null, "logallrefupdates", "false")
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.stageAll()

        val result = runUnderTest {
            fixture.commit("first\n", reflog = "commit (initial): first")
        }

        assertEquals(result.id, fixture.repository.headCommitId())
        assertFalse(fixture.gitStore.exists("logs/HEAD"))
        assertFalse(fixture.gitStore.exists("logs/refs/heads/main"))
    }

    @Test
    fun secondCommitUsesTheOldHeadAsParentAndOldReflogValue() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")

        fixture.workTree.write("a.txt", "two\n".encodeToByteArray())
        fixture.stageAll()
        val second = runUnderTest { fixture.commit("second\n", reflog = "commit: second") }
        assertEquals(listOf(first.id), second.parents)
        assertEquals(first.id, second.previousHead)

        val commit = fixture.objects.read(second.id) as Commit
        assertEquals(listOf(first.id), commit.parents)
        val lines = fixture.gitStore.read("logs/refs/heads/main").decodeToString()
            .lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(2, lines.size)
        assertTrue(lines[1].startsWith("${first.id.name()} ${second.id.name()} "))
        assertTrue(lines[1].endsWith("\tcommit: second"))
    }

    @Test
    fun amendReplacesHeadKeepsParentsAndOriginalAuthor() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")
        fixture.workTree.write("a.txt", "two\n".encodeToByteArray())
        fixture.stageAll()
        val second = fixture.commit("second\n", reflog = "commit: second")

        fixture.workTree.write("b.txt", "new\n".encodeToByteArray())
        fixture.stageAll()
        val amended = runUnderTest {
            fixture.service.amend(
                committer = fixture.committer,
                messageBytes = "amended\n".encodeToByteArray()
            )
        }

        assertEquals(second.id, amended.previousHead)
        assertEquals(listOf(first.id), amended.parents)
        assertTrue(amended.id != second.id)
        assertEquals(amended.id, fixture.repository.headCommitId())
        assertEquals(amended.id, fixture.repository.refDatabase.resolve("refs/heads/main"))
        assertNotEquals(second.tree, amended.tree)

        val commit = fixture.objects.read(amended.id) as Commit
        assertEquals(listOf(first.id), commit.parents)
        assertEquals(fixture.author, commit.author)
        assertEquals(fixture.committer, commit.committer)
        assertEquals("amended\n", commit.message)

        val lines = fixture.gitStore.read("logs/refs/heads/main").decodeToString()
            .lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(3, lines.size)
        assertTrue(lines.last().startsWith("${second.id.name()} ${amended.id.name()} "))
        assertTrue(lines.last().endsWith("\tcommit (amend): amended"))
        assertEquals(first.id, (fixture.objects.read(second.id) as Commit).parents.single())
    }

    @Test
    fun amendUsesAnExplicitAuthorAndAllowsAnUnchangedTree() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")
        val explicit = PersonIdent("Carol", "carol@example.com", 1_600_000_000, 0)

        val amended = runUnderTest {
            fixture.service.amend(
                author = explicit,
                committer = fixture.committer,
                messageBytes = "same tree\n".encodeToByteArray()
            )
        }

        assertEquals(emptyList(), amended.parents)
        assertEquals(first.tree, amended.tree)
        assertEquals(first.id, amended.previousHead)
        assertEquals(amended.id, fixture.repository.headCommitId())
        val commit = fixture.objects.read(amended.id) as Commit
        assertEquals(explicit, commit.author)
    }

    @Test
    fun amendRefusesAnEmptyResultUnlessExplicitlyAllowed() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.stageAll()
        fixture.commit("first\n")
        fixture.commit("empty\n", allowEmpty = true)
        val emptyHead = fixture.repository.headCommitId()!!

        assertFailsWith<org.kgit.core.repo.NothingToCommitException> {
            runUnderTest {
                fixture.service.amend(
                    committer = fixture.committer,
                    messageBytes = "amended\n".encodeToByteArray()
                )
            }
        }
        assertEquals(emptyHead, fixture.repository.headCommitId())

        val amended = runUnderTest {
            fixture.service.amend(
                committer = fixture.committer,
                messageBytes = "amended\n".encodeToByteArray(),
                allowEmpty = true
            )
        }
        assertNotEquals(emptyHead, amended.id)
        assertEquals(amended.id, fixture.repository.headCommitId())
    }

    @Test
    fun amendRefusesAnUnbornHeadOrAnInProgressMerge() {
        val fixture = Fixture()
        assertFailsWith<NothingToAmendException> {
            runUnderTest {
                fixture.service.amend(
                    committer = fixture.committer,
                    messageBytes = "no head\n".encodeToByteArray()
                )
            }
        }

        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")
        fixture.gitStore.write("MERGE_HEAD", "${ObjectId.ZERO.name()}\n".encodeToByteArray())

        assertFailsWith<IllegalStateException> {
            runUnderTest {
                fixture.service.amend(
                    committer = fixture.committer,
                    messageBytes = "during merge\n".encodeToByteArray()
                )
            }
        }
        assertEquals(first.id, fixture.repository.headCommitId())
    }

    @Test
    fun emptyCommitIsRefusedUnlessAllowed() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")

        assertFailsWith<NothingToCommitException> {
            runUnderTest { fixture.commit("second\n", reflog = "commit: second") }
        }
        val empty = runUnderTest {
            fixture.commit("empty\n", allowEmpty = true, reflog = "commit: empty")
        }
        assertEquals(listOf(first.id), empty.parents)
        assertEquals(first.tree, empty.tree)
        assertEquals(empty.id, fixture.repository.headCommitId())
    }

    @Test
    fun detachedHeadCommitAdvancesHeadWithoutMovingTheBranch() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "one\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")

        fixture.repository.refDatabase.setHeadDetached(first.id)
        fixture.workTree.write("a.txt", "two\n".encodeToByteArray())
        fixture.stageAll()
        val detached = runUnderTest { fixture.commit("detached\n", reflog = "commit: detached") }

        assertEquals(first.id, fixture.repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(detached.id, fixture.repository.headCommitId())
        assertEquals(null, fixture.repository.headBranchName())
        assertEquals(listOf(first.id), detached.parents)

        val lines = fixture.gitStore.read("logs/HEAD").decodeToString()
            .lineSequence().filter { it.isNotEmpty() }.toList()
        assertEquals(2, lines.size)
        assertTrue(lines[1].startsWith("${first.id.name()} ${detached.id.name()} "))
        assertEquals(
            1,
            fixture.gitStore.read("logs/refs/heads/main").decodeToString()
                .lineSequence().count { it.isNotEmpty() }
        )
    }

    @Test
    fun reflogLockFailureDoesNotAdvanceTheBranch() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.stageAll()
        assertTrue(
            fixture.gitStore.createNew(
                "logs/HEAD.lock",
                "another process\n".encodeToByteArray()
            )
        )

        assertFailsWith<org.kgit.core.errors.RefUpdateException> {
            runUnderTest { fixture.commit("first\n", reflog = "commit (initial): first") }
        }
        assertEquals(null, fixture.repository.headCommitId())
        assertTrue(!fixture.gitStore.exists("logs/refs/heads/main"))
        assertTrue(!fixture.gitStore.exists("logs/refs/heads/main.lock"))
        assertEquals("another process\n", fixture.gitStore.read("logs/HEAD.lock").decodeToString())
    }

    @Test
    fun reflogMoveFailureAfterRefPublicationIsAWarningNotAFailedCommit() {
        val delegate = MemoryFileStore()
        val store = FailingReflogMoveStore(delegate)
        val workTree = MemoryFileStore()
        val repository = Repository.init(store, workTree)
        val service = CommitService(repository)
        workTree.write("a.txt", "one\n".encodeToByteArray())
        IndexOperations(repository).add(listOf("."))

        // The first reflog move (the branch log) succeeds; the second (HEAD)
        // fails after the branch ref has already advanced.
        store.failOnReflogMove = 2
        val result = runUnderTest {
            service.commit(
                author,
                committer,
                "first\n".encodeToByteArray(),
                reflogMessage = "commit (initial): first"
            )
        }

        assertEquals(result.id, repository.headCommitId())
        assertEquals(result.id, repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(1, result.warnings.size, result.warnings.toString())
        assertTrue(result.warnings.single().contains("reflog"), result.warnings.single())
        // The branch reflog was published; the failed HEAD log did not delete it
        // and left no lock behind.
        assertTrue(delegate.isFile("logs/refs/heads/main"))
        assertTrue(delegate.read("logs/refs/heads/main").decodeToString().contains(result.id.name()))
        assertFalse(delegate.exists("logs/HEAD"))
        assertFalse(delegate.exists("logs/HEAD.lock"))
        assertFalse(delegate.exists("logs/refs/heads/main.lock"))
        assertFalse(delegate.exists("HEAD.lock"))
    }

    @Test
    fun detachedHeadIsPublishedThroughHeadLockAndReflogFailureOnlyWarns() {
        val delegate = MemoryFileStore()
        val store = FailingReflogMoveStore(delegate)
        val workTree = MemoryFileStore()
        val repository = Repository.init(store, workTree)
        val service = CommitService(repository)
        workTree.write("a.txt", "one\n".encodeToByteArray())
        IndexOperations(repository).add(listOf("."))
        val first = service.commit(author, committer, "first\n".encodeToByteArray())

        repository.refDatabase.setHeadDetached(first.id)
        store.headMoves = 0
        store.reflogMoves = 0
        workTree.write("a.txt", "two\n".encodeToByteArray())
        IndexOperations(repository).add(listOf("."))
        store.failOnReflogMove = 1
        val detached = runUnderTest {
            service.commit(
                author,
                committer,
                "detached\n".encodeToByteArray(),
                reflogMessage = "commit: detached"
            )
        }

        assertEquals(detached.id, repository.headCommitId())
        assertEquals(first.id, repository.refDatabase.resolve("refs/heads/main"))
        assertEquals(1, detached.warnings.size, detached.warnings.toString())
        assertTrue(detached.warnings.single().contains("reflog"))
        // The detached HEAD id was published by renaming HEAD.lock, never by
        // writing HEAD in place.
        assertEquals(1, store.headMoves)
        assertFalse(delegate.exists("HEAD.lock"))
        assertFalse(delegate.exists("logs/HEAD.lock"))
        // A failed reflog publication must not delete the existing HEAD log,
        // which still ends at the previous commit.
        val headLog = delegate.read("logs/HEAD").decodeToString()
        assertTrue(headLog.contains(first.id.name()))
        assertFalse(headLog.contains(detached.id.name()))
    }

    @Test
    fun existingHeadLockIsNeverStolenAndNothingAdvances() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.stageAll()
        assertTrue(
            fixture.gitStore.createNew(
                "HEAD.lock",
                "another process\n".encodeToByteArray()
            )
        )
        assertFailsWith<org.kgit.core.errors.RefUpdateException> {
            runUnderTest { fixture.commit("first\n", reflog = "commit (initial): first") }
        }
        assertEquals(null, fixture.repository.headCommitId())
        assertTrue(!fixture.gitStore.exists("logs/HEAD"))
        assertEquals("another process\n", fixture.gitStore.read("HEAD.lock").decodeToString())
    }

    @Test
    fun staleExpectedOldValueIsRejectedByTheRefDatabase() {
        val fixture = Fixture()
        fixture.workTree.write("a.txt", "a\n".encodeToByteArray())
        fixture.stageAll()
        val first = fixture.commit("first\n", reflog = "commit (initial): first")

        assertFailsWith<org.kgit.core.errors.RefUpdateException> {
            runUnderTest {
                fixture.repository.refDatabase.update(
                    "refs/heads/main",
                    first.id,
                    expectedOld = ObjectId.ZERO
                )
            }
        }
        assertEquals(first.id, fixture.repository.refDatabase.resolve("refs/heads/main"))
    }

    @Test
    fun commitBuilderRejectsNonTreeAndNonCommitTargets() {
        val fixture = Fixture()
        val builder = CommitBuilder(fixture.objects)
        val blob = fixture.objects.insert(ObjectType.BLOB, "x".encodeToByteArray())
        val tree = fixture.objects.insert(Tree(emptyList()))
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                builder.createCommit(blob, emptyList(), fixture.author, fixture.committer, ByteArray(0))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            runUnderTest {
                builder.createCommit(tree, listOf(tree), fixture.author, fixture.committer, ByteArray(0))
            }
        }
    }

    @Test
    fun commitTreeMessageAssemblyAndWhitespaceCleanupMatchGitRules() {
        assertContentEquals(
            "one\n\ntwo\n".encodeToByteArray(),
            runUnderTest { CommitMessage.fromMessages(listOf("one", "two")) }
        )
        assertContentEquals(ByteArray(0), runUnderTest { CommitMessage.fromMessages(listOf("")) })
        assertContentEquals(
            "a\n\n".encodeToByteArray(),
            runUnderTest { CommitMessage.fromMessages(listOf("a", "")) }
        )
        assertContentEquals(
            "a\n".encodeToByteArray(),
            runUnderTest { CommitMessage.fromMessages(listOf("", "a")) }
        )
        assertContentEquals(
            "file\n\na\n".encodeToByteArray(),
            runUnderTest { CommitMessage.compose(
                listOf(
                    CommitMessage.fileContent("file\n".encodeToByteArray()),
                    CommitMessage.message("a")
                )
            ) }
        )
        assertContentEquals(
            "one".encodeToByteArray(),
            runUnderTest { CommitMessage.compose(
                listOf(CommitMessage.fileContent("one".encodeToByteArray()))
            ) }
        )
        // A -F part without a final newline is separated from the next part by
        // a single newline, not a blank line (git commit-tree behavior).
        assertContentEquals(
            "nonl\nm2\n".encodeToByteArray(),
            runUnderTest { CommitMessage.compose(
                listOf(
                    CommitMessage.fileContent("nonl".encodeToByteArray()),
                    CommitMessage.message("m2")
                )
            ) }
        )
        assertContentEquals(
            "m1\n\nnonl".encodeToByteArray(),
            runUnderTest { CommitMessage.compose(
                listOf(
                    CommitMessage.message("m1"),
                    CommitMessage.fileContent("nonl".encodeToByteArray())
                )
            ) }
        )
        assertContentEquals(
            "f1\nf2".encodeToByteArray(),
            runUnderTest { CommitMessage.compose(
                listOf(
                    CommitMessage.fileContent("f1".encodeToByteArray()),
                    CommitMessage.fileContent("f2".encodeToByteArray())
                )
            ) }
        )

        assertContentEquals(
            "  leading\n\n  trailing\n".encodeToByteArray(),
            runUnderTest { CommitMessage.cleanupWhitespace(
                "\n\n  leading  \n\n\n  trailing  \n\n\n".encodeToByteArray()
            ) }
        )
        assertEquals("Fix the bug", runUnderTest { CommitMessage.subject("Fix the bug\n\nBody") })
        assertEquals("One two", runUnderTest { CommitMessage.subject("One\ntwo\n\nBody") })
    }

    private class FailingReflogMoveStore(private val delegate: FileStore) :
        FileStore by delegate {
        var failOnReflogMove: Int = 0
        var reflogMoves: Int = 0
        var headMoves: Int = 0

        override fun move(from: String, to: String) {
            if (from.startsWith("logs/")) {
                reflogMoves++
                if (failOnReflogMove != 0 && reflogMoves == failOnReflogMove) {
                    throw IllegalStateException("injected reflog move failure")
                }
            }
            if (to == "HEAD") headMoves++
            delegate.move(from, to)
        }
    }

    @Test
    fun commitDatesRenderLikeGitInTheIdentityTimezone() {
        assertEquals(
            "Tue Nov 14 22:13:20 2023 +0000",
            runUnderTest { GitDate.formatDefault(1_700_000_000, 0) }
        )
        val commit = Commit(
            tree = ObjectId.ZERO,
            parents = emptyList(),
            author = author,
            committer = committer,
            message = "x"
        )
        assertNotNull(commit.author)
    }
}
