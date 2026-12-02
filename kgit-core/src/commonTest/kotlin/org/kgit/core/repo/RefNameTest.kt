package org.kgit.core.repo

import org.kgit.core.fs.MemoryFileStore
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RefNameTest {
    private val database = RefDatabase(MemoryFileStore())

    @Test
    fun acceptsNormalRefNames() {
        val valid = listOf(
            "refs/heads/main",
            "refs/heads/feature/foo-bar_baz",
            "refs/tags/v1.0.0",
            "refs/remotes/origin/main",
            "refs/heads/日本語",
            "refs/heads/a.b",
            "refs/heads/foo-",
            "refs/heads/x./y"
        )
        for (name in valid) {
            assertTrue(database.isValidRefName(name), "expected '$name' to be valid")
        }
    }

    @Test
    fun rejectsInvalidRefNames() {
        val invalid = listOf(
            "",
            "HEAD",
            "main",
            "@",
            ".",
            "..",
            "/refs/heads/main",
            "refs/heads/main/",
            "refs//heads/main",
            "refs/heads/.hidden",
            "refs/heads/foo.lock",
            "refs/heads/foo.lock/bar",
            "refs/heads/foo..bar",
            "refs/heads/foo bar",
            "refs/heads/foo\tbar",
            "refs/heads/foo\nbar",
            "refs/heads/foo\rbar",
            "refs/heads/foo\u0001bar",
            "refs/heads/foo~bar",
            "refs/heads/foo^bar",
            "refs/heads/foo:bar",
            "refs/heads/foo?bar",
            "refs/heads/foo*bar",
            "refs/heads/foo[bar",
            "refs/heads/foo\\bar",
            "refs/heads/foo@{bar",
            "refs/heads/end.",
            "refs/heads/foo/."
        )
        for (name in invalid) {
            assertFalse(database.isValidRefName(name), "expected '$name' to be invalid")
        }
    }
}
