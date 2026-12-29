package org.kgit.core.util

/**
 * Git-compatible wildcard matching used by `branch --list`, `tag --list` and
 * `.gitignore` handling.
 *
 * Patterns are matched against UTF-8 bytes, exactly like Git's `wildmatch`:
 * `?` consumes one byte rather than one Unicode code point, `*` consumes a
 * byte sequence, and character classes contain bytes. This matters for
 * non-ASCII ref names such as `fé`, which is two bytes and therefore does not
 * match `f?`.
 *
 * Supported syntax:
 *
 * - `*` and `?`; a backslash escapes the next byte;
 * - `[...]` classes with `!`/`^` negation, ranges and a literal `]` in first
 *   position; `&&` has no special meaning and is three ordinary members;
 * - all POSIX classes: `[:alnum:]`, `[:alpha:]`, `[:blank:]`, `[:cntrl:]`,
 *   `[:digit:]`, `[:graph:]`, `[:lower:]`, `[:print:]`, `[:punct:]`,
 *   `[:space:]`, `[:upper:]` and `[:xdigit:]`.
 *
 * When [pathname] is true the matcher uses Git's `WM_PATHNAME` rules: the
 * wildcards never match `/`, and a component-aligned `**` matches zero or more
 * directories (two stars between slashes also match no directory) or, at the
 * end, everything below. When it is false (the default, used for ref-name
 * patterns) every `*` crosses `/`.
 *
 * Matching is a dynamic program over pattern tokens and text bytes, so the
 * worst case is O(pattern.length × value.length) with no catastrophic
 * backtracking.
 */
object WildMatch {
    /** Returns true when [value] matches [pattern] without path-separator rules. */
    fun matches(pattern: String, value: String): Boolean =
        matches(pattern, value, pathname = false, ignoreCase = false)

    /**
     * Returns true when [value] matches [pattern].
     *
     * @param pathname apply `.gitignore` path-separator rules.
     */
    fun matches(pattern: String, value: String, pathname: Boolean): Boolean =
        matches(pattern, value, pathname, ignoreCase = false)

    /**
     * Returns true when [value] matches [pattern].
     *
     * @param pathname apply `.gitignore` path-separator rules.
     * @param ignoreCase fold ASCII case like Git's `WM_CASEFOLD`.
     */
    fun matches(
        pattern: String,
        value: String,
        pathname: Boolean,
        ignoreCase: Boolean
    ): Boolean = compile(pattern, pathname, ignoreCase).matches(value)

    /** Parses [pattern] once for callers that match many values. */
    internal fun compile(
        pattern: String,
        pathname: Boolean = false,
        ignoreCase: Boolean = false
    ): CompiledPattern = CompiledPattern.compile(pattern, pathname, ignoreCase)
}

