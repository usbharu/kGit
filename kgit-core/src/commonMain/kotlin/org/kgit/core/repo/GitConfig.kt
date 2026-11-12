package org.kgit.core.repo

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore

/**
 * A small model of Git's textual configuration format.
 *
 * Section names and keys are matched case-insensitively. Subsections are matched
 * exactly, as Git does for quoted subsection names. Entries are kept in insertion
 * order and duplicate keys are preserved on load so that unknown or repeated
 * settings survive a parse/render round trip.
 *
 * @property fallbacks lower-priority configurations consulted when this one has
 * no value for a key. They are read-only: [setString], [remove], [render] and
 * [save] only operate on this configuration's own entries. This models Git's
 * system/global/repository layering without copying global values into the
 * repository file.
 */
class GitConfig(private var fallbacks: List<GitConfig> = emptyList()) {
    private class Section(val name: String, val subsection: String?) {
        val entries = mutableListOf<Entry>()

        fun matches(section: String, subsection: String?): Boolean =
            name.equals(section, ignoreCase = true) && this.subsection == subsection
    }

    private class Entry(val key: String, var value: String)

    private val sections = mutableListOf<Section>()

    /**
     * Host context used to resolve Git defaults that are not on-disk settings,
     * such as `$XDG_CONFIG_HOME/git/ignore` when `core.excludesFile` is unset.
     * It is never rendered by [render] or written by [save].
     */
    var xdgConfigHome: String? = null

    /** Original bytes from [load], preserved when saving an unmodified config. */
    private var sourceBytes: ByteArray? = null

    /** True once a value has been changed and [render] no longer matches [sourceBytes]. */
    private var modified = false

    /**
     * Returns the last value of `section.subsection.key`, or `null` when the key
     * is absent. `subsection` is `null` for sections without a subsection.
     *
     * Git treats repeated sections as one logical section in file order, so all
     * matching sections are searched and the last matching entry wins.
     */
    fun getString(section: String, subsection: String? = null, key: String): String? {
        var result: String? = null
        for (candidate in sections) {
            if (!candidate.matches(section, subsection)) continue
            for (entry in candidate.entries) {
                if (entry.key.equals(key, ignoreCase = true)) result = entry.value
            }
        }
        if (result != null) return result
        // Later files have higher priority, so consult fallbacks in reverse.
        for (fallback in fallbacks.asReversed()) {
            fallback.getString(section, subsection, key)?.let { return it }
        }
        return null
    }

    /**
     * Attaches lower-priority [configs] used when this configuration has no value
     * for a key. The returned object is this same instance, so later mutations
     * still affect only the local entries rendered by [render] and [save].
     */
    fun withFallbacks(configs: List<GitConfig>): GitConfig {
        if (configs.isNotEmpty()) fallbacks = configs
        return this
    }

    /**
     * Returns a copy in which every `include.path` and `includeIf.<condition>.path`
     * directive is replaced by the configuration returned by [resolver] at the
     * directive's position. A `null` result removes only the include's content;
     * the directive itself is retained.
     *
     * The resolver is responsible for path resolution, condition matching and
     * cycle/depth limits; this method only preserves Git's file-order precedence.
     */
    fun expandIncludes(
        resolver: (section: String, subsection: String?, value: String) -> GitConfig?
    ): GitConfig {
        val result = GitConfig()
        for (section in sections) {
            val target = Section(section.name, section.subsection)
            result.sections.add(target)
            for (entry in section.entries) {
                target.entries.add(Entry(entry.key, entry.value))
                if (!isIncludeSection(section) || !entry.key.equals(PATH_KEY, ignoreCase = true)) {
                    continue
                }
                val included = resolver(section.name, section.subsection, entry.value) ?: continue
                result.sections.addAll(included.sections)
            }
        }
        result.sourceBytes = sourceBytes
        result.modified = modified
        return result
    }

    /**
     * Returns a configuration containing only the content pulled in by this
     * configuration's include directives, in file order. This is used to model a
     * repository's includes as a layer below its own values without exposing the
     * included entries as local data that could be written back into `config`.
     */
    fun includesOnly(
        resolver: (section: String, subsection: String?, value: String) -> GitConfig?
    ): GitConfig {
        val result = GitConfig()
        for (section in sections) {
            if (!isIncludeSection(section)) continue
            for (entry in section.entries) {
                if (!entry.key.equals(PATH_KEY, ignoreCase = true)) continue
                val included = resolver(section.name, section.subsection, entry.value) ?: continue
                result.sections.addAll(included.sections)
            }
        }
        return result
    }

