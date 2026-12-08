package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

/**
 * The common locator is not wired into the JVM host yet, but Phase 2 hosts will
 * rely on it for JS / Native / Wasm discovery. These tests pin the Git rules
 * rather than any host path implementation.
 */
@MutationTest
class RepositoryLocatorTest {
    @Test
    fun discoversWorkingTreeFromNestedDirectory() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/sub",
                "/work/.git",
                "/work/.git/objects",
                "/work/.git/refs"
            ),
            files = mapOf("/work/.git/HEAD" to "ref: refs/heads/main\n")
        )

        val location = runUnderTest { RepositoryLocator.locate(fs.path("/work/sub")) }

        assertEquals("/work/.git", location.gitDir.value)
        assertEquals("/work", location.workTree?.value)
    }

    @Test
    fun followsGitDirFileIncludingRelativeTargets() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/sub",
                "/actual.git",
                "/actual.git/objects",
                "/actual.git/refs"
            ),
            files = mapOf(
                "/work/.git" to "gitdir: ../actual.git\n",
                "/actual.git/HEAD" to "ref: refs/heads/main\n"
            )
        )

        val location = runUnderTest { RepositoryLocator.locate(fs.path("/work/sub")) }

        assertEquals("/actual.git", location.gitDir.value)
        assertEquals("/work", location.workTree?.value)
    }

    @Test
    fun followsGitDirFileWithAbsoluteTarget() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/sub",
                "/actual.git",
                "/actual.git/objects",
                "/actual.git/refs"
            ),
            files = mapOf(
                "/work/.git" to "gitdir: /actual.git\n",
                "/actual.git/HEAD" to "ref: refs/heads/main\n"
            )
        )

        val location = runUnderTest { RepositoryLocator.locate(fs.path("/work/sub")) }

        assertEquals("/actual.git", location.gitDir.value)
        assertEquals("/work", location.workTree?.value)
    }

    @Test
    fun locateAtAcceptsWorkingTreeAndRejectsUnrelatedDirectory() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/.git",
                "/work/.git/objects",
                "/work/.git/refs",
                "/plain"
            ),
            files = mapOf("/work/.git/HEAD" to "ref: refs/heads/main\n")
        )

        val location = runUnderTest { RepositoryLocator.locateAt(fs.path("/work")) }
        assertEquals("/work/.git", location.gitDir.value)
        assertEquals("/work", location.workTree?.value)

        assertFailsWith<RepositoryNotFoundException> {
            runUnderTest { RepositoryLocator.locateAt(fs.path("/plain")) }
        }
    }

    @Test
    fun recognizesBareRepositoryWhenWalkingFromInside() {
        val fs = FakeFs(
            directories = setOf(
                "/bare",
                "/bare/objects",
                "/bare/refs"
            ),
            files = mapOf("/bare/HEAD" to "ref: refs/heads/main\n")
        )

        val location = runUnderTest { RepositoryLocator.locate(fs.path("/bare")) }

        assertEquals("/bare", location.gitDir.value)
        assertNull(location.workTree)
    }

    @Test
    fun treatsGitDirectoryAsItsParentsRepository() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/.git",
                "/work/.git/objects",
                "/work/.git/refs"
            ),
            files = mapOf("/work/.git/HEAD" to "ref: refs/heads/main\n")
        )

        val location = runUnderTest { RepositoryLocator.locate(fs.path("/work/.git")) }

        assertEquals("/work/.git", location.gitDir.value)
        assertEquals("/work", location.workTree?.value)
    }

    @Test
    fun brokenGitDirFileDoesNotFallBackToTheParentRepository() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/sub",
                "/work/.git",
                "/work/.git/objects",
                "/work/.git/refs"
            ),
            files = mapOf(
                "/work/.git/HEAD" to "ref: refs/heads/main\n",
                "/work/sub/.git" to "gitdir: ../missing.git\n"
            )
        )

        val failure = assertFailsWith<RepositoryNotFoundException> {
            runUnderTest { RepositoryLocator.locate(fs.path("/work/sub")) }
        }

        assertTrue(failure.message!!.contains("/work/sub/.git"), failure.message)
    }

    @Test
    fun aGitDirectoryThatIsNotAGitDirStillAllowsParentDiscovery() {
        val fs = FakeFs(
            directories = setOf(
                "/work",
                "/work/sub",
                "/work/sub/.git",
                "/work/.git",
                "/work/.git/objects",
                "/work/.git/refs"
            ),
            files = mapOf("/work/.git/HEAD" to "ref: refs/heads/main\n")
        )

        val location = runUnderTest { RepositoryLocator.locate(fs.path("/work/sub")) }

        assertEquals("/work/.git", location.gitDir.value)
        assertEquals("/work", location.workTree?.value)
    }

    @Test
    fun rejectsMissingStartingPath() {
        val fs = FakeFs(directories = emptySet(), files = emptyMap())

        assertFailsWith<RepositoryNotFoundException> {
            runUnderTest { RepositoryLocator.locate(fs.path("/missing")) }
        }
    }
}

private class FakeFs(
    val directories: Set<String>,
    val files: Map<String, String>
) {
    fun path(value: String): RepositoryPath = FakePath(this, normalizePath(value))
}

private class FakePath(
    private val fs: FakeFs,
    override val value: String
) : RepositoryPath {
    override fun resolve(path: String): RepositoryPath {
        val resolved = if (path.startsWith("/")) path else "$value/$path"
        return FakePath(fs, normalizePath(resolved))
    }

    override fun normalize(): RepositoryPath = FakePath(fs, normalizePath(value))

    override fun parent(): RepositoryPath? {
        if (value == "/") return null
        val index = value.lastIndexOf('/')
        if (index < 0) return null
        val parent = if (index == 0) "/" else value.substring(0, index)
        return FakePath(fs, parent)
    }

    override fun fileName(): String? =
        if (value == "/") null else value.substringAfterLast('/')

    override fun exists(): Boolean =
        fs.directories.contains(value) || fs.files.containsKey(value)

    override fun isDirectory(): Boolean = fs.directories.contains(value)

    override fun isRegularFile(): Boolean = fs.files.containsKey(value)

    override fun readText(): String =
        fs.files[value] ?: throw NoSuchFileExceptionForFake(value)
}

private fun normalizePath(path: String): String {
    val absolute = path.startsWith("/")
    val components = ArrayList<String>()
    for (component in path.split('/')) {
        when (component) {
            "", "." -> Unit
            ".." -> if (components.isNotEmpty()) components.removeAt(components.lastIndex)
            else -> components.add(component)
        }
    }
    val joined = components.joinToString("/")
    return when {
        absolute -> "/$joined"
        joined.isEmpty() -> "."
        else -> joined
    }
}

private class NoSuchFileExceptionForFake(path: String) : RuntimeException(path)
