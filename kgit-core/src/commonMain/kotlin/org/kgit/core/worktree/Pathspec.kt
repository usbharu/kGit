package org.kgit.core.worktree

import org.kgit.core.util.CompiledPattern
import org.kgit.core.util.WildMatch

/**
 * Git-style pathspec matching shared by `add`, `rm`, `ls-files` and working-tree
 * walking.
 *
 * Git pathspecs are not ordinary filesystem globs. The behaviour reproduced
 * here is, for a pathspec relative to the repository root:
 *
 * - `.` selects every path; the empty string selects nothing and is rejected by
 *   the CLI before it reaches this class;
 * - a literal path matches itself and every path below it;
 * - a pathspec ending in `/` is directory-only: it selects the contents of
 *   matching directories, never a file with the same name;
 * - a wildcard pathspec also matches the literal path spelled by the pattern
 *   after removing escapes, so `[ab]/file` selects `[ab]/file`, `a/file` and
 *   `b/file`, while `a\*b` selects only `a*b`;
 * - `*` matches any sequence of bytes, including `/`;
 * - `?` matches exactly one byte (Git's pathspec `?` also crosses `/`);
 * - `[...]` is a byte-oriented character class, with `!`/`^` negation,
 *   ranges and POSIX classes such as `[:digit:]`;
 * - `**` behaves like `*` (it matches across directory separators);
 * - `\` escapes the next metacharacter;
 * - when a directory-only wildcard matches a directory prefix, the whole
 *   subtree is selected (a `d*` pathspec with a trailing slash selects
 *   `d1/a.txt`). A wildcard without a trailing slash only selects full-path
 *   matches; `*.txt` does not select `d.txt/a.md`.
 *
 * Callers must pass a repository-relative pathspec. [normalize] removes `.`
 * components and resolves `..` while refusing to escape the repository root.
 * It deliberately keeps backslash escapes intact, unlike filesystem path
 * normalization; on POSIX a backslash can also be a literal file-name
 * character, so matching tries both the raw pattern and the unescaped literal.
 */