    private fun isIncludeSection(section: Section): Boolean =
        section.name.equals("include", ignoreCase = true) ||
            section.name.equals("includeif", ignoreCase = true)

    /**
     * Returns a boolean value. Git's `true/yes/on/1` and `false/no/off/0` spellings
     * are accepted, case-insensitively, as are integers (zero is false and any
     * other integer is true). An empty value means false.
     *
     * @throws IllegalArgumentException when a value is present but not a boolean.
     */
    fun getBoolean(section: String, subsection: String? = null, key: String): Boolean? {
        val raw = getString(section, subsection, key) ?: return null
        val text = raw.trim().lowercase()
        return when (text) {
            "", "false", "no", "off", "0" -> false
            "true", "yes", "on", "1" -> true
            else -> {
                val number = try {
                    parseIntegerValue(raw)
                } catch (_: IllegalArgumentException) {
                    throw invalidBoolean(section, subsection, key, raw)
                }
                number != 0L
            }
        }
    }

    /**
     * Returns an integer value. Git's `k`, `m` and `g` suffixes, `0x` hexadecimal
     * values and leading-zero octal values are accepted.
     *
     * @throws IllegalArgumentException when a value is present but not an integer.
     */
    fun getInt(section: String, subsection: String? = null, key: String): Int? {
        val raw = getString(section, subsection, key) ?: return null
        val value = try {
            parseIntegerValue(raw)
        } catch (exception: IllegalArgumentException) {
            throw invalidInteger(section, subsection, key, raw, exception)
        }
        if (value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw invalidInteger(section, subsection, key, raw)
        }
        return value.toInt()
    }

    /**
     * Returns a long integer value. The same Git suffixes and numeric bases as
     * [getInt] are accepted.
     *
     * @throws IllegalArgumentException when a value is present but not an integer.
     */
    fun getLong(section: String, subsection: String? = null, key: String): Long? {
        val raw = getString(section, subsection, key) ?: return null
        return try {
            parseIntegerValue(raw)
        } catch (exception: IllegalArgumentException) {
            throw invalidInteger(section, subsection, key, raw, exception)
        }
    }

    private fun parseIntegerValue(raw: String): Long {
        val text = raw.trim()
        if (text.isEmpty()) throw IllegalArgumentException("empty integer value")
        var index = 0
        val negative = when (text[0]) {
            '-' -> {
                index = 1
                true
            }
            '+' -> {
                index = 1
                false
            }
            else -> false
        }
        var end = text.length
        var multiplier = 1L
        if (end > index) {
            when (text[end - 1].lowercaseChar()) {
                'k' -> {
                    multiplier = 1024L
                    end--
                }
                'm' -> {
                    multiplier = 1024L * 1024L
                    end--
                }
                'g' -> {
                    multiplier = 1024L * 1024L * 1024L
                    end--
                }
            }
        }
        if (end <= index) throw IllegalArgumentException("missing digits")
        val body = text.substring(index, end)
        val radix: Int
        val digits: String
        when {
            body.length >= 2 && body[0] == '0' && body[1].lowercaseChar() == 'x' -> {
                radix = 16
                digits = body.substring(2)
            }
            body.length > 1 && body[0] == '0' -> {
                radix = 8
                digits = body.substring(1)
            }
            else -> {
                radix = 10
                digits = body
            }
        }
        if (digits.isEmpty() || digits.any { digitValue(it) !in 0 until radix }) {
            throw IllegalArgumentException("invalid digits")
        }
        val signed = if (negative) "-$digits" else digits
        val value = signed.toLongOrNull(radix)
            ?: throw IllegalArgumentException("integer out of range")
        if (value > Long.MAX_VALUE / multiplier ||
            value < Long.MIN_VALUE / multiplier
        ) {
            throw IllegalArgumentException("integer out of range")
        }
        return value * multiplier
    }

    private fun digitValue(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in 'a'..'f' -> character - 'a' + 10
        in 'A'..'F' -> character - 'A' + 10
        else -> -1
    }

