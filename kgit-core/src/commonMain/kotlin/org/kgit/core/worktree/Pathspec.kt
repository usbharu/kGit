package org.kgit.core.worktree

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
 * - `*` matches any sequence of characters, including `/`;
 * - `?` matches exactly one character (Git's pathspec `?` also crosses `/`);
 * - `[...]` is a character class, with `!`/`^` negation and ranges;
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
    private val regex: Regex?,
    /** True when the pathspec ended in `/` and selects directory contents only. */
    val directoryOnly: Boolean
) {
    /**
     * The pattern used for literal matching. For directory-only pathspecs this
     * is [pattern] without the trailing `/`; the slash is added back when
     * testing descendants.
     */
    private val matchText: String =
        if (directoryOnly && pattern.endsWith("/")) pattern.dropLast(1) else pattern

    /** True when this pathspec contains an unescaped wildcard. */
    val hasWildcard: Boolean get() = regex != null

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
            // Directory-only pathspecs never select a file named exactly like
            // the pattern; they select descendants of a matching directory.
            if (matchesDirectory(path, matchText)) return true
            if (literal.isNotEmpty() && matchesDirectory(path, literal)) return true
            val compiled = regex ?: return false
            var slash = path.indexOf('/')
            while (slash >= 0) {
                if (compiled.matches(path.substring(0, slash))) return true
                slash = path.indexOf('/', slash + 1)
            }
            return false
        }

        // Git selects both the path whose name is the raw pattern text and the
        // one spelled by the unescaped literal: `back\slash.txt` names a POSIX
        // file containing a backslash, while `back\\slash.txt` names it too.
        if (matchesLiteralOrSubtree(path, matchText)) return true
        if (literal.isNotEmpty() && matchesLiteralOrSubtree(path, literal)) return true
        return regex?.matches(path) ?: false
    }

    private fun matchesLiteralOrSubtree(path: String, text: String): Boolean {
        if (text.isEmpty()) return false
        return path == text || path.startsWith("$text/")
    }

    private fun matchesDirectory(path: String, text: String): Boolean {
        if (text.isEmpty()) return false
        val prefix = if (text.endsWith("/")) text else "$text/"
        return path.startsWith(prefix)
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
            val regexText = StringBuilder("^")
            var magic = false
            var index = 0
            while (index < body.length) {
                when (val character = body[index]) {
                    '\\' -> {
                        if (index + 1 < body.length) {
                            appendRegexLiteral(regexText, body[index + 1])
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
                        while (index < body.length && body[index] == '*') index++
                    }
                    '?' -> {
                        magic = true
                        regexText.append('.')
                        index++
                    }
                    '[' -> {
                        val translated = translateCharacterClass(body, index)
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
            val literal = unescapeLiteral(body)
            if (!magic) {
                return Pathspec(pattern, literal, null, directoryOnly)
            }
            return try {
                Pathspec(pattern, literal, Regex(regexText.toString()), directoryOnly)
            } catch (_: IllegalArgumentException) {
                // Git treats an unusable class as literal text. Falling back to
                // a non-matching empty regex would silently hide files, so keep
                // the whole pathspec literal in that case.
                Pathspec(pattern, literal, null, directoryOnly)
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
