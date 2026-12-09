package org.kgit.core.repo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.kgit.core.errors.IdentityException
import org.kgit.core.testing.MutationTest
import org.kgit.core.testing.runUnderTest

@MutationTest
class IdentityResolverTest {
    private fun config(name: String? = null, email: String? = null): GitConfig =
        GitConfig().apply {
            if (name != null) setString("user", null, "name", name)
            if (email != null) setString("user", null, "email", email)
        }

    private fun resolver(
        config: GitConfig = config("Config Name", "config@example.com"),
        env: Map<String, String> = emptyMap()
    ): IdentityResolver = IdentityResolver(
        config = config,
        env = env,
        nowEpochSeconds = 1_700_000_000,
        localOffsetMinutes = 540
    )

    @Test
    fun configIdentityAndFallbackClockAreUsedWhenNoEnvironmentIsPresent() {
        val resolver = resolver()
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals("Config Name", identities.author.name)
        assertEquals("config@example.com", identities.author.email)
        assertEquals(1_700_000_000, identities.author.whenSeconds)
        assertEquals(540, identities.author.tzOffsetMinutes)
        assertEquals(identities.author, identities.committer)
    }

    @Test
    fun environmentOverridesConfigAndDatesKeepTheirOwnOffsets() {
        val resolver = resolver(
            env = mapOf(
                "GIT_AUTHOR_NAME" to "Env Author",
                "GIT_AUTHOR_EMAIL" to "author@example.com",
                "GIT_AUTHOR_DATE" to "@1700000000 +0900",
                "GIT_COMMITTER_NAME" to "Env Committer",
                "GIT_COMMITTER_EMAIL" to "committer@example.com",
                "GIT_COMMITTER_DATE" to "1700000100 -0530"
            )
        )
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals("Env Author", identities.author.name)
        assertEquals("author@example.com", identities.author.email)
        assertEquals(1_700_000_000, identities.author.whenSeconds)
        assertEquals(540, identities.author.tzOffsetMinutes)
        assertEquals("Env Committer", identities.committer.name)
        assertEquals("committer@example.com", identities.committer.email)
        assertEquals(1_700_000_100, identities.committer.whenSeconds)
        assertEquals(-330, identities.committer.tzOffsetMinutes)
    }

    @Test
    fun zoneLessEnvironmentDatesUseTheHostLocalOffset() {
        val resolver = resolver(
            env = mapOf(
                "GIT_AUTHOR_DATE" to "2023-11-14 22:13:20",
                "GIT_COMMITTER_DATE" to "@1700000000"
            )
        )
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals(1_699_967_600, identities.author.whenSeconds)
        assertEquals(540, identities.author.tzOffsetMinutes)
        assertEquals(1_700_000_000, identities.committer.whenSeconds)
        assertEquals(540, identities.committer.tzOffsetMinutes)
    }

    @Test
    fun explicitAuthorOverridesNameAndEmailButNotDate() {
        val resolver = resolver(
            env = mapOf("GIT_AUTHOR_DATE" to "@123 +0200")
        )
        val identities = runUnderTest {
            resolver.resolveIdentities("Explicit Person <explicit@example.com>")
        }
        assertEquals("Explicit Person", identities.author.name)
        assertEquals("explicit@example.com", identities.author.email)
        assertEquals(123, identities.author.whenSeconds)
        assertEquals(120, identities.author.tzOffsetMinutes)
        assertEquals("Config Name", identities.committer.name)
    }

    @Test
    fun explicitAuthorAllowsAnEmptyEmailAddress() {
        val resolver = resolver()
        val identities = runUnderTest { resolver.resolveIdentities("Bob <>") }

        assertEquals("Bob", identities.author.name)
        assertEquals("", identities.author.email)
        assertEquals("Config Name", identities.committer.name)
    }

    @Test
    fun sharedConfigWinsOverCommitterEnvironmentForTheAuthorJustLikeGit() {
        val resolver = resolver(
            config = config("Config Name", "config@example.com"),
            env = mapOf(
                "GIT_COMMITTER_NAME" to "Committer Env",
                "GIT_COMMITTER_EMAIL" to "committer@example.com"
            )
        )
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals("Config Name", identities.author.name)
        assertEquals("config@example.com", identities.author.email)
        assertEquals("Committer Env", identities.committer.name)
        assertEquals("committer@example.com", identities.committer.email)
    }

    @Test
    fun missingAuthorSpecificValuesFallBackToCommitterValues() {
        val resolver = resolver(
            config = GitConfig(),
            env = mapOf(
                "GIT_COMMITTER_NAME" to "Only Committer",
                "GIT_COMMITTER_EMAIL" to "only@example.com"
            )
        )
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals("Only Committer", identities.author.name)
        assertEquals("only@example.com", identities.author.email)
    }

    @Test
    fun missingIdentityIsReportedInsteadOfInventingAUsername() {
        val resolver = resolver(config = GitConfig())
        val failure = assertFailsWith<IdentityException> {
            runUnderTest { resolver.resolveCommitter() }
        }
        assertEquals(true, failure.message!!.contains("user.name"))
    }

    @Test
    fun emailEnvironmentVariableSuppliesAMissingConfiguredEmail() {
        val resolver = resolver(
            config = config("Config Name", email = null),
            env = mapOf("EMAIL" to "env@example.com")
        )
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals("Config Name", identities.committer.name)
        assertEquals("env@example.com", identities.committer.email)
        assertEquals("env@example.com", identities.author.email)
    }

    @Test
    fun configuredEmailWinsOverTheEmailEnvironmentVariable() {
        val resolver = resolver(
            config = config("Config Name", "config@example.com"),
            env = mapOf("EMAIL" to "env@example.com")
        )
        val identities = runUnderTest { resolver.resolveIdentities() }
        assertEquals("config@example.com", identities.committer.email)
    }

    @Test
    fun malformedExplicitAuthorIsRejected() {
        for (value in listOf("No Email", "<only@example.com>", "Name <a> trailing")) {
            val resolver = resolver()
            assertFailsWith<IdentityException>(value) {
                runUnderTest { resolver.resolveAuthor(value) }
            }
        }
    }
}
