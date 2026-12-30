package org.kgit.core.repo

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore

/**
 * Resolves an `include.path` or `includeIf.<condition>.path` directive value
 * to the configuration file it names, or `null` when the condition does not
 * match or the file cannot be read. The resolver owns path resolution,
 * condition matching and cycle/depth limits.
 */
typealias GitConfigIncludeResolver = (section: String, subsection: String?, value: String) -> GitConfig?

/**
 * One configuration entry as stored, in file order.
 *
 * [section] and [key] keep the spelling from the file; matching is
 * case-insensitive. [subsection] is `null` for a section without a subsection
 * and is matched case-sensitively. [value] is `"true"` for a bare variable
 * (`key` with no `=`) and [hasValue] is false for that form, which Git treats
 * as boolean true but prints and renders without `=value`.
 */
data class GitConfigEntry(
    val section: String,
    val subsection: String?,
    val key: String,
    val value: String,
    val hasValue: Boolean
)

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
    /**
     * Higher-priority configurations whose values override this one. Used for
     * a linked worktree's `config.worktree` layer. They are read-only here:
     * mutations, [render] and [save] still target this configuration's own
     * entries.
     */
    private var overrides: List<GitConfig> = emptyList()
    private class Section(var name: String, var subsection: String?) {
        val entries = mutableListOf<Entry>()

        /** Raw bytes of comment/blank lines immediately before the header. */
        var rawPrefix: ByteArray? = null

        /** Raw bytes of the section header, including its line terminator. */
        var rawHeader: ByteArray? = null

        fun matches(section: String, subsection: String?): Boolean =
            name.equals(section, ignoreCase = true) && this.subsection == subsection
    }

    private class Entry(val key: String, var value: String) {
        /** Raw bytes of comment/blank lines immediately before the entry. */
        var rawPrefix: ByteArray? = null

        /** Raw bytes of the entry's logical line(s), including continuations. */
        var rawLine: ByteArray? = null

        /**
         * False for Git's bare-variable form (`key` with no `=`), whose value is
         * logically true but which `git config --list` prints without `=value`.
         */
        var hasValue: Boolean = true
    }

    private val sections = mutableListOf<Section>()

    /**
     * Optional resolver for `include.path` / `includeIf.<condition>.path`
     * directives evaluated inline when reading values, while [sections] keeps
     * this configuration's own on-disk entries for mutation, [render] and
     * [save].
     */
    private var inlineIncludeResolver: GitConfigIncludeResolver? = null

    /** Cached inline-expanded view of [sections], invalidated on mutation. */
    private var inlineExpandedSections: List<Section>? = null

    /**
     * Host context used to resolve Git defaults that are not on-disk settings,
     * such as `$XDG_CONFIG_HOME/git/ignore` when `core.excludesFile` is unset.
     * It is never rendered by [render] or written by [save].
     */
    var xdgConfigHome: String? = null

    /** Original bytes from [load], preserved when saving an unmodified config. */
    private var sourceBytes: ByteArray? = null

    /** UTF-8 byte-order mark from [load], emitted before the first line. */
    private var rawBom: ByteArray? = null

    /** Raw bytes before the first section (leading comments and blank lines). */
    private var rawPreamble: ByteArray? = null

    /** Raw bytes after the last entry (trailing comments and blank lines). */
    private var rawTrailing: ByteArray? = null

    /**
     * Line terminator used when newly rendered entries or sections are written
     * into a file loaded with [load]. Defaults to LF for [parse]d configs.
     */
    private var newline = "\n"

    /** True once a value has been changed and [sourceBytes] no longer matches. */
    private var modified = false

    /**
     * Returns the last value of `section.subsection.key`, or `null` when the key
     * is absent. `subsection` is `null` for sections without a subsection.
     *
     * Git treats repeated sections as one logical section in file order, so all
     * matching sections are searched and the last matching entry wins.
     *
     * A bare variable (`key` with no `=`) resolves to `"true"`, matching Git's
     * boolean-true value; [listEntries] preserves the distinction via
     * [GitConfigEntry.hasValue].
     */
    fun getString(section: String, subsection: String? = null, key: String): String? {
        for (override in overrides.asReversed()) {
            override.getString(section, subsection, key)?.let { return it }
        }
        var result: String? = null
        for (candidate in effectiveSections()) {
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
     * Returns every value of `section.subsection.key` in precedence order.
     *
     * Fallback configurations are lower priority, so their values come first
     * (in the order they were supplied), followed by this configuration's own
     * values in file order. Duplicate keys are preserved. A bare variable
     * contributes `"true"`, matching [getString]. An empty result means the key
     * is absent; it never distinguishes an absent key from an empty value.
     */
    fun getAll(section: String, subsection: String? = null, key: String): List<String> {
        val result = mutableListOf<String>()
        for (fallback in fallbacks) {
            result.addAll(fallback.getAll(section, subsection, key))
        }
        for (candidate in effectiveSections()) {
            if (!candidate.matches(section, subsection)) continue
            for (entry in candidate.entries) {
                if (entry.key.equals(key, ignoreCase = true)) result.add(entry.value)
            }
        }
        for (override in overrides) {
            result.addAll(override.getAll(section, subsection, key))
        }
        return result
    }

    /**
     * Returns this configuration's own entries in file order, with duplicates
     * and empty/implicit values. A bare variable is reported with value
     * `"true"` and [GitConfigEntry.hasValue] false so callers can tell it from
     * an explicit `key = true`. Fallback configurations are not included;
     * callers that layer files should walk the layers themselves.
     */
    fun listEntries(): List<GitConfigEntry> {
        val result = mutableListOf<GitConfigEntry>()
        for (section in sections) {
            for (entry in section.entries) {
                result.add(
                    GitConfigEntry(
                        section = section.name,
                        subsection = section.subsection,
                        key = entry.key,
                        value = entry.value,
                        hasValue = entry.hasValue
                    )
                )
            }
        }
        return result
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
     * Attaches higher-priority [configs] consulted before this configuration.
     * Unlike [withFallbacks], these override local values, modelling Git's
     * `config.worktree` layer. Mutations still affect only this configuration.
     */
    fun withOverrides(configs: List<GitConfig>): GitConfig {
        if (configs.isNotEmpty()) overrides = configs
        return this
    }

    /**
     * Evaluates `include.path` and `includeIf.<condition>.path` directives
     * inline at their file position for reads ([getString], [getAll],
     * [subsections]), satisfying Git's precedence where included values appear
     * between surrounding values of the including file.
     *
     * This configuration's own entries (including the directives) remain the
     * only data targeted by [setString], [addString], [remove], [render] and
     * [save], so included settings are never written back into the including
     * file. The resolver runs once per directive and its result is reused by
     * every read until the configuration is mutated.
     *
     * The resolver is responsible for path resolution, condition matching and
     * cycle/depth limits; returning the including configuration (directly or
     * indirectly) would recurse indefinitely.
     */
    fun withInlineIncludes(resolver: GitConfigIncludeResolver): GitConfig {
        inlineIncludeResolver = resolver
        inlineExpandedSections = null
        return this
    }

    private fun effectiveSections(): List<Section> {
        val resolver = inlineIncludeResolver ?: return sections
        inlineExpandedSections?.let { return it }
        val expanded = ArrayList<Section>()
        for (section in sections) {
            expanded.add(section)
            if (!isIncludeSection(section)) continue
            for (entry in section.entries) {
                if (!entry.key.equals(PATH_KEY, ignoreCase = true)) continue
                val included = resolver(section.name, section.subsection, entry.value) ?: continue
                expanded.addAll(included.effectiveSections())
            }
        }
        inlineExpandedSections = expanded
        return expanded
    }

    private fun invalidateInlineIncludes() {
        inlineExpandedSections = null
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
    fun expandIncludes(resolver: GitConfigIncludeResolver): GitConfig {
        val result = GitConfig()
        result.rawBom = rawBom
        result.rawPreamble = rawPreamble
        result.rawTrailing = rawTrailing
        result.newline = newline
        for (section in sections) {
            val target = Section(section.name, section.subsection)
            target.rawPrefix = section.rawPrefix
            target.rawHeader = section.rawHeader
            result.sections.add(target)
            for (entry in section.entries) {
                target.entries.add(Entry(entry.key, entry.value).also {
                    it.rawPrefix = entry.rawPrefix
                    it.rawLine = entry.rawLine
                    it.hasValue = entry.hasValue
                })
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
    fun includesOnly(resolver: GitConfigIncludeResolver): GitConfig {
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
     * other integer is true). An empty value means false. A bare variable reads
     * as `"true"` through [getString], so it evaluates to true.
     *
     * @throws IllegalArgumentException when a value is present but not a boolean.
     */
    fun getBoolean(section: String, subsection: String? = null, key: String): Boolean? {
        val raw = getString(section, subsection, key) ?: return null
        return try {
            parseBooleanValue(raw)
        } catch (_: IllegalArgumentException) {
            throw invalidBoolean(section, subsection, key, raw)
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

    private fun parseIntegerValue(raw: String): Long = GitConfig.parseIntegerValue(raw)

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
            val entry = target.entries[index]
            entry.value = value
            entry.hasValue = true
            // The replacement is rendered from its decoded value, so the old
            // raw bytes (which may not be valid UTF-8) must not be reused.
            entry.rawLine = null
        } else {
            target.entries.add(Entry(key, value))
        }
        modified = true
        invalidateInlineIncludes()
    }

    /**
     * Appends `section.subsection.key = value` as a new entry without replacing
     * an existing value. The last matching section is selected (creating one
     * when absent), matching Git's `--add`.
     */
    fun addString(section: String, subsection: String? = null, key: String, value: String) {
        val target = sections.lastOrNull { it.matches(section, subsection) }
            ?: Section(section, subsection).also { sections.add(it) }
        target.entries.add(Entry(key, value))
        modified = true
        invalidateInlineIncludes()
    }

    /**
     * Removes every value of `section.subsection.key` from every matching section.
     * Sections left without entries are dropped. Returns true if any entry existed.
     */
    fun remove(section: String, subsection: String? = null, key: String): Boolean {
        var removed = false
        // Comments attached to deleted lines are moved forward to the next
        // surviving item (or to the end of the file) instead of being dropped.
        var carry: ByteArray? = null
        val remaining = mutableListOf<Section>()
        for (candidate in sections) {
            if (!candidate.matches(section, subsection)) {
                if (carry != null) {
                    candidate.rawPrefix = concatBytes(carry, candidate.rawPrefix)
                    carry = null
                }
                remaining.add(candidate)
                continue
            }

            var pending = carry
            carry = null
            val keptEntries = mutableListOf<Entry>()
            for (entry in candidate.entries) {
                if (entry.key.equals(key, ignoreCase = true)) {
                    removed = true
                    pending = concatBytes(pending, entry.rawPrefix)
                } else {
                    if (pending != null) {
                        entry.rawPrefix = concatBytes(pending, entry.rawPrefix)
                        pending = null
                    }
                    keptEntries.add(entry)
                }
            }
            candidate.entries.clear()
            candidate.entries.addAll(keptEntries)
            if (keptEntries.isEmpty()) {
                carry = concatBytes(pending, candidate.rawPrefix)
            } else {
                remaining.add(candidate)
                carry = pending
            }
        }
        if (carry != null) rawTrailing = concatBytes(carry, rawTrailing)
        sections.clear()
        sections.addAll(remaining)
        if (removed) {
            modified = true
            invalidateInlineIncludes()
        }
        return removed
    }

    /** Returns the distinct subsections of [section], in configuration order. */
    fun subsections(section: String): List<String> {
        val own = effectiveSections()
            .filter { it.name.equals(section, ignoreCase = true) && it.subsection != null }
            .mapNotNull { it.subsection }
        val inherited = overrides.flatMap { it.subsections(section) }
        return (own + inherited).distinct()
    }

    /**
     * Renames every section matching [section]/[subsection] to [newSection] /
     * [newSubsection]. Section names are compared case-insensitively and
     * subsections case-sensitively, as in Git. Entries keep their values and
     * order; an existing section with the new name is not merged. Returns true
     * if any section matched.
     */
    fun renameSection(
        section: String,
        subsection: String?,
        newSection: String,
        newSubsection: String?
    ): Boolean {
        var renamed = false
        for (candidate in sections) {
            if (!candidate.matches(section, subsection)) continue
            candidate.name = newSection
            candidate.subsection = newSubsection
            // The header must be rendered again; reusing the old raw bytes
            // would silently keep the previous section name.
            candidate.rawHeader = null
            renamed = true
        }
        if (renamed) {
            modified = true
            invalidateInlineIncludes()
        }
        return renamed
    }

    /**
     * Removes every section matching [section]/[subsection], including its
     * entries. Returns true if any section matched.
     */
    fun removeSection(section: String, subsection: String? = null): Boolean {
        val before = sections.size
        sections.removeAll { it.matches(section, subsection) }
        val removed = sections.size != before
        if (removed) {
            modified = true
            invalidateInlineIncludes()
        }
        return removed
    }

    /**
     * Writes this configuration to [store] at [path].
     *
     * A configuration loaded with [load] and not modified is written back with
     * its original bytes. When it has been modified, only entries that were
     * changed, added, or removed are re-rendered as UTF-8: the original bytes of
     * untouched section headers and entries (including non-UTF-8 values, BOM,
     * CRLF and comments) are emitted unchanged.
     */
    fun save(store: FileStore, path: String) {
        val bytes = if (!modified) sourceBytes else renderBytes()
        store.write(path, bytes ?: render().encodeToByteArray())
    }

    /** Renders the configuration in Git's standard textual form. */
    fun render(): String = buildString {
        for (section in sections) {
            append(renderSectionHeader(section))
            append('\n')
            for (entry in section.entries) {
                append(renderEntry(entry, "\n"))
            }
        }
    }

    override fun toString(): String = render()

    private fun renderSectionHeader(section: Section): String = buildString {
        append('[')
        append(section.name)
        val subsection = section.subsection
        if (subsection != null) {
            append(" \"")
            append(escapeSubsection(subsection))
            append('"')
        }
        append(']')
    }

    private fun renderEntry(entry: Entry, lineSeparator: String): String =
        if (entry.hasValue) {
            "\t" + entry.key + " = " + renderValue(entry.value) + lineSeparator
        } else {
            "\t" + entry.key + lineSeparator
        }

    /**
     * Renders the configuration as bytes, reusing the raw bytes of every
     * untouched section header and entry. A newline is inserted between chunks
     * only when the previous chunk does not already end with one, so a missing
     * final newline in the source is preserved for untouched trailing lines.
     */
    private fun renderBytes(): ByteArray {
        val body = ByteChunkBuilder(newline.encodeToByteArray())
        rawPreamble?.let(body::append)
        for (section in sections) {
            section.rawPrefix?.let(body::append)
            val header = section.rawHeader
            if (header != null) {
                body.append(header)
            } else {
                body.append((renderSectionHeader(section) + newline).encodeToByteArray())
            }
            for (entry in section.entries) {
                entry.rawPrefix?.let(body::append)
                val raw = entry.rawLine
                if (raw != null) {
                    body.append(raw)
                } else {
                    body.append(renderEntry(entry, newline).encodeToByteArray())
                }
            }
        }
        rawTrailing?.let(body::append)
        val rendered = body.toByteArray()
        val bom = rawBom ?: return rendered
        return bom + rendered
    }

    private class ByteChunkBuilder(private val newline: ByteArray) {
        private var buffer = ByteArray(64)
        private var size = 0

        fun append(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            if (size > 0 && buffer[size - 1] != LF) appendRaw(newline)
            appendRaw(bytes)
        }

        private fun appendRaw(bytes: ByteArray) {
            ensureCapacity(size + bytes.size)
            bytes.copyInto(buffer, size)
            size += bytes.size
        }

        private fun ensureCapacity(capacity: Int) {
            if (capacity <= buffer.size) return
            var next = buffer.size
            while (next < capacity) next *= 2
            buffer = buffer.copyOf(next)
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)

        private companion object {
            const val LF = '\n'.code.toByte()
        }
    }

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
         * Parses Git's boolean spellings: `true/yes/on/1`, `false/no/off/0`
         * (case-insensitively), an empty value (false), or an integer where zero
         * is false and any other value is true. Suffixed integers such as `1k`
         * follow [parseIntegerValue].
         *
         * @throws IllegalArgumentException when the text is not a boolean.
         */
        fun parseBooleanValue(raw: String): Boolean = when (raw.trim().lowercase()) {
            "", "false", "no", "off", "0" -> false
            "true", "yes", "on", "1" -> true
            else -> parseIntegerValue(raw) != 0L
        }

        /**
         * Parses Git's integer spellings: decimal, `0x` hexadecimal,
         * leading-zero octal, optional sign, and `k`/`m`/`g` multipliers.
         *
         * @throws IllegalArgumentException when the text is not an integer.
         */
        fun parseIntegerValue(raw: String): Long {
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

        /**
         * Parses Git configuration text.
         *
         * The resulting configuration keeps no raw byte representation, so
         * [save] renders every entry as UTF-8. Use [load] when the source file
         * may contain non-UTF-8 bytes that must survive an edit.
         *
         * @throws IllegalArgumentException if the text is syntactically invalid.
         */
        fun parse(text: String): GitConfig {
            val normalized = if (text.startsWith('\uFEFF')) text.substring(1) else text
            val lines = normalized.split('\n').map { PhysicalLine(it.trimEnd('\r'), null) }
            return parseLines(lines)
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
            val hasBom = bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            val bom = if (hasBom) bytes.copyOfRange(0, 3) else null
            val contentStart = if (hasBom) 3 else 0

            // Split the raw bytes into physical lines first so the exact bytes
            // of each line can be reused when the configuration is saved after
            // an unrelated edit. Git accepts arbitrary bytes in values, so each
            // line is decoded leniently: bytes that are not valid UTF-8 become
            // U+FFFD for in-memory lookups but stay intact on disk.
            val lines = mutableListOf<PhysicalLine>()
            var start = contentStart
            while (start < bytes.size) {
                var newlineAt = start
                while (newlineAt < bytes.size && bytes[newlineAt] != '\n'.code.toByte()) {
                    newlineAt++
                }
                val rawEnd = if (newlineAt < bytes.size) newlineAt + 1 else newlineAt
                lines.add(
                    PhysicalLine(
                        bytes.decodeToString(start, newlineAt).trimEnd('\r'),
                        bytes.copyOfRange(start, rawEnd)
                    )
                )
                start = rawEnd
            }

            val config = parseLines(lines)
            config.rawBom = bom
            config.newline = detectLineSeparator(bytes)
            config.sourceBytes = bytes
            config.modified = false
            return config
        }

        private class PhysicalLine(val text: String, val raw: ByteArray?)

        private fun detectLineSeparator(bytes: ByteArray): String {
            for (index in bytes.indices) {
                if (bytes[index] == '\n'.code.toByte()) {
                    return if (index > 0 && bytes[index - 1] == '\r'.code.toByte()) {
                        "\r\n"
                    } else {
                        "\n"
                    }
                }
            }
            return "\n"
        }

        private fun parseLines(lines: List<PhysicalLine>): GitConfig {
            val config = GitConfig()
            var current: Section? = null
            // Raw comment and blank lines waiting for the item that follows them.
            val pending = mutableListOf<ByteArray>()
            var sawContent = false
            var index = 0
            while (index < lines.size) {
                val lineNumber = index + 1
                val rawParts = mutableListOf<ByteArray>()
                var line = lines[index].text
                lines[index].raw?.let(rawParts::add)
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
                    line += lines[index].text
                    lines[index].raw?.let(rawParts::add)
                    index++
                }

                val trimmed = line.trimStart()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                    pending.addAll(rawParts)
                    continue
                }
                if (!sawContent) {
                    config.rawPreamble = concatBytes(pending)
                    pending.clear()
                    sawContent = true
                }
                if (trimmed.startsWith("[")) {
                    current = parseSectionHeader(trimmed, lineNumber)
                    current.rawPrefix = concatBytes(pending)
                    current.rawHeader = concatBytes(rawParts)
                    pending.clear()
                    config.sections.add(current)
                    continue
                }

                val section = current
                    ?: throw IllegalArgumentException("line $lineNumber: key outside a section")
                val parsed = parseKeyValue(trimmed, lineNumber)
                section.entries.add(
                    Entry(parsed.key, parsed.value).also {
                        it.rawPrefix = concatBytes(pending)
                        it.rawLine = concatBytes(rawParts)
                        it.hasValue = parsed.hasValue
                    }
                )
                pending.clear()
            }
            if (sawContent) {
                config.rawTrailing = concatBytes(pending)
            } else {
                config.rawPreamble = concatBytes(pending)
            }
            return config
        }

        private fun concatBytes(parts: List<ByteArray>): ByteArray? {
            var total = 0
            for (part in parts) total += part.size
            if (total == 0) return null
            val result = ByteArray(total)
            var offset = 0
            for (part in parts) {
                part.copyInto(result, offset)
                offset += part.size
            }
            return result
        }

        private fun concatBytes(first: ByteArray?, second: ByteArray?): ByteArray? {
            if (first == null || first.isEmpty()) return second
            if (second == null || second.isEmpty()) return first
            return first + second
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

        private class ParsedKeyValue(
            val key: String,
            val value: String,
            val hasValue: Boolean
        )

        private fun parseKeyValue(line: String, lineNumber: Int): ParsedKeyValue {
            var index = 0
            while (index < line.length && isKeyCharacter(line[index])) index++
            val key = line.substring(0, index)
            if (key.isEmpty()) throw IllegalArgumentException("line $lineNumber: missing key")

            while (index < line.length && line[index].isWhitespace()) index++
            if (index >= line.length || line[index] == '#' || line[index] == ';') {
                return ParsedKeyValue(key, "true", hasValue = false)
            }
            if (line[index] != '=') {
                throw IllegalArgumentException("line $lineNumber: expected '=' after key '$key'")
            }
            index++
            while (index < line.length && line[index].isWhitespace()) index++
            val value = parseValue(line, index, lineNumber)
            return ParsedKeyValue(key, value, hasValue = true)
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
