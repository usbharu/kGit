package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.kgit.core.ObjectId
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest
import org.kgit.core.worktree.TestFile
import org.kgit.core.worktree.WorktreeFixture

@MutationTest
class BranchServiceTest {
    private class Fixture {
        val base = WorktreeFixture()
        val treeA = base.tree(listOf(TestFile.text("a.txt", "A\n")))
        val commitA = base.commit(treeA, message = "A")
        val treeB = base.tree(listOf(TestFile.text("a.txt", "B\n")))
        val commitB = base.commit(treeB, listOf(commitA), message = "B")
        val treeC = base.tree(listOf(TestFile.text("a.txt", "C\n")))
        val commitC = base.commit(treeC, listOf(commitA), message = "C")

        init {
            base.setMain(commitB)
            base.setBranch("side", commitA)
            base.setBranch("unmerged", commitC)
        }

        fun service() = BranchService(base.repository)
    }

    @Test
    fun listsBranchesSortedWithTheCurrentOneMarked() {
        val fixture = Fixture()
        val branches = runUnderTest { fixture.service().list() }

        assertEquals(
            listOf("main", "side", "unmerged"),
            branches.map { it.name }
        )
        assertEquals(listOf("main"), branches.filter { it.current }.map { it.name })
        assertEquals(fixture.commitB, branches.first { it.name == "main" }.objectId)
        assertTrue(branches.none { it.remote })
    }

    @Test
    fun createsBranchesAndRefusesToForceUpdateTheCheckedOutBranch() {
        val fixture = Fixture()
        val service = fixture.service()

        val created = runUnderTest {
            service.create("new", startPoint = fixture.commitC.name(), ident = fixture.base.ident)
        }
        assertEquals(fixture.commitC, created.objectId)
        assertEquals(null, created.previousId)
        assertEquals(fixture.commitC, fixture.base.repository.refDatabase.resolve("refs/heads/new"))
        assertTrue(
            fixture.base.gitStore.read("logs/refs/heads/new").decodeToString()
                .contains("branch: Created from ${fixture.commitC.name()}")
        )

        assertFailsWith<BranchAlreadyExistsException> {
            runUnderTest { service.create("new", ident = fixture.base.ident) }
        }
        val forced = runUnderTest {
            service.create(
                "new",
                startPoint = fixture.commitA.name(),
                force = true,
                ident = fixture.base.ident
            )
        }
        assertEquals(fixture.commitC, forced.previousId)
        assertEquals(fixture.commitA, fixture.base.repository.refDatabase.resolve("refs/heads/new"))

        assertFailsWith<BranchInUseException> {
            runUnderTest {
                service.create("main", startPoint = fixture.commitA.name(), force = true, ident = fixture.base.ident)
            }
        }
    }

    @Test
    fun deletesOnlyMergedBranchesUnlessForced() {
        val fixture = Fixture()
        val service = fixture.service()

        // side points at A, an ancestor of main at B.
        assertEquals(fixture.commitA, runUnderTest { service.delete("side").objectId })
        assertEquals(null, fixture.base.repository.refDatabase.resolve("refs/heads/side"))

        val notMerged = assertFailsWith<BranchNotMergedException> {
            runUnderTest { service.delete("unmerged") }
        }
        assertEquals("unmerged", notMerged.branchName)
        assertNotNull(fixture.base.repository.refDatabase.resolve("refs/heads/unmerged"))

        assertEquals(fixture.commitC, runUnderTest { service.delete("unmerged", force = true).objectId })
        assertFailsWith<BranchInUseException> { runUnderTest { service.delete("main") } }
        assertFailsWith<BranchNotFoundException> { runUnderTest { service.delete("missing") } }
    }

    @Test
    fun deletesUsingTheConfiguredBranchUpstreamWhenPresent() {
        val fixture = Fixture()
        val service = fixture.service()
        val mergedIntoUpstream = fixture.base.commit(
            fixture.treeC,
            listOf(fixture.commitA, fixture.commitC),
            "merge feat into up"
        )
        fixture.base.setBranch("up", mergedIntoUpstream)
        fixture.base.setBranch("feat", fixture.commitC)
        fixture.base.repository.config.setString("branch", "feat", "remote", ".")
        fixture.base.repository.config.setString(
            "branch", "feat", "merge", "refs/heads/up"
        )

        val deleted = runUnderTest { service.delete("feat") }
        assertEquals(fixture.commitC, deleted.objectId)
        assertTrue(deleted.warnings.single().contains("merged to"), deleted.warnings.toString())
        assertEquals(null, fixture.base.repository.refDatabase.resolve("refs/heads/feat"))

        // feat2 is reachable from HEAD but not from its configured upstream.
        fixture.base.setMain(mergedIntoUpstream)
        fixture.base.setBranch("feat2", fixture.commitC)
        fixture.base.setBranch("up", fixture.commitA)
        fixture.base.repository.config.setString("branch", "feat2", "remote", ".")
        fixture.base.repository.config.setString(
            "branch", "feat2", "merge", "refs/heads/up"
        )
        val refused = assertFailsWith<BranchNotMergedException> {
            runUnderTest { service.delete("feat2") }
        }
        assertEquals("feat2", refused.branchName)
        assertNotNull(fixture.base.repository.refDatabase.resolve("refs/heads/feat2"))
    }

    @Test
    fun resolvesMergedUpstreamThroughCustomFetchRefspec() {
        val fixture = Fixture()
        val service = fixture.service()
        val mergedIntoFeature = fixture.base.commit(
            fixture.treeB,
            listOf(fixture.commitB, fixture.commitC),
            "merge feat into feature"
        )
        fixture.base.setBranch("feat", fixture.commitC)
        fixture.base.repository.config.setString("branch", "feat", "remote", "origin")
        fixture.base.repository.config.setString(
            "branch",
            "feat",
            "merge",
            "refs/heads/feature"
        )
        fixture.base.repository.config.setString(
            "remote",
            "origin",
            "fetch",
            "+refs/heads/*:refs/remotes/origin/mirror/*"
        )
        // The conventional ref is stale and does not contain feat; only the
        // custom fetch mapping's tracking ref proves feat is merged upstream.
        fixture.base.repository.refDatabase.update(
            "refs/remotes/origin/feature",
            fixture.commitA,
            ObjectId.ZERO
        )
        fixture.base.repository.refDatabase.update(
            "refs/remotes/origin/mirror/feature",
            mergedIntoFeature,
            ObjectId.ZERO
        )

        val deleted = runUnderTest { service.delete("feat") }
        assertEquals(fixture.commitC, deleted.objectId)
        assertTrue(
            deleted.warnings.single().contains("refs/remotes/origin/mirror/feature"),
            deleted.warnings.toString()
        )
        assertEquals(null, fixture.base.repository.refDatabase.resolve("refs/heads/feat"))
    }

    @Test
    fun filtersBranchPatterns() {
        val fixture = Fixture()
        val service = fixture.service()
        assertEquals(
            listOf("side"),
            runUnderTest { service.list(pattern = "s*") }.map { it.name }
        )
        assertEquals(
            listOf("main"),
            runUnderTest { service.list(pattern = "mai?") }.map { it.name }
        )
    }
}
