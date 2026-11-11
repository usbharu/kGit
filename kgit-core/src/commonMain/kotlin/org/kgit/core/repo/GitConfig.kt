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
 */
class GitConfig {
    private class Section(val name: String, val subsection: String?) {
        val entries = mutableListOf<Entry>()

        fun matches(section: String, subsection: String?): Boolean =
            name.equals(section, ignoreCase = true) && this.subsection == subsection
    }

    private class Entry(val key: String, var value: String)

    private val sections = mutableListOf<Section>()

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
        return result
    }

    /**
     * Returns a boolean value. Git's `true/yes/on/1` and `false/no/off/0` spellings
     * are accepted, case-insensitively.
     *
     * @throws IllegalArgumentException when a value is present but not a boolean.
     */
    fun getBoolean(section: String, subsection: String? = null, key: String): Boolean? {
        val raw = getString(section, subsection, key) ?: return null
        return when (raw.trim().lowercase()) {
            "true", "yes", "on", "1" -> true
            "false", "no", "off", "0" -> false
            else -> throw IllegalArgumentException(
                "invalid boolean value '$raw' for $section" +
                    (subsection?.let { ".$it" } ?: "") + ".$key"
            )
        }
    }

    /**
     * Returns an integer value.
     *
     * @throws IllegalArgumentException when a value is present but not an integer.
     */
    fun getInt(section: String, subsection: String? = null, key: String): Int? {
        val raw = getString(section, subsection, key) ?: return null
        return raw.trim().toIntOrNull()
            ?: throw IllegalArgumentException(
                "invalid integer value '$raw' for $section" +
                    (subsection?.let { ".$it" } ?: "") + ".$key"
            )
    }

    /**
     * Returns a long integer value.
     *
     * @throws IllegalArgumentException when a value is present but not an integer.
     */
    fun getLong(section: String, subsection: String? = null, key: String): Long? {
        val raw = getString(section, subsection, key) ?: return null
        return raw.trim().toLongOrNull()
            ?: throw IllegalArgumentException(
                "invalid integer value '$raw' for $section" +
                    (subsection?.let { ".$it" } ?: "") + ".$key"
            )
    }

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
        return removed
    }

    /** Writes this configuration to [store] at [path]. */
    fun save(store: FileStore, path: String) {
        store.write(path, render().encodeToByteArray())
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
        /**
         * Parses Git configuration text.
         *
         * @throws IllegalArgumentException if the text is syntactically invalid.
         */
        fun parse(text: String): GitConfig {
            val config = GitConfig()
            var current: Section? = null
            val lines = text.split('\n')
            var index = 0
            while (index < lines.size) {
                val lineNumber = index + 1
                var line = lines[index].trimEnd('\r')
                index++

                // Join continuation lines. A trailing odd number of backslashes
                // means the logical line continues on the next physical line.
                while (hasContinuation(line)) {
                    line = line.dropLast(1)
                    if (index >= lines.size) {
                        throw IllegalArgumentException("line $lineNumber: dangling line continuation")
                    }
                    line += lines[index].trimEnd('\r').trimStart()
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
            val text = store.read(path).decodeToString(throwOnInvalidSequence = true)
            return parse(text)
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
                    val subsection = content.substring(dot + 1)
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
            var pendingWhitespace = 0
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
                            if (pendingWhitespace > 0) {
                                repeat(pendingWhitespace) { result.append(' ') }
                                pendingWhitespace = 0
                            }
                            inQuotes = true
                        }
                        '\\' -> {
                            if (pendingWhitespace > 0) {
                                repeat(pendingWhitespace) { result.append(' ') }
                                pendingWhitespace = 0
                            }
                            val escaped = unescape(line, index, lineNumber)
                            result.append(escaped.first)
                            index = escaped.second
                            continue
                        }
                        else -> {
                            if (character.isWhitespace()) {
                                pendingWhitespace++
                            } else {
                                if (pendingWhitespace > 0) {
                                    repeat(pendingWhitespace) { result.append(' ') }
                                    pendingWhitespace = 0
                                }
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
                else -> next
            }
            return character to (backslash + 2)
        }

        private fun hasContinuation(line: String): Boolean {
            var count = 0
            var index = line.length - 1
            while (index >= 0 && line[index] == '\\') {
                count++
                index--
            }
            return count % 2 == 1
        }
    }
}
