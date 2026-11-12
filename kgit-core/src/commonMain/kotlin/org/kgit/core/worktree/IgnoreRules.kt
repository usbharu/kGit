package org.kgit.core.worktree

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.repo.GitConfig

/**
 * Git-compatible `.gitignore` matching.
 *
 * Pattern sources, from lowest to highest precedence:
 *
 * 1. `core.excludesFile` from the repository configuration (root scope), or
 *    Git's default global ignore file when that setting is absent;
 * 2. `<gitDir>/info/exclude` (root scope);
 * 3. `.gitignore` in the working-tree root;
 * 4. `.gitignore` in each deeper directory, in path order.
 *
 * Within and across these files the last matching pattern wins. A negation
 * cannot re-include a path whose parent directory is already excluded, which
 * mirrors Git's traversal behavior.
 *
 * `core.excludesFile` may be absolute, relative to the working-tree root, or
 * start with `~` / `~/`. The latter is expanded through [homeDirectory], which
 * platform-specific repository factories populate. When the setting is absent,
 * Git's default `$XDG_CONFIG_HOME/git/ignore` is used; [xdgConfigHome] or the
 * host context on [config] supplies that directory, and callers that have
 * neither fall back to `~/.config/git/ignore` through [homeDirectory]. Absolute
 * paths need [externalFileReader] because the common [FileStore] abstraction is
 * rooted at the working tree; the JVM factory installs a host-filesystem reader.
 *
 * Loaded pattern files are cached per directory. [reload] clears the cache for
 * tests or after an external change.
 */
