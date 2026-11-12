package org.kgit.cli

/**
 * The CLI uses the common revision resolver directly. The alias keeps the short
 * name used by the command implementations while ensuring there is exactly one
 * implementation of Git revision syntax in the codebase.
 */
internal typealias RevisionParser = org.kgit.core.revwalk.RevisionParser