/** A parsed pattern that can be matched repeatedly without reparsing. */
internal class CompiledPattern private constructor(
    private val tokens: List<WildToken>,
    private val pathname: Boolean,
    private val ignoreCase: Boolean
) {
    /** True when the pattern contains anything other than literal bytes. */
    val hasWildcard: Boolean = tokens.any { it !is WildToken.Literal }

    fun matches(value: String): Boolean {
        val text = value.utf8Bytes()
        var current = BooleanArray(text.size + 1)
        var next = BooleanArray(text.size + 1)
        current[0] = true

        for (token in tokens) {
            next.fill(false)
            when (token) {
                is WildToken.Literal -> {
                    val expected = normalize(token.byte)
                    for (index in text.indices) {
                        if (current[index] && normalize(text[index]) == expected) {
                            next[index + 1] = true
                        }
                    }
                }
                WildToken.AnyByte -> {
                    for (index in text.indices) {
                        if (current[index] && (!pathname || text[index] != SLASH)) {
                            next[index + 1] = true
                        }
                    }
                }
                WildToken.Star -> {
                    for (index in 0..text.size) {
                        if (current[index]) next[index] = true
                        if (index > 0 && next[index - 1] &&
                            (!pathname || text[index - 1] != SLASH)
                        ) {
                            next[index] = true
                        }
                    }
                }
                WildToken.AnySequence -> {
                    for (index in 0..text.size) {
                        if (current[index]) next[index] = true
                        if (index > 0 && next[index - 1]) next[index] = true
                    }
                }
                WildToken.Directories -> {
                    // Matches zero or more complete components: (?:[^/]+/)*.
                    var inComponent = false
                    for (index in 0..text.size) {
                        if (current[index]) next[index] = true
                        if (index == text.size) break
                        if (text[index] == SLASH) {
                            if (inComponent) next[index + 1] = true
                            inComponent = false
                        } else if (next[index]) {
                            inComponent = true
                        }
                    }
                }
                WildToken.Never -> Unit
                is WildToken.CharacterClass -> {
                    for (index in text.indices) {
                        if (current[index] && classMatches(token, text[index])) {
                            next[index + 1] = true
                        }
                    }
                }
            }
            val swap = current
            current = next
            next = swap
        }
        return current[text.size]
    }

    private fun classMatches(token: WildToken.CharacterClass, byte: Int): Boolean {
        // WM_PATHNAME never lets a class match the separator, not even a
        // negated class that would otherwise contain it.
        if (pathname && byte == SLASH) return false
        val folded = normalize(byte)
        var contained = token.singles[folded] ||
            token.ranges.any { folded in it } ||
            token.posix.any { posixClassMatches(it, folded) }
        if (!contained && ignoreCase) {
            val upper = asciiUpper(byte)
            contained = token.singles[upper] || token.ranges.any { upper in it }
        }
        return contained != token.negated
    }

    private fun posixClassMatches(posix: PosixClass, folded: Int): Boolean {
        // Git's wildmatch folds the text byte before checking POSIX classes.
        // With WM_CASEFOLD, both [:lower:] and [:upper:] accept either case,
        // and a negated [![:upper:]] excludes both cases too.
        if (ignoreCase && (posix == PosixClass.LOWER || posix == PosixClass.UPPER)) {
            return PosixClass.ALPHA.matches(folded)
        }
        return posix.matches(folded)
    }

    private fun normalize(byte: Int): Int = if (ignoreCase) asciiLower(byte) else byte

    companion object {
        internal fun compile(
            pattern: String,
            pathname: Boolean,
            ignoreCase: Boolean
        ): CompiledPattern {
            val tokens = Parser(pattern.utf8Bytes(), pathname).parse()
            return CompiledPattern(tokens, pathname, ignoreCase)
        }
    }
}

internal sealed interface WildToken {
    class Literal(val byte: Int) : WildToken
    object AnyByte : WildToken
    object Star : WildToken
    object AnySequence : WildToken
    object Directories : WildToken
    object Never : WildToken
    class CharacterClass(
        val negated: Boolean,
        val singles: BooleanArray,
        val ranges: List<IntRange>,
        val posix: List<PosixClass>
    ) : WildToken
}

internal enum class PosixClass {
    ALNUM,
    ALPHA,
    BLANK,
    CNTRL,
    DIGIT,
    GRAPH,
    LOWER,
    PRINT,
    PUNCT,
    SPACE,
    UPPER,
    XDIGIT;

    fun matches(byte: Int): Boolean = when (this) {
        ALNUM -> isAlpha(byte) || isDigit(byte)
        ALPHA -> isAlpha(byte)
        BLANK -> byte == SPACE_BYTE || byte == TAB
        CNTRL -> byte < 0x20 || byte == 0x7f
        DIGIT -> isDigit(byte)
        GRAPH -> byte in 0x21..0x7e
        LOWER -> byte in 'a'.code..'z'.code
        PRINT -> byte in 0x20..0x7e
        PUNCT -> byte in 0x21..0x7e && !isAlpha(byte) && !isDigit(byte)
        SPACE -> byte == SPACE_BYTE || byte in 0x09..0x0d
        UPPER -> byte in 'A'.code..'Z'.code
        XDIGIT -> isDigit(byte) ||
            byte in 'a'.code..'f'.code ||
            byte in 'A'.code..'F'.code
    }

