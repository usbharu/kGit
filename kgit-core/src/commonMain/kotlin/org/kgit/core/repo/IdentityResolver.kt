package org.kgit.core.repo

import org.kgit.core.errors.IdentityException
import org.kgit.core.objects.PersonIdent
import org.kgit.core.util.GitDate
import org.kgit.core.util.GitDateValue

/**
 * Resolves the author and committer identities used when creating commits.
 *
 * Precedence follows Git's identity rules:
 *
 * 1. an explicit `--author` value (author only);
 * 2. `GIT_AUTHOR_*` / `GIT_COMMITTER_*` environment variables;
 * 3. `user.name` / `user.email` from the repository configuration;
 * 4. the `EMAIL` environment variable when `user.email` is not configured;
 * 5. the supplied "now" and local timezone offset when no date was given.
 *
 * When an author-specific name or email is absent it falls back to the
 * committer's value, which in the usual case is also the shared `user.*`
 * configuration.
 *
 * Dates accept Git's raw format (`@<epoch> <+HHMM>` or `<epoch> <+HHMM>`),
 * ISO 8601, RFC 2822 and Git's default `EEE MMM d HH:mm:ss yyyy +HHMM` form;
 * see [GitDate.parse]. Time is injected rather than read from a platform clock
 * so this class stays pure common code and is deterministic in tests.
 */
class IdentityResolver(
    private val config: GitConfig,
    private val env: Map<String, String> = emptyMap(),
    private val nowEpochSeconds: Long,
    private val localOffsetMinutes: Int
) {
    init {
        require(localOffsetMinutes in -GitDateValue.MAX_OFFSET_MINUTES..GitDateValue.MAX_OFFSET_MINUTES) {
            "timezone offset out of range: $localOffsetMinutes minutes"
        }
    }

    /** Both identities resolved together. */
    data class Identities(val author: PersonIdent, val committer: PersonIdent)

    /** Resolves the author and committer for a new commit. */
    fun resolveIdentities(explicitAuthor: String? = null): Identities =
        Identities(
            author = resolveAuthor(explicitAuthor),
            committer = resolveCommitter()
        )

    /**
     * Resolves the author identity.
     *
     * @param explicitAuthor optional `Name <email>` supplied by `--author`.
     */
    fun resolveAuthor(explicitAuthor: String? = null): PersonIdent {
        val committer = resolveCommitter()
        val explicit = explicitAuthor?.let { parseExplicitIdentity(it) }
        val authorName = explicit?.first
            ?: envValue("GIT_AUTHOR_NAME")
            ?: configValue("name")
            ?: committer.name
        val authorEmail = explicit?.second
            ?: envValue("GIT_AUTHOR_EMAIL")
            ?: configValue("email")
            ?: committer.email
        val date = authorDate()
        return PersonIdent(
            name = authorName,
            email = authorEmail,
            whenSeconds = date.epochSeconds,
            tzOffsetMinutes = date.offsetMinutes
        )
    }

    /** Resolves the committer identity. */
    fun resolveCommitter(): PersonIdent {
        val name = envValue("GIT_COMMITTER_NAME") ?: configValue("name")
            ?: throw IdentityException(
                "unable to auto-detect committer name; set user.name in the repository " +
                    "configuration or GIT_COMMITTER_NAME in the environment"
            )
        val email = envValue("GIT_COMMITTER_EMAIL")
            ?: configValue("email")
            ?: envValue("EMAIL")
            ?: throw IdentityException(
                "unable to auto-detect committer email; set user.email in the repository " +
                    "configuration, GIT_COMMITTER_EMAIL, or EMAIL in the environment"
            )
        val date = committerDate()
        return PersonIdent(name, email, date.epochSeconds, date.offsetMinutes)
    }

    /** Parses `Name <email>` using Git's basic identity syntax. */
    fun parseExplicitIdentity(value: String): Pair<String, String> {
        val text = value.trim()
        val open = text.lastIndexOf('<')
        val close = text.lastIndexOf('>')
        if (open <= 0 || close <= open + 1 || close != text.lastIndex) {
            throw IdentityException(
                "invalid author identity '$value' (expected 'Name <email>')"
            )
        }
        val name = text.substring(0, open).trim()
        val email = text.substring(open + 1, close).trim()
        if (name.isEmpty()) {
            throw IdentityException("author identity '$value' has an empty name")
        }
        if (email.isEmpty()) {
            throw IdentityException("author identity '$value' has an empty email address")
        }
        try {
            PersonIdent(name, email, nowEpochSeconds, localOffsetMinutes)
        } catch (exception: IllegalArgumentException) {
            throw IdentityException("invalid author identity '$value': ${exception.message}")
        }
        return name to email
    }

    private fun authorDate(): GitDateValue =
        envValue("GIT_AUTHOR_DATE")?.let(::parseDate)
            ?: GitDateValue(nowEpochSeconds, localOffsetMinutes)

    private fun committerDate(): GitDateValue =
        envValue("GIT_COMMITTER_DATE")?.let(::parseDate)
            ?: GitDateValue(nowEpochSeconds, localOffsetMinutes)

    private fun parseDate(value: String): GitDateValue = try {
        GitDate.parse(value, localOffsetMinutes)
    } catch (exception: IllegalArgumentException) {
        throw IdentityException("invalid Git date '$value': ${exception.message}")
    }

    private fun envValue(key: String): String? =
        env[key]?.takeIf { it.isNotBlank() }

    private fun configValue(key: String): String? =
        config.getString("user", null, key)?.takeIf { it.isNotBlank() }
}