class Pathspec private constructor(
    val pattern: String,
    private val literal: String,
    private val wildcard: CompiledPattern?,
    /** True when the pathspec ended in `/` and selects directory contents only. */
    val directoryOnly: Boolean
) {
    /** The pattern without a trailing directory-only `/`. */
    private val rawBody: String =
        if (directoryOnly && pattern.endsWith("/")) pattern.dropLast(1) else pattern

    /** The pattern without a trailing directory-only `/`, before unescaping. */
    val rawPattern: String get() = rawBody

    /** True when this pathspec contains an unescaped wildcard. */
    val hasWildcard: Boolean get() = wildcard != null

    /** True when this pathspec selects every path (`.`). */
    val matchesEverything: Boolean get() = pattern == "."

    /**
     * The pathspec with backslash escapes removed. Wildcard characters remain
     * in the string because Git also selects the path whose name is literally
     * the pathspec text.
     */
    val literalPath: String get() = literal

    /** Returns true when [path] (repository-relative) is selected. */
    fun matches(path: String): Boolean {
        if (matchesEverything) return true

        if (directoryOnly) {
            // Git treats a trailing-slash pathspec as a literal directory
            // prefix. Wildcards are not expanded: `d*/` selects a directory
            // literally named `d*`, and `d1/` selects `d1/...`.
            return rawBody.isNotEmpty() && path.startsWith("$rawBody/")
        }

        // Git first compares the raw spelling as a literal prefix, then tries
        // the unescaped spelling as an exact path, and finally runs wildmatch.
        // The unescaped fallback is exact-only: `a\b` selects the file `ab`
        // when it exists, but not the subtree `ab/...`.
        if (rawBody.isNotEmpty() &&
            (path == rawBody || path.startsWith("$rawBody/"))
        ) {
            return true
        }
        if (literal.isNotEmpty() && path == literal) return true
        return wildcard?.matches(path) ?: false
    }

    override fun toString(): String = "Pathspec($pattern)"

    companion object {
        /**
         * Normalizes a pathspec relative to the repository root.
         *
         * Empty components and `.` are dropped. `..` pops a component and is
         * rejected when it would leave the repository. A trailing `/` is kept
         * because it makes the pathspec directory-only. Backslash escapes are
         * preserved because they are pathspec syntax, not separators; a leading
         * `\` therefore escapes the first character rather than denoting an
         * absolute path. `/`-prefixed and Windows drive paths are rejected.
         *
         * The normalized spelling of "every path" is `.`; an empty input stays
         * empty and never selects anything.
         */
        fun normalize(value: String): String {
            require('\u0000' !in value) { "path must not contain NUL: $value" }
            require(!value.startsWith("/")) {
                "absolute paths are not allowed: $value"
            }
            require(!isWindowsAbsolute(value)) {
                "absolute paths are not allowed: $value"
            }

            val trailingSlash = value.endsWith("/")
            val components = ArrayList<String>()
            for (component in value.split('/')) {
                when (component) {
                    "", "." -> Unit
                    ".." -> {
                        require(components.isNotEmpty()) {
                            "path escapes the repository root: $value"
                        }
                        components.removeAt(components.lastIndex)
                    }
                    else -> components.add(component)
                }
            }
            val joined = components.joinToString("/")
            return when {
                joined.isNotEmpty() ->
                    if (trailingSlash) "$joined/" else joined
                value.isEmpty() -> ""
                else -> "."
            }
        }

        /**
         * Escapes [value] so [compile] treats every character literally.
         *
         * Callers use this for trusted path components that must not be
         * reinterpreted as wildcards, such as the invocation-directory prefix
         * of a command-line pathspec.
         */
        fun escapeLiteral(value: String): String {
            val result = StringBuilder(value.length)
            for (character in value) {
                when (character) {
                    '\\', '*', '?', '[', ']' -> {
                        result.append('\\')
                        result.append(character)
                    }
                    else -> result.append(character)
                }
            }
            return result.toString()
        }

        /** Compiles an already-normalized pathspec. */
        fun compile(value: String): Pathspec {
            if (value == ".") {
                return Pathspec(value, "", null, directoryOnly = false)
            }
            if (value.isEmpty()) {
                return Pathspec(value, "", null, directoryOnly = false)
            }
            val directoryOnly = value.endsWith("/")
            val body = if (directoryOnly) value.dropLast(1) else value
            if (body.isEmpty()) {
                return Pathspec(value, "", null, directoryOnly)
            }
            return compilePattern(value, body, directoryOnly)
        }

        /** Compiles a list once and returns whether any pathspec matches [path]. */
        fun matchesAny(path: String, specs: List<Pathspec>): Boolean =
            specs.isEmpty() || specs.any { it.matches(path) }

        private fun compilePattern(
            pattern: String,
            body: String,
            directoryOnly: Boolean
        ): Pathspec {
            val wildcard = WildMatch.compile(body, pathname = false)
            val literal = unescapeLiteral(body)
            return if (wildcard.hasWildcard) {
                Pathspec(pattern, literal, wildcard, directoryOnly)
            } else {
                Pathspec(pattern, literal, null, directoryOnly)
            }
        }

        /** Removes all backslash escapes for Git's exact literal fallback. */
        private fun unescapeLiteral(pattern: String): String {
            val result = StringBuilder(pattern.length)
            var index = 0
            while (index < pattern.length) {
                val character = pattern[index]
                if (character == '\\' && index + 1 < pattern.length) {
                    result.append(pattern[index + 1])
                    index += 2
                } else {
                    result.append(character)
                    index++
                }
            }
            return result.toString()
        }

        private fun isWindowsAbsolute(value: String): Boolean =
            value.length >= 2 && value[1] == ':' && value[0].isLetter()
    }
}