    private fun invalidBoolean(
        section: String,
        subsection: String?,
        key: String,
        raw: String
    ): IllegalArgumentException = IllegalArgumentException(
        "invalid boolean value '$raw' for $section" +
            (subsection?.let { ".$it" } ?: "") + ".$key"
    )

    private fun invalidInteger(
        section: String,
        subsection: String?,
        key: String,
        raw: String,
        cause: Throwable? = null
    ): IllegalArgumentException = IllegalArgumentException(
        "invalid integer value '$raw' for $section" +
            (subsection?.let { ".$it" } ?: "") + ".$key",
        cause
    )

    /**
     * Sets `section.subsection.key` to [value].
     *
     * The last matching section is selected (creating one when absent) and its
     * last matching entry is updated in place. Earlier duplicates are left alone;
     * because they come first in file order they do not affect lookups.
     */
    fun setString(section: String, subsection: String? = null, key: String, value: String) {
        val target = sections.lastOrNull { it.matches(section, subsection) }
            ?: Section(section, subsection).also { sections.add(it) }
        val index = target.entries.indexOfLast { it.key.equals(key, ignoreCase = true) }
        if (index >= 0) {
            target.entries[index].value = value
        } else {
            target.entries.add(Entry(key, value))
        }
        modified = true
    }

