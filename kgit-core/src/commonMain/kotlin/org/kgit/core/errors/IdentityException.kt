package org.kgit.core.errors

/**
 * Thrown when an author or committer identity cannot be resolved, for example
 * because neither the environment nor the repository configuration supplies a
 * name and email address.
 */
class IdentityException(message: String) : RuntimeException(message)
