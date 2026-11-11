package org.kgit.core.util

/**
 * Shell-style wildcard matching used by `branch --list` and `tag --list`.
 *
 * `*` matches any sequence (including `/`), `?` matches one character, and
 * `[...]` is a character class with `!`/`^` negation and ranges. A backslash
 * escapes the next character. Git's branch/tag list patterns are matched with
 * `wildmatch`; this is the subset needed for ordinary ref names.
 */
object WildMatch {
    /** Returns true when [value] matches [pattern]. */
    fun matches(pattern: String, value: String): Boolean {
        if (pattern.isEmpty()) return value.isEmpty()
        return try {
            Regex(toRegex(pattern)).matches(value)
        } catch (_: IllegalArgumentException) {
            pattern == value
        }
    }

    private fun toRegex(pattern: String): String {
        val result = StringBuilder("^")
        var index = 0
        while (index < pattern.length) {
            when (val character = pattern[index]) {
                '\\' -> {
                    if (index + 1 < pattern.length) {
                        appendLiteral(result, pattern[index + 1])
                        index += 2
                    } else {
                        appendLiteral(result, '\\')
                        index++
                    }
                }
                '*' -> {
                    result.append(".*")
                    index++
                }
                '?' -> {
                    result.append('.')
                    index++
                }
                '[' -> {
                    val end = closingBracket(pattern, index + 1)
                    if (end < 0) {
                        appendLiteral(result, '[')
                        index++
                    } else {
                        appendClass(result, pattern.substring(index + 1, end))
                        index = end + 1
                    }
                }
                else -> {
                    appendLiteral(result, character)
                    index++
                }
            }
        }
        result.append('$')
        return result.toString()
    }

    private fun closingBracket(pattern: String, start: Int): Int {
        var index = start
        if (index < pattern.length && (pattern[index] == '!' || pattern[index] == '^')) index++
        if (index < pattern.length && pattern[index] == ']') index++
        while (index < pattern.length) {
            if (pattern[index] == ']') return index
            if (pattern[index] == '\\' && index + 1 < pattern.length) index++
            index++
        }
        return -1
    }

    private fun appendClass(result: StringBuilder, body: String) {
        result.append('[')
        var index = 0
        if (body.isNotEmpty() && (body[0] == '!' || body[0] == '^')) {
            result.append('^')
            index = 1
        }
        var first = true
        while (index < body.length) {
            val character = body[index]
            if (character == '\\' && index + 1 < body.length) {
                appendClassLiteral(result, body[index + 1])
                index += 2
            } else {
                if (character == ']' && first) {
                    result.append('\\')
                } else if (character == '\\' || character == '^' || character == '[') {
                    result.append('\\')
                }
                result.append(character)
                index++
            }
            first = false
        }
        result.append(']')
    }

    private fun appendClassLiteral(result: StringBuilder, character: Char) {
        if (character in "\\]^[") result.append('\\')
        result.append(character)
    }

    private fun appendLiteral(result: StringBuilder, character: Char) {
        if (character in REGEX_SPECIAL) result.append('\\')
        result.append(character)
    }

    private val REGEX_SPECIAL = setOf(
        '\\', '.', '+', '*', '?', '(', ')', '[', ']', '{', '}', '^', '$', '|'
    )
}