    companion object {
        fun fromName(name: String): PosixClass? = when (name) {
            "alnum" -> ALNUM
            "alpha" -> ALPHA
            "blank" -> BLANK
            "cntrl" -> CNTRL
            "digit" -> DIGIT
            "graph" -> GRAPH
            "lower" -> LOWER
            "print" -> PRINT
            "punct" -> PUNCT
            "space" -> SPACE
            "upper" -> UPPER
            "xdigit" -> XDIGIT
            else -> null
        }

        private fun isAlpha(byte: Int): Boolean =
            byte in 'a'.code..'z'.code || byte in 'A'.code..'Z'.code

        private fun isDigit(byte: Int): Boolean = byte in '0'.code..'9'.code
    }
}

private class Parser(
    private val pattern: IntArray,
    private val pathname: Boolean
) {
    private var index = 0

    /** Index of the next `]` at or after each position, or -1. */
    private val nextRightBracket: IntArray = IntArray(pattern.size + 1) { position ->
        if (position == pattern.size) {
            -1
        } else if (pattern[position] == RIGHT_BRACKET) {
            position
        } else {
            -1
        }
    }.also { next ->
        for (position in pattern.size - 2 downTo 0) {
            if (next[position] < 0) next[position] = next[position + 1]
        }
    }

    fun parse(): List<WildToken> {
        val tokens = ArrayList<WildToken>()
        while (index < pattern.size) {
            when (val byte = pattern[index]) {
                BACKSLASH -> {
                    if (index + 1 < pattern.size) {
                        tokens.add(WildToken.Literal(pattern[index + 1]))
                        index += 2
                    } else {
                        tokens.add(WildToken.Literal(BACKSLASH))
                        index++
                    }
                }
                STAR -> {
                    index = parseStars(tokens)
                }
                QUESTION -> {
                    tokens.add(WildToken.AnyByte)
                    index++
                }
                LEFT_BRACKET -> {
                    val parsed = parseClass(index)
                    if (parsed == null) {
                        tokens.add(WildToken.Literal(LEFT_BRACKET))
                        index++
                    } else {
                        tokens.add(parsed.token)
                        index = parsed.next
                    }
                }
                else -> {
                    tokens.add(WildToken.Literal(byte))
                    index++
                }
            }
        }
        return tokens
    }

    private fun parseStars(tokens: MutableList<WildToken>): Int {
        val start = index
        var end = start + 1 // mutflow:ignore decrementing end makes parseStars return a negative index and stall the parser
        while (end < pattern.size && pattern[end] == STAR) end++
        if (pathname && end - start >= 2) {
            val componentStart = start == 0 || pattern[start - 1] == SLASH
            val atEnd = end == pattern.size
            val followedBySlash = !atEnd && pattern[end] == SLASH
            val followedByEscapedSlash = !atEnd &&
                end + 1 < pattern.size &&
                pattern[end] == BACKSLASH &&
                pattern[end + 1] == SLASH
            if (componentStart && (atEnd || followedBySlash || followedByEscapedSlash)) {
                if (atEnd) {
                    tokens.add(WildToken.AnySequence)
                    return end
                }
                if (followedBySlash) {
                    // Consume the slash as part of "**/": it matches zero or
                    // more complete directories, so "a/**/b" matches "a/b".
                    tokens.add(WildToken.Directories)
                    return end + 1
                }
                // "**\/" crosses directories, and the escaped slash is then
                // matched as the ordinary literal slash it denotes.
                tokens.add(WildToken.AnySequence)
                return end
            }
        }
        tokens.add(WildToken.Star)
        return end
    }

    private fun parseClass(start: Int): ParsedClass? {
        var cursor = start + 1
        if (cursor >= pattern.size) return null

        var negated = false
        if (pattern[cursor] == BANG || pattern[cursor] == CARET) {
            negated = true
            cursor++
        }

        val singles = BooleanArray(256)
        val ranges = ArrayList<IntRange>()
        val posix = ArrayList<PosixClass>()
        var invalid = false
        var previous = -1
        var first = true

        while (true) {
            if (cursor >= pattern.size) return null
            val byte = pattern[cursor]
            if (byte == RIGHT_BRACKET && !first) {
                val token = if (invalid) {
                    WildToken.Never
                } else {
                    WildToken.CharacterClass(negated, singles, ranges, posix)
                }
                return ParsedClass(token, cursor + 1)
            }
            if (byte == BACKSLASH) {
                if (cursor + 1 >= pattern.size) return null
                val literal = pattern[cursor + 1]
                singles[literal] = true
                previous = literal
                cursor += 2
                first = false
                continue
            }
            if (byte == LEFT_BRACKET &&
                cursor + 1 < pattern.size &&
                pattern[cursor + 1] == COLON
            ) {
                val close = findPosixClassEnd(cursor + 2)
                if (close < 0) {
                    // No ":]": Git treats the '[' as an ordinary member and
                    // keeps scanning from the following ':'.
                    singles[LEFT_BRACKET] = true
                    previous = LEFT_BRACKET
                    cursor++
                    first = false
                    continue
                }
                val name = buildString {
                    for (position in cursor + 2 until close) {
                        append(pattern[position].toChar())
                    }
                }
                val parsed = PosixClass.fromName(name)
                if (parsed == null) {
                    // Git aborts the whole match for an unknown class name.
                    invalid = true
                } else {
                    posix.add(parsed)
                }
                previous = -1
                cursor = close + 2
                first = false
                continue
            }
            if (byte == DASH &&
                previous >= 0 &&
                cursor + 1 < pattern.size &&
                pattern[cursor + 1] != RIGHT_BRACKET
            ) {
                var end = pattern[cursor + 1]
                var afterEnd = cursor + 2
                if (end == BACKSLASH) {
                    if (afterEnd >= pattern.size) return null
                    end = pattern[afterEnd]
                    afterEnd++
                }
                ranges.add(previous..end)
                previous = -1
                cursor = afterEnd
                first = false
                continue
            }
            singles[byte] = true
            previous = byte
            cursor++
            first = false
        }
    }

    /**
     * Finds the `:]` that ends a POSIX class. Like Git, scan only to the first
     * `]`: if that bracket is not preceded by `:`, the `[` is an ordinary
     * class member rather than part of a POSIX class.
     */
    private fun findPosixClassEnd(from: Int): Int {
        if (from >= pattern.size) return -1
        val cursor = nextRightBracket[from]
        if (cursor < 0) return -1
        if (cursor == from || pattern[cursor - 1] != COLON) return -1
        return cursor - 1
    }

    private class ParsedClass(val token: WildToken, val next: Int)

    private companion object {
        const val BACKSLASH = '\\'.code
        const val STAR = '*'.code
        const val QUESTION = '?'.code
        const val LEFT_BRACKET = '['.code
        const val RIGHT_BRACKET = ']'.code
        const val BANG = '!'.code
        const val CARET = '^'.code
        const val COLON = ':'.code
        const val DASH = '-'.code
        const val SLASH = '/'.code
    }
}

private const val SLASH = '/'.code
private const val SPACE_BYTE = ' '.code
private const val TAB = '\t'.code

private fun String.utf8Bytes(): IntArray {
    val bytes = encodeToByteArray()
    return IntArray(bytes.size) { bytes[it].toInt() and 0xff }
}

private fun asciiLower(byte: Int): Int =
    if (byte in 'A'.code..'Z'.code) byte + ('a'.code - 'A'.code) else byte

private fun asciiUpper(byte: Int): Int =
    if (byte in 'a'.code..'z'.code) byte - ('a'.code - 'A'.code) else byte