    /**
     * Removes every value of `section.subsection.key` from every matching section.
     * Sections left without entries are dropped. Returns true if any entry existed.
     */
    fun remove(section: String, subsection: String? = null, key: String): Boolean {
        var removed = false
        val iterator = sections.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next()
            if (!candidate.matches(section, subsection)) continue
            removed = candidate.entries.removeAll { it.key.equals(key, ignoreCase = true) } || removed
            if (candidate.entries.isEmpty()) iterator.remove()
        }
        if (removed) modified = true
        return removed
    }

    /**
     * Writes this configuration to [store] at [path].
     *
     * A configuration loaded with [load] and not modified is written back with
     * its original bytes, so a BOM or non-UTF-8 value is not damaged by loading
     * and saving it. Modified configurations are rendered as UTF-8.
     */
    fun save(store: FileStore, path: String) {
        val bytes = if (!modified) sourceBytes else null
        store.write(path, bytes ?: render().encodeToByteArray())
    }

    /** Renders the configuration in Git's standard textual form. */
    fun render(): String = buildString {
        for (section in sections) {
            append('[')
            append(section.name)
            if (section.subsection != null) {
                append(" \"")
                append(escapeSubsection(section.subsection))
                append('"')
            }
            append(']')
            append('\n')
            for (entry in section.entries) {
                append('\t')
                append(entry.key)
                append(" = ")
                append(renderValue(entry.value))
                append('\n')
            }
        }
    }

    override fun toString(): String = render()

    private fun escapeSubsection(value: String): String = buildString {
        for (character in value) {
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                else -> append(character)
            }
        }
    }

    private fun renderValue(value: String): String {
        if (!needsQuoting(value)) return value
        return buildString {
            append('"')
            for (character in value) {
                when (character) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\t' -> append("\\t")
                    '\b' -> append("\\b")
                    else -> append(character)
                }
            }
            append('"')
        }
    }

    private fun needsQuoting(value: String): Boolean {
        if (value.isEmpty()) return false
        if (value.first().isWhitespace() || value.last().isWhitespace()) return true
        for (character in value) {
            when (character) {
                '"', '\\', '\n', '\t', '\b', '#', ';' -> return true
            }
            if (character.code < 0x20 || character.code == 0x7F) return true
        }
        return false
    }

    companion object {
        private const val PATH_KEY = "path"

        /**
         * Parses Git configuration text.
         *
         * @throws IllegalArgumentException if the text is syntactically invalid.
         */
        fun parse(text: String): GitConfig {
            val config = GitConfig()
            var current: Section? = null
            val normalized = if (text.startsWith('\uFEFF')) text.substring(1) else text
            val lines = normalized.split('\n')
            var index = 0
            while (index < lines.size) {
                val lineNumber = index + 1
                var line = lines[index].trimEnd('\r')
                index++

                // Join continuation lines. A trailing odd number of backslashes
                // means the logical line continues on the next physical line;
                // backslashes inside a comment do not continue anything. The
                // next line's leading whitespace is part of the value, as in Git.
                while (hasContinuation(line)) {
                    line = line.dropLast(1)
                    if (index >= lines.size) {
                        throw IllegalArgumentException("line $lineNumber: dangling line continuation")
                    }
                    line += lines[index].trimEnd('\r')
                    index++
                }

                val trimmed = line.trimStart()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    continue
                }
                if (trimmed.startsWith("[")) {
                    current = parseSectionHeader(trimmed, lineNumber)
                    config.sections.add(current)
                    continue
                }

                val section = current
                    ?: throw IllegalArgumentException("line $lineNumber: key outside a section")
                val (key, value) = parseKeyValue(trimmed, lineNumber)
                section.entries.add(Entry(key, value))
            }
            return config
        }

        /** Writes [config] to [store] at [path]. */
        fun save(config: GitConfig, store: FileStore, path: String) {
            config.save(store, path)
        }

        /** Loads configuration from [store] at [path]. */
        fun load(store: FileStore, path: String, missingOk: Boolean = true): GitConfig {
            if (!store.exists(path)) {
                if (missingOk) return GitConfig()
                throw NoSuchFileException(path)
            }
            val bytes = store.read(path)
            val start = if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                3
            } else {
                0
            }
            // Git accepts arbitrary bytes in values; decode leniently instead of
            // rejecting the whole configuration. Bytes that are not valid UTF-8
            // become U+FFFD for in-memory lookups.
            val text = bytes.decodeToString(start, bytes.size)
            return parse(text).also {
                it.sourceBytes = bytes
                it.modified = false
            }
        }

        private fun parseSectionHeader(line: String, lineNumber: Int): Section {
            var closing = -1
            var inQuotes = false
            var index = 1
            while (index < line.length) {
                val character = line[index]
                if (inQuotes) {
                    if (character == '\\') {
                        index += 2
                        continue
                    }
                    if (character == '"') inQuotes = false
                } else {
                    if (character == '"') {
                        inQuotes = true
                    } else if (character == ']') {
                        closing = index
                        break
                    }
                }
                index++
            }
            if (closing < 0) throw IllegalArgumentException("line $lineNumber: unterminated section header")

            val remainder = line.substring(closing + 1).trimStart()
            if (remainder.isNotEmpty() && !remainder.startsWith("#") && !remainder.startsWith(";")) {
                throw IllegalArgumentException("line $lineNumber: unexpected text after section header")
            }

            val content = line.substring(1, closing).trim()
            if (content.isEmpty()) throw IllegalArgumentException("line $lineNumber: empty section name")

            val firstWhitespace = content.indexOfFirst { it.isWhitespace() }
            if (firstWhitespace < 0) {
                val dot = content.indexOf('.')
                return if (dot >= 0) {
                    val name = content.substring(0, dot)
                    val subsection = content.substring(dot + 1).lowercase()
                    validateSectionName(name, lineNumber)
                    validateSubsection(subsection, lineNumber)
                    Section(name, subsection)
                } else {
                    validateSectionName(content, lineNumber)
                    Section(content, null)
                }
            }

            val name = content.substring(0, firstWhitespace)
            validateSectionName(name, lineNumber)
            val rest = content.substring(firstWhitespace).trim()
            if (!rest.startsWith("\"")) {
                throw IllegalArgumentException("line $lineNumber: expected a quoted subsection")
            }
            val subsection = parseQuotedSubsection(rest, lineNumber)
            return Section(name, subsection)
        }

        private fun validateSectionName(name: String, lineNumber: Int) {
            if (name.isEmpty()) throw IllegalArgumentException("line $lineNumber: empty section name")
            for (character in name) {
                val valid = character.isLetterOrDigit() || character == '-' || character == '.'
                if (!valid) {
                    throw IllegalArgumentException("line $lineNumber: invalid section name '$name'")
                }
            }
        }

        private fun validateSubsection(subsection: String, lineNumber: Int) {
            for (character in subsection) {
                if (character == '\n' || character == '\r' || character == '\u0000') {
                    throw IllegalArgumentException("line $lineNumber: invalid subsection")
                }
            }
        }

        private fun parseQuotedSubsection(text: String, lineNumber: Int): String {
            val result = StringBuilder()
            var index = 1
            var closed = false
            while (index < text.length) {
                val character = text[index]
                if (character == '\\') {
                    if (index + 1 >= text.length) {
                        throw IllegalArgumentException("line $lineNumber: dangling escape in subsection")
                    }
                    result.append(text[index + 1])
                    index += 2
                    continue
                }
                if (character == '"') {
                    closed = true
                    index++
                    break
                }
                result.append(character)
                index++
            }
            if (!closed) throw IllegalArgumentException("line $lineNumber: unterminated subsection")
            val remainder = text.substring(index).trimStart()
            if (remainder.isNotEmpty() && !remainder.startsWith("#") && !remainder.startsWith(";")) {
                throw IllegalArgumentException("line $lineNumber: unexpected text after subsection")
            }
            return result.toString()
        }

        private fun parseKeyValue(line: String, lineNumber: Int): Pair<String, String> {
            var index = 0
            while (index < line.length && isKeyCharacter(line[index])) index++
            val key = line.substring(0, index)
            if (key.isEmpty()) throw IllegalArgumentException("line $lineNumber: missing key")

            while (index < line.length && line[index].isWhitespace()) index++
            if (index >= line.length || line[index] == '#' || line[index] == ';') {
                return key to "true"
            }
            if (line[index] != '=') {
                throw IllegalArgumentException("line $lineNumber: expected '=' after key '$key'")
            }
            index++
            while (index < line.length && line[index].isWhitespace()) index++
            val value = parseValue(line, index, lineNumber)
            return key to value
        }

        private fun isKeyCharacter(character: Char): Boolean =
            character.isLetterOrDigit() || character == '-'

        private fun parseValue(line: String, start: Int, lineNumber: Int): String {
            val result = StringBuilder()
            val pendingWhitespace = StringBuilder()
            var inQuotes = false
            var index = start
            while (index < line.length) {
                val character = line[index]
                if (inQuotes) {
                    when (character) {
                        '\\' -> {
                            val escaped = unescape(line, index, lineNumber)
                            result.append(escaped.first)
                            index = escaped.second
                            continue
                        }
                        '"' -> inQuotes = false
                        else -> result.append(character)
                    }
                } else {
                    when (character) {
                        '#' , ';' -> break
                        '"' -> {
                            result.append(pendingWhitespace)
                            pendingWhitespace.clear()
                            inQuotes = true
                        }
                        '\\' -> {
                            result.append(pendingWhitespace)
                            pendingWhitespace.clear()
                            val escaped = unescape(line, index, lineNumber)
                            result.append(escaped.first)
                            index = escaped.second
                            continue
                        }
                        else -> {
                            if (character.isWhitespace()) {
                                // Preserve exact whitespace (including tabs) inside
                                // the value; only trailing whitespace is dropped.
                                pendingWhitespace.append(character)
                            } else {
                                result.append(pendingWhitespace)
                                pendingWhitespace.clear()
                                result.append(character)
                            }
                        }
                    }
                }
                index++
            }
            if (inQuotes) throw IllegalArgumentException("line $lineNumber: unterminated quoted value")
            return result.toString()
        }

        private fun unescape(line: String, backslash: Int, lineNumber: Int): Pair<Char, Int> {
            if (backslash + 1 >= line.length) {
                throw IllegalArgumentException("line $lineNumber: dangling escape in value")
            }
            val character = when (val next = line[backslash + 1]) {
                'n' -> '\n'
                't' -> '\t'
                'b' -> '\b'
                '\\' -> '\\'
                '"' -> '"'
                else -> throw IllegalArgumentException(
                    "line $lineNumber: invalid escape '\\$next' in value"
                )
            }
            return character to (backslash + 2)
        }

        private fun hasContinuation(line: String): Boolean {
            var commentStart = line.length
            var inQuotes = false
            var index = 0
            while (index < line.length) {
                val character = line[index]
                if (inQuotes) {
                    if (character == '\\') {
                        index += 2
                        continue
                    }
                    if (character == '"') inQuotes = false
                } else {
                    when (character) {
                        '"' -> inQuotes = true
                        '\\' -> {
                            // A backslash escapes the following character. A
                            // trailing backslash is the continuation marker, so
                            // leave it for the count below.
                            if (index + 1 < line.length) {
                                index += 2
                                continue
                            }
                        }
                        '#', ';' -> {
                            commentStart = index
                            index = line.length
                            continue
                        }
                    }
                }
                index++
            }

            var count = 0
            var position = commentStart - 1
            while (position >= 0 && line[position] == '\\') {
                count++
                position--
            }
            return count % 2 == 1
        }
    }
}