class IgnoreRules(
    private val gitDir: FileStore,
    private val workTree: FileStore,
    private val config: GitConfig? = null,
    private val externalFileReader: ((String) -> ByteArray?)? = null,
    private val homeDirectory: String? = null,
    private val xdgConfigHome: String? = null,
    /**
     * Matches patterns and path prefixes case-insensitively like
     * `core.ignorecase=true`. The default keeps Git's normal case-sensitive
     * behaviour.
     */
    private val ignoreCase: Boolean = false
) {
    private val directoryRules = mutableMapOf<String, List<IgnoreRule>>()
    private var excludeRules: List<IgnoreRule>? = null
    private var globalRules: List<IgnoreRule>? = null

    /** Clears all cached pattern files. */
    fun reload() {
        directoryRules.clear()
        excludeRules = null
        globalRules = null
    }

    /**
     * Returns whether [path] (relative to the working tree) is ignored.
     *
     * @param isDirectory true when the caller is testing a directory. A pattern
     * ending in `/` only matches directories; a file path does not match it.
     */
    fun isIgnored(path: String, isDirectory: Boolean): Boolean {
        val normalized = FileStorePaths.normalize(path)
        if (normalized.isEmpty()) return false

        // Git refuses to re-include anything below an excluded directory even
        // if a deeper pattern says "!". Checking each ancestor reproduces this.
        val components = normalized.split('/')
        var index = 1
        while (index < components.size) {
            val ancestor = components.subList(0, index).joinToString("/")
            if (evaluate(ancestor, isDirectory = true)) return true
            index++
        }
        return evaluate(normalized, isDirectory)
    }

    private fun evaluate(path: String, isDirectory: Boolean): Boolean {
        var ignored = false
        for (rule in globalPatterns()) {
            if (rule.matches(path, isDirectory)) ignored = !rule.negated
        }
        for (rule in excludePatterns()) {
            if (rule.matches(path, isDirectory)) ignored = !rule.negated
        }
        for (directory in directoriesFor(path)) {
            for (rule in rulesForDirectory(directory)) {
                if (rule.matches(path, isDirectory)) ignored = !rule.negated
            }
        }
        return ignored
    }

    private fun directoriesFor(path: String): List<String> {
        val result = ArrayList<String>()
        result.add("")
        var slash = path.indexOf('/')
        while (slash >= 0) {
            val directory = path.substring(0, slash)
            if (directory.isNotEmpty()) result.add(directory)
            slash = path.indexOf('/', slash + 1)
        }
        return result
    }

    private fun excludePatterns(): List<IgnoreRule> =
        excludeRules ?: loadPatternFile(gitDir, EXCLUDE_PATH, "").also { excludeRules = it }

    private fun globalPatterns(): List<IgnoreRule> =
        globalRules ?: loadGlobalPatterns().also { globalRules = it }

    private fun loadGlobalPatterns(): List<IgnoreRule> {
        val configured = config?.getString("core", null, "excludesfile")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val source = configured ?: defaultGlobalIgnoreFile() ?: return emptyList()
        val expanded = expandHome(source) ?: return emptyList()
        if (isAbsolutePath(expanded)) {
            val bytes = externalFileReader?.invoke(expanded) ?: return emptyList()
            return parsePatternBytes(bytes, "")
        }
        val normalized = try {
            FileStorePaths.normalize(expanded)
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        if (normalized.isEmpty() || !workTree.isFile(normalized)) return emptyList()
        val bytes = try {
            workTree.read(normalized)
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        return parsePatternBytes(bytes, "")
    }

    /**
     * Git's default global ignore file, used only when `core.excludesFile` is
     * absent. It is `$XDG_CONFIG_HOME/git/ignore`, or `~/.config/git/ignore`
     * when no XDG directory is configured.
     */
    private fun defaultGlobalIgnoreFile(): String? {
        val configHome = xdgConfigHome?.takeIf { it.isNotEmpty() }
            ?: config?.xdgConfigHome?.takeIf { it.isNotEmpty() }
        if (configHome != null) {
            return configHome.trimEnd('/', '\\') + "/git/ignore"
        }
        val home = homeDirectory?.takeIf { it.isNotEmpty() } ?: return null
        return home.trimEnd('/', '\\') + "/.config/git/ignore"
    }

    private fun parsePatternBytes(bytes: ByteArray, base: String): List<IgnoreRule> {
        val text = decodePatternFile(bytes) ?: return emptyList()
        val rules = ArrayList<IgnoreRule>()
        for (line in text.lineSequence()) {
            val rule = parseRule(base, line) ?: continue
            rules.add(rule)
        }
        return rules
    }

    /**
     * Decodes an ignore file and drops the UTF-8 byte-order mark Git ignores.
     * The mark is only special at the start of the file; later occurrences are
     * ordinary content.
     */
    private fun decodePatternFile(bytes: ByteArray): String? =
        try {
            bytes.decodeToString().removePrefix("\uFEFF")
        } catch (_: Exception) {
            null
        }

    /**
     * Expands Git's `~` and `~/...` forms. Other `~user` forms are left
     * unresolved because they require a platform account database; returning
     * `null` makes the caller ignore the setting rather than resolve it against
     * the working tree.
     */
    private fun expandHome(value: String): String? {
        if (!value.startsWith("~")) return value
        if (value != "~" && !value.startsWith("~/")) return null
        val home = homeDirectory?.takeIf { it.isNotEmpty() } ?: return null
        if (value == "~") return home
        return home.trimEnd('/', '\\') + "/" + value.substring(2)
    }

    private fun isAbsolutePath(value: String): Boolean =
        value.startsWith("/") || value.startsWith("\\") ||
            (value.length >= 2 && value[1] == ':' && value[0].isLetter())

    private fun rulesForDirectory(directory: String): List<IgnoreRule> =
        directoryRules.getOrPut(directory) {
            // With core.ignorecase the caller may spell a directory differently
            // from its on-disk name (for example an index entry kept as
            // `Dir/file` while the worktree has `dir/file`). Read the pattern
            // file through the real spelling so it is not silently missed on a
            // store without case-insensitive lookup.
            val actual = if (ignoreCase) resolveDirectory(directory) else directory
            val path = if (actual.isEmpty()) ".gitignore" else "$actual/.gitignore"
            loadPatternFile(workTree, path, directory)
        }

    /** Resolves [directory] to its worktree spelling, or returns it unchanged. */
    private fun resolveDirectory(directory: String): String {
        if (directory.isEmpty() || workTree.isDirectory(directory)) return directory
        var current = ""
        for (component in directory.split('/')) {
            if (component.isEmpty()) continue
            val children = try {
                workTree.list(current)
            } catch (_: NoSuchFileException) {
                return directory
            } catch (_: Exception) {
                return directory
            }
            val match = children.firstOrNull {
                it.isDirectory && it.name.equals(component, ignoreCase = true)
            } ?: return directory
            current = if (current.isEmpty()) match.name else "$current/${match.name}"
        }
        return current
    }

    private fun loadPatternFile(store: FileStore, path: String, base: String): List<IgnoreRule> {
        // isFile is deliberately NOFOLLOW: a symlinked .gitignore is not read.
        if (!store.isFile(path)) return emptyList()
        val text = try {
            decodePatternFile(store.read(path)) ?: return emptyList()
        } catch (_: NoSuchFileException) {
            return emptyList()
        }
        val rules = ArrayList<IgnoreRule>()
        for (line in text.lineSequence()) {
            val rule = parseRule(base, line) ?: continue
            rules.add(rule)
        }
        return rules
    }

    private fun parseRule(base: String, rawLine: String): IgnoreRule? {
        var line = rawLine.removeSuffix("\r")
        if (line.isEmpty() || line[0] == '#') return null
        line = trimTrailingSpaces(line)
        if (line.isEmpty() || line[0] == '#') return null

        var negated = false
        if (line[0] == '!') {
            negated = true
            line = line.substring(1)
            if (line.isEmpty()) return null
        }

        var directoryOnly = false
        if (line.endsWith("/") && !isEscaped(line, line.lastIndex)) {
            directoryOnly = true
            line = line.dropLast(1)
            if (line.isEmpty()) return null
        }

        val leadingSlash = line.startsWith("/")
        if (leadingSlash) line = line.substring(1)
        if (line.isEmpty()) return null

        val hasSlash = '/' in line
        val basenameOnly = !leadingSlash && !hasSlash
        val regexSource = translatePattern(line)
        val regex = try {
            if (ignoreCase) {
                Regex("^$regexSource$", RegexOption.IGNORE_CASE)
            } else {
                Regex("^$regexSource$")
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        return IgnoreRule(base, negated, directoryOnly, basenameOnly, regex, ignoreCase)
    }

    private fun trimTrailingSpaces(line: String): String {
        var end = line.length
        while (end > 0 && line[end - 1] == ' ') {
            var backslashes = 0
            var index = end - 2
            while (index >= 0 && line[index] == '\\') {
                backslashes++
                index--
            }
            if (backslashes % 2 == 1) break
            end--
        }
        return line.substring(0, end)
    }

    private fun isEscaped(text: String, index: Int): Boolean {
        var backslashes = 0
        var current = index - 1
        while (current >= 0 && text[current] == '\\') {
            backslashes++
            current--
        }
        return backslashes % 2 == 1
    }

    private fun translatePattern(pattern: String): String {
        val result = StringBuilder(pattern.length * 2)
        var index = 0
        while (index < pattern.length) {
            when (val character = pattern[index]) {
                '\\' -> {
                    if (index + 1 < pattern.length) {
                        appendRegexLiteral(result, pattern[index + 1])
                        index += 2
                    } else {
                        appendRegexLiteral(result, '\\')
                        index++
                    }
                }
                '*' -> {
                    val doubleStar = index + 1 < pattern.length && pattern[index + 1] == '*'
                    val componentStart = index == 0 || pattern[index - 1] == '/'
                    val after = index + 2
                    val componentEnd = after >= pattern.length || pattern[after] == '/'
                    if (doubleStar && componentStart && componentEnd) {
                        if (after < pattern.length) {
                            // "**/" matches zero or more complete directories.
                            result.append("(?:.*/)?")
                            index = after + 1
                        } else {
                            // Trailing "/**" matches every path below.
                            result.append(".*")
                            index = after
                        }
                        continue
                    }
                    result.append("[^/]*")
                    index++
                    while (index < pattern.length && pattern[index] == '*') index++
                }
                '?' -> {
                    result.append("[^/]")
                    index++
                }
                '[' -> {
                    val parsed = translateCharacterClass(pattern, index)
                    if (parsed == null) {
                        appendRegexLiteral(result, '[')
                        index++
                    } else {
                        result.append(parsed.first)
                        index = parsed.second
                    }
                }
                else -> {
                    appendRegexLiteral(result, character)
                    index++
                }
            }
        }
        return result.toString()
    }

    /**
     * Translates `[...]` into a regular-expression class. Returns the class text
     * and the index after the closing bracket, or `null` for an unterminated
     * class (which Git treats as a literal `[`).
     */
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
            if (character == '/') {
                // Wildcards never match the path separator.
                index++
                continue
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
            '\\', ']', '[' -> {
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

    private class IgnoreRule(
        val base: String,
        val negated: Boolean,
        val directoryOnly: Boolean,
        val basenameOnly: Boolean,
        val regex: Regex,
        val ignoreCase: Boolean
    ) {
        fun matches(path: String, isDirectory: Boolean): Boolean {
            if (directoryOnly && !isDirectory) return false
            val relative = if (base.isEmpty()) {
                path
            } else {
                // The base comes from the path being tested, but the rule may
                // have been loaded through a differently spelled directory.
                val prefix = if (ignoreCase) {
                    path.take(base.length + 1).equals("$base/", ignoreCase = true)
                } else {
                    path.startsWith("$base/")
                }
                if (!prefix) return false
                path.substring(base.length + 1)
            }
            if (relative.isEmpty()) return false
            val subject = if (basenameOnly) relative.substringAfterLast('/') else relative
            return regex.matches(subject)
        }
    }

    private companion object {
        const val EXCLUDE_PATH = "info/exclude"

        val REGEX_SPECIAL = setOf(
            '\\', '.', '+', '*', '?', '(', ')', '[', ']', '{', '}', '^', '$', '|'
        )
    }
}
