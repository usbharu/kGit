package org.kgit.core.worktree

/**
 * Git-style pathspec matching shared by `add`, `rm`, `ls-files` and working-tree
 * walking.
 *
 * Git pathspecs are not ordinary filesystem globs. The behaviour reproduced
 * here is, for a pathspec relative to the repository root:
 *
 * - a literal path matches itself and every path below it;
 * - a wildcard pathspec also matches the literal path spelled by the pattern
 *   after removing escapes, so `[ab]/file` selects `[ab]/file`, `a/file` and
 *   `b/file`, while `a\*b` selects only `a*b`;
 * - `*` matches any sequence of characters, including `/`;
 * - `?` matches exactly one character, excluding `/`;
 * - `[...]` is a character class, with `!`/`^` negation and ranges;
 * - `**` behaves like `*` (it matches across directory separators);
 * - `\` escapes the next metacharacter;
 * - when a wildcard pattern matches a directory prefix, the whole subtree is
 *   selected (`sub/dee*` selects `sub/deep/a.txt`).
 *
 * Callers must pass a repository-relative pathspec. [normalize] removes `.`
 * components and resolves `..` while refusing to escape the repository root.
 * It deliberately keeps backslash escapes intact, unlike filesystem path
 * normalization.
 */
class Pathspec private constructor(
    val pattern: String,
    private val literal: String,
    private val regex: Regex?
) {
    /** True when this pathspec contains an unescaped wildcard. */
    val hasWildcard: Boolean get() = regex != null

    /** True when this pathspec selects every path. */
    val matchesEverything: Boolean
        get() = pattern.isEmpty() || pattern == "."

    /**
     * The pathspec with backslash escapes removed. Wildcard characters remain
     * in the string because Git also selects the path whose name is literally
     * the pathspec text.
     */
    val literalPath: String get() = literal

    /** Returns true when [path] (repository-relative) is selected. */
    fun matches(path: String): Boolean {
        if (matchesEverything) return true
        if (path == literal || path.startsWith("$literal/")) return true
        val compiled = regex ?: return false
        if (compiled.matches(path)) return true
        // A match against a directory selects its whole subtree, so try every
        // ancestor prefix as well. `*` already crosses `/`, but patterns using
        // `?` or a character class need this for directory selection.
        var slash = path.indexOf('/')
        while (slash >= 0) {
            if (compiled.matches(path.substring(0, slash))) return true
            slash = path.indexOf('/', slash + 1)
        }
        return false
    }

    override fun toString(): String = "Pathspec($pattern)"

    companion object {
        /**
         * Normalizes a pathspec relative to the repository root.
         *
         * Empty components and `.` are dropped. `..` pops a component and is
         * rejected when it would leave the repository. Backslash escapes are
         * preserved because they are pathspec syntax, not separators; a leading
         * `\` therefore escapes the first character rather than denoting an
         * absolute path. `/`-prefixed and Windows drive paths are rejected.
         */
        fun normalize(value: String): String {
            require('\u0000' !in value) { "path must not contain NUL: $value" }
            require(!value.startsWith("/")) {
                "absolute paths are not allowed: $value"
            }
            require(!isWindowsAbsolute(value)) {
                "absolute paths are not allowed: $value"
            }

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
            return components.joinToString("/")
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
            if (value.isEmpty() || value == ".") {
                return Pathspec(value, "", null)
            }
            return compilePattern(value)
        }

        /** Compiles a list once and returns whether any pathspec matches [path]. */
        fun matchesAny(path: String, specs: List<Pathspec>): Boolean =
            specs.isEmpty() || specs.any { it.matches(path) }

        private fun compilePattern(pattern: String): Pathspec {
            val regexText = StringBuilder("^")
            var magic = false
            var index = 0
            while (index < pattern.length) {
                when (val character = pattern[index]) {
                    '\\' -> {
                        if (index + 1 < pattern.length) {
                            appendRegexLiteral(regexText, pattern[index + 1])
                            index += 2
                        } else {
                            appendRegexLiteral(regexText, '\\')
                            index++
                        }
                    }
                    '*' -> {
                        magic = true
                        regexText.append(".*")
                        index++
                        while (index < pattern.length && pattern[index] == '*') index++
                    }
                    '?' -> {
                        magic = true
                        regexText.append('.')
                        index++
                    }
                    '[' -> {
                        val translated = translateCharacterClass(pattern, index)
                        if (translated == null) {
                            appendRegexLiteral(regexText, '[')
                            index++
                        } else {
                            magic = true
                            regexText.append(translated.first)
                            index = translated.second
                        }
                    }
                    else -> {
                        appendRegexLiteral(regexText, character)
                        index++
                    }
                }
            }
            regexText.append('$')
            val literal = unescapeLiteral(pattern)
            if (!magic) {
                return Pathspec(pattern, literal, null)
            }
            return try {
                Pathspec(pattern, literal, Regex(regexText.toString()))
            } catch (_: IllegalArgumentException) {
                // Git treats an unusable class as literal text. Falling back to
                // a non-matching empty regex would silently hide files, so keep
                // the whole pathspec literal in that case.
                Pathspec(pattern, literal, null)
            }
        }

        /** Removes backslash escapes without interpreting wildcard characters. */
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

        private fun translateCharacterClass(pattern: String, start: Int): Pair<String, Int>? {
            var index = start + 1
            if (index >= pattern.length) return null
            val result = StringBuilder("[")
            if (pattern[index] == '!' || pattern[index] == '^') {
                result.append('^')
                index++
            }

            var first = true
            var closed = false
            while (index < pattern.length) {
                val character = pattern[index]
                if (character == ']' && !first) {
                    result.append(']')
                    index++
                    closed = true
                    break
                }
                if (character == '\\' && index + 1 < pattern.length) {
                    appendCharacterClassChar(result, pattern[index + 1])
                    index += 2
                    first = false
                    continue
                }
                result.append(character)
                index++
                first = false
            }
            if (!closed) return null
            return result.toString() to index
        }

        private fun appendCharacterClassChar(result: StringBuilder, character: Char) {
            when (character) {
                '\\', ']', '[', '^' -> {
                    result.append('\\')
                    result.append(character)
                }
                else -> result.append(character)
            }
        }

        private fun appendRegexLiteral(result: StringBuilder, character: Char) {
            if (character in REGEX_SPECIAL) result.append('\\')
            result.append(character)
        }

        private fun isWindowsAbsolute(value: String): Boolean =
            value.length >= 2 && value[1] == ':' && value[0].isLetter()

        private val REGEX_SPECIAL = setOf(
            '\\', '.', '+', '*', '?', '(', ')', '[', ']', '{', '}', '^', '$', '|'
        )
    }
}
