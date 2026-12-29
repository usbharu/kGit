package org.kgit.core.worktree

import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.FileStorePaths
import org.kgit.core.repo.GitConfig

/**
 * Thrown when a path selects a Git feature kGit cannot implement.
 *
 * Attributes such as `filter=lfs` or `working-tree-encoding=UTF-16` change the
 * bytes between the working tree and the object database. Ignoring them would
 * store content that Git considers a different object, so kGit refuses to clean
 * or smudge such a path instead of silently writing the wrong blob.
 */
class UnsupportedGitAttributeException(
    val path: String,
    val attribute: String,
    val value: String?
) : RuntimeException(
    buildString {
        append("unsupported gitattribute '")
        append(attribute)
        if (!value.isNullOrEmpty()) append('=').append(value)
        append("' for '").append(path)
        append("': kGit cannot apply it, refusing to store unfiltered content")
    }
)

/** Line-ending style used for a working-tree file. */
enum class LineEnding {
    LF,
    CRLF
}

/** Value of `core.autocrlf`. */
enum class AutoCrlf {
    /** No automatic conversion (`false` or unset). */
    FALSE,

    /** Convert to LF in the object database and CRLF in the working tree (`true`). */
    TRUE,

    /** Convert to LF in the object database and keep LF in the working tree (`input`). */
    INPUT
}

/**
 * Per-path end-of-line information after `.gitattributes` and `core.*` settings
 * have been resolved.
 *
 * @property isText true when Git would treat the path as text for conversion.
 * @property eol the line ending written to the working tree, or `null` when the
 * path is binary/not converted.
 */
data class EolAttributes(
    val isText: Boolean,
    val eol: LineEnding?
)

/**
 * Reads `.gitattributes` files and Git's end-of-line configuration.
 *
 * Supported attributes are `text`, `-text`, `text=auto`, `eol=lf`,
 * `eol=crlf`, `diff`/`-diff`, `merge`/`-merge` and the built-in `binary` macro
 * (equivalent to `-text -diff -merge`). Other attributes are ignored, as are
 * unsupported attribute values.
 *
 * `filter`, `working-tree-encoding` and `ident` are parsed but not implemented:
 * when a path selects one of them, [clean] and [smudge] throw
 * [UnsupportedGitAttributeException] instead of silently storing or checking
 * out bytes that differ from what Git would produce. Custom `[attr]` macro
 * definitions are likewise refused when the file is consulted, because kGit
 * does not expand them and must not treat the definition line as a pattern.
 *
 * Pattern matching follows Git's gitattributes rules: patterns are relative to
 * the directory containing the attributes file, a pattern without a slash
 * matches the file name at any depth below that directory, `*`/`?` do not cross
 * `/`, `**` does, and later matching lines win. Attributes from a deeper file
 * override attributes from a shallower one. A trailing-slash pattern is
 * directory-only; as Git documents, it is pointless in an attributes file and
 * never matches a file path.
 *
 * When an attribute leaves text conversion unspecified, `core.autocrlf`
 * decides (`true` enables CRLF working-tree files, `input` enables LF and
 * `false` disables conversion). With explicit `text`, the working-tree line
 * ending comes from `eol`, then `core.autocrlf`, then `core.eol`/the platform
 * default, matching Git's precedence.
 *
 * [`$GIT_DIR/info/attributes`](https://git-scm.com/docs/gitattributes) is read
 * from [gitDir] and has the highest precedence, overriding every
 * `.gitattributes` in the working tree or the attribute overrides. Its
 * patterns are relative to the repository root.
 */
class GitAttributes(
    private val workTree: FileStore,
    private val config: GitConfig,
    private val isWindows: Boolean = false,
    /**
     * When non-null, `.gitattributes` content is read from this map (keyed by
     * repository path) instead of the working tree. Checkout uses the target
     * tree's attributes, which may not be materialised yet.
     */
    private val attributeOverrides: Map<String, ByteArray>? = null,
    /**
     * When [attributeOverrides] is set, prefer an existing working-tree
     * `.gitattributes` over the override. Path checkout uses this so local
     * attribute edits keep working while a missing file falls back to the
     * source tree or index.
     */
    private val fallbackToWorkTree: Boolean = false,
    /**
     * Git directory used to read `info/attributes`. When `null`, only
     * `.gitattributes` files are consulted; pure in-memory attribute tests use
     * this to opt out of repository metadata.
     */
    private val gitDir: FileStore? = null
) {
    private val autoCrlf: AutoCrlf = readAutoCrlf()
    private val coreEol: LineEnding = readCoreEol()
    private val rulesByDirectory = HashMap<String, AttributeFileRules>()
    private val infoRules: AttributeFileRules by lazy { loadInfoRules() }

    /**
     * Resolves the effective conversion for [path].
     *
     * [content] is the bytes Git would inspect for `text=auto` and for the
     * binary check performed when `core.autocrlf` enables automatic conversion.
     * Pass the working-tree bytes when cleaning and the blob bytes when
     * smudging; `null` means the content is unknown and `text=auto` is treated
     * as non-text.
     */
    fun attributesFor(path: String, content: ByteArray? = null): EolAttributes {
        val resolved = resolve(path)
        val text = resolved.text
        val eol = resolved.eol

        // An explicit eol attribute enables conversion on its own, but
        // text=auto still skips NUL-containing binary content first. -text
        // wins over an eol attribute too, matching Git.
        if (text == TextState.BINARY) return EolAttributes(isText = false, eol = null)
        if (text == TextState.AUTO) {
            return if (content == null || isBinary(content)) {
                EolAttributes(isText = false, eol = null)
            } else {
                EolAttributes(true, eol ?: defaultEol())
            }
        }
        if (eol != null) return EolAttributes(true, eol)
        return when (text) {
            TextState.TEXT -> EolAttributes(true, defaultEol())
            TextState.AUTO -> error("handled above")
            TextState.BINARY -> EolAttributes(false, null)
            TextState.UNSPECIFIED -> when (autoCrlf) {
                AutoCrlf.TRUE -> configuredText(content, LineEnding.CRLF)
                AutoCrlf.INPUT -> configuredText(content, LineEnding.LF)
                AutoCrlf.FALSE -> EolAttributes(false, null)
            }
        }
    }

    /**
     * True when the `binary` macro or `-diff` marks [path] as non-diffable.
     *
     * Git still compares the path, but renders it as `Binary files ... differ`
     * instead of a textual hunk.
     */
    fun isDiffDisabled(path: String): Boolean = resolve(path).diffDisabled == true

    /**
     * True when `binary`, `-merge` or `merge=binary` marks [path] as not
     * mergeable. Git keeps the current side and records a conflict without
     * conflict markers.
     */
    fun isMergeDisabled(path: String): Boolean = resolve(path).mergeDisabled == true

    private fun resolve(path: String): ResolvedAttributes {
        val resolved = ResolvedAttributes()
        for (directory in attributeDirectories(path)) {
            val relative = relativePath(directory, path) ?: continue
            val loaded = rules(directory)
            rejectMacros(path, loaded)
            for (rule in loaded.rules) {
                if (!rule.pattern.matches(relative)) continue
                applyRule(resolved, rule)
            }
        }
        // `$GIT_DIR/info/attributes` is the last word: Git gives it precedence
        // over every .gitattributes file and reads its patterns relative to the
        // repository root.
        rejectMacros(path, infoRules)
        for (rule in infoRules.rules) {
            if (!rule.pattern.matches(path)) continue
            applyRule(resolved, rule)
        }
        return resolved
    }

    private fun applyRule(resolved: ResolvedAttributes, rule: AttributeRule) {
        rule.text?.let { resolved.text = it }
        if (rule.eolAssigned) resolved.eol = rule.eol
        if (rule.diffAssigned) resolved.diffDisabled = rule.diffDisabled
        if (rule.mergeAssigned) resolved.mergeDisabled = rule.mergeDisabled
        if (rule.identAssigned) resolved.ident = rule.ident
        if (rule.filterAssigned) resolved.filter = rule.filter
        if (rule.encodingAssigned) resolved.workingTreeEncoding = rule.encoding
    }

    private fun rejectMacros(path: String, loaded: AttributeFileRules) {
        val macro = loaded.unsupportedMacros.firstOrNull() ?: return
        throw UnsupportedGitAttributeException(path, "[attr]", macro)
    }

    private class ResolvedAttributes {
        var text: TextState = TextState.UNSPECIFIED
        var eol: LineEnding? = null

        /** `null` means no `diff` assignment; true means `-diff`/`binary`. */
        var diffDisabled: Boolean? = null

        /** True when `-merge`/`binary` disables the built-in text merge. */
        var mergeDisabled: Boolean? = null

        /** `null` means no `ident` assignment; true means `ident` is set. */
        var ident: Boolean? = null

        /** Non-null when the path selects a clean/smudge filter. */
        var filter: String? = null

        /** Non-null when the path selects a working-tree encoding. */
        var workingTreeEncoding: String? = null
    }

    /**
     * Rejects attributes whose conversion kGit does not implement.
     *
     * A later `-filter`/`!filter` (or the encoding equivalents) unsets the
     * attribute, matching Git's attribute stack.
     */
    private fun rejectUnsupportedAttributes(path: String) {
        val resolved = resolve(path)
        val filter = resolved.filter
        if (filter != null) {
            throw UnsupportedGitAttributeException(path, "filter", filter)
        }
        val encoding = resolved.workingTreeEncoding
        if (encoding != null) {
            throw UnsupportedGitAttributeException(path, "working-tree-encoding", encoding)
        }
        if (resolved.ident == true) {
            throw UnsupportedGitAttributeException(path, "ident", null)
        }
    }

    /**
     * Converts working-tree [data] to its canonical (blob) form: CRLF becomes
     * LF for text paths. Binary and `-text` content is returned unchanged.
     *
     * @throws UnsupportedGitAttributeException when [path] selects a `filter`
     * or `working-tree-encoding` attribute.
     */
    fun clean(path: String, data: ByteArray): ByteArray {
        rejectUnsupportedAttributes(path)
        val conversion = attributesFor(path, data)
        if (!conversion.isText) return data
        return crlfToLf(data)
    }

    /**
     * Converts blob [data] to its working-tree form: LF becomes CRLF when the
     * resolved line ending is [LineEnding.CRLF]. Binary and `-text` content is
     * returned unchanged.
     *
     * @throws UnsupportedGitAttributeException when [path] selects a `filter`
     * or `working-tree-encoding` attribute.
     */
    fun smudge(path: String, data: ByteArray): ByteArray {
        rejectUnsupportedAttributes(path)
        val conversion = attributesFor(path, data)
        if (!conversion.isText || conversion.eol != LineEnding.CRLF) return data
        return lfToCrlf(data)
    }

    private fun configuredText(
        content: ByteArray?,
        eol: LineEnding
    ): EolAttributes =
        if (content != null && isBinary(content)) {
            EolAttributes(false, null)
        } else {
            EolAttributes(true, eol)
        }

    private fun defaultEol(): LineEnding = when (autoCrlf) {
        AutoCrlf.TRUE -> LineEnding.CRLF
        AutoCrlf.INPUT -> LineEnding.LF
        AutoCrlf.FALSE -> coreEol
    }

    private fun readAutoCrlf(): AutoCrlf {
        val raw = config.getString("core", null, "autocrlf")?.trim() ?: return AutoCrlf.FALSE
        return when (raw.lowercase()) {
            "input" -> AutoCrlf.INPUT
            "", "false", "no", "off", "0" -> AutoCrlf.FALSE
            "true", "yes", "on", "1" -> AutoCrlf.TRUE
            else -> {
                val number = raw.toLongOrNull()
                if (number != null && number != 0L) AutoCrlf.TRUE else AutoCrlf.FALSE
            }
        }
    }

    private fun readCoreEol(): LineEnding {
        val raw = config.getString("core", null, "eol")?.trim()?.lowercase()
        return when (raw) {
            "lf" -> LineEnding.LF
            "crlf" -> LineEnding.CRLF
            else -> if (isWindows) LineEnding.CRLF else LineEnding.LF
        }
    }

    /** Attribute files from the root down to [path]'s own directory. */
    private fun attributeDirectories(path: String): List<String> {
        val directories = ArrayList<String>()
        var directory = FileStorePaths.parent(path)
        while (true) {
            directories.add(directory)
            if (directory.isEmpty()) break
            directory = FileStorePaths.parent(directory)
        }
        directories.reverse()
        return directories
    }

    private fun relativePath(directory: String, path: String): String? = when {
        directory.isEmpty() -> path
        path.startsWith("$directory/") -> path.substring(directory.length + 1)
        else -> null
    }

    private fun rules(directory: String): AttributeFileRules =
        rulesByDirectory.getOrPut(directory) { loadRules(directory) }

    private fun loadRules(directory: String): AttributeFileRules {
        val path = if (directory.isEmpty()) {
            ATTRIBUTES_FILE
        } else {
            "$directory/$ATTRIBUTES_FILE"
        }
        val bytes = when {
            attributeOverrides == null -> readWorkTreeFile(path) ?: return AttributeFileRules.EMPTY
            fallbackToWorkTree ->
                readWorkTreeFile(path) ?: attributeOverrides[path] ?: return AttributeFileRules.EMPTY
            else -> attributeOverrides[path] ?: return AttributeFileRules.EMPTY
        }
        return parseRules(bytes)
    }

    /**
     * Reads `$GIT_DIR/info/attributes`. A missing or unreadable file means no
     * repository-specific attributes, matching Git.
     */
    private fun loadInfoRules(): AttributeFileRules {
        val store = gitDir ?: return AttributeFileRules.EMPTY
        val bytes = try {
            store.read(INFO_ATTRIBUTES)
        } catch (_: NoSuchFileException) {
            return AttributeFileRules.EMPTY
        } catch (_: IllegalArgumentException) {
            return AttributeFileRules.EMPTY
        } catch (_: Exception) {
            return AttributeFileRules.EMPTY
        }
        return parseRules(bytes)
    }

    private fun parseRules(bytes: ByteArray): AttributeFileRules {
        val text = bytes.decodeToString()
        val rules = ArrayList<AttributeRule>()
        val unsupportedMacros = ArrayList<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trimEnd('\r').trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            // Negative patterns are forbidden in attributes files. Git ignores
            // them; a leading escaped `!` is an ordinary character.
            if (line.startsWith("!")) continue
            // `[attr]name ...` defines a macro. kGit does not expand custom
            // macros, and must never compile the definition line as a pattern
            // that could match unrelated paths.
            if (line.startsWith("[attr]")) {
                val fields = splitFields(line)
                unsupportedMacros.add(fields.first().removePrefix("[attr]"))
                continue
            }
            val fields = splitFields(line)
            if (fields.isEmpty()) continue
            val pattern = AttributePattern.compile(fields.first()) ?: continue
            var textState: TextState? = null
            var eolAssigned = false
            var eol: LineEnding? = null
            var diffAssigned = false
            var diffDisabled: Boolean? = null
            var mergeAssigned = false
            var mergeDisabled: Boolean? = null
            var identAssigned = false
            var ident: Boolean? = null
            var filterAssigned = false
            var filter: String? = null
            var encodingAssigned = false
            var encoding: String? = null
            for (field in fields.drop(1)) {
                when {
                    field == "binary" -> {
                        textState = TextState.BINARY
                        diffAssigned = true
                        diffDisabled = true
                        mergeAssigned = true
                        mergeDisabled = true
                    }
                    field == "-binary" -> {
                        textState = TextState.UNSPECIFIED
                        diffAssigned = true
                        diffDisabled = null
                        mergeAssigned = true
                        mergeDisabled = false
                    }
                    field == "merge" -> {
                        mergeAssigned = true
                        mergeDisabled = false
                    }
                    field == "-merge" || field == "!merge" -> {
                        mergeAssigned = true
                        mergeDisabled = true
                    }
                    field.startsWith("merge=") -> {
                        mergeAssigned = true
                        mergeDisabled = field.substring("merge=".length) == "binary"
                    }
                    field == "filter" -> {
                        filterAssigned = true
                        filter = ""
                    }
                    field == "-filter" || field == "!filter" -> {
                        filterAssigned = true
                        filter = null
                    }
                    field.startsWith("filter=") -> {
                        filterAssigned = true
                        filter = field.substring("filter=".length)
                    }
                    field == "working-tree-encoding" -> {
                        encodingAssigned = true
                        encoding = ""
                    }
                    field == "-working-tree-encoding" || field == "!working-tree-encoding" -> {
                        encodingAssigned = true
                        encoding = null
                    }
                    field.startsWith("working-tree-encoding=") -> {
                        encodingAssigned = true
                        encoding = field.substring("working-tree-encoding=".length)
                    }
                    field == "ident" || field.startsWith("ident=") -> {
                        identAssigned = true
                        ident = true
                    }
                    field == "-ident" || field == "!ident" -> {
                        identAssigned = true
                        ident = false
                    }
                    field == "diff" -> {
                        diffAssigned = true
                        diffDisabled = false
                    }
                    field == "-diff" -> {
                        diffAssigned = true
                        diffDisabled = true
                    }
                    field == "!diff" -> {
                        diffAssigned = true
                        diffDisabled = null
                    }
                    field == "text" -> textState = TextState.TEXT
                    field == "-text" -> textState = TextState.BINARY
                    field == "!text" -> textState = TextState.UNSPECIFIED
                    field.startsWith("text=") -> {
                        textState = if (field.substring("text=".length) == "auto") {
                            TextState.AUTO
                        } else {
                            // Git treats every other explicit value as "set".
                            TextState.TEXT
                        }
                    }
                    field == "eol" -> {
                        eolAssigned = true
                        eol = null
                    }
                    field == "-eol" || field == "!eol" -> {
                        eolAssigned = true
                        eol = null
                    }
                    field.startsWith("eol=") -> {
                        eolAssigned = true
                        eol = when (field.substring("eol=".length).lowercase()) {
                            "lf" -> LineEnding.LF
                            "crlf" -> LineEnding.CRLF
                            else -> null
                        }
                    }
                }
            }
            if (textState == null && !eolAssigned && !diffAssigned &&
                !mergeAssigned && !identAssigned && !filterAssigned && !encodingAssigned
            ) {
                continue
            }
            rules.add(
                AttributeRule(
                    pattern = pattern,
                    text = textState,
                    eolAssigned = eolAssigned,
                    eol = eol,
                    diffAssigned = diffAssigned,
                    diffDisabled = diffDisabled,
                    mergeAssigned = mergeAssigned,
                    mergeDisabled = mergeDisabled,
                    identAssigned = identAssigned,
                    ident = ident,
                    filterAssigned = filterAssigned,
                    filter = filter,
                    encodingAssigned = encodingAssigned,
                    encoding = encoding
                )
            )
        }
        return AttributeFileRules(rules, unsupportedMacros)
    }

    private fun readWorkTreeFile(path: String): ByteArray? = try {
        workTree.read(path)
    } catch (_: NoSuchFileException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: Exception) {
        null
    }

    /**
     * Splits a pattern and its attributes on unescaped whitespace. Backslash
     * escapes are preserved so the pattern compiler can interpret them.
     */
    private fun splitFields(line: String): List<String> {
        val result = ArrayList<String>()
        val field = StringBuilder()
        var index = 0
        while (index < line.length) {
            val character = line[index]
            when {
                character == '\\' && index + 1 < line.length -> {
                    field.append(character).append(line[index + 1])
                    index += 2
                }
                character.isWhitespace() -> {
                    if (field.isNotEmpty()) {
                        result.add(field.toString())
                        field.clear()
                    }
                    index++
                }
                else -> {
                    field.append(character)
                    index++
                }
            }
        }
        if (field.isNotEmpty()) result.add(field.toString())
        return result
    }

    private enum class TextState {
        UNSPECIFIED,
        TEXT,
        BINARY,
        AUTO
    }

    private class AttributeRule(
        val pattern: AttributePattern,
        val text: TextState?,
        val eolAssigned: Boolean,
        val eol: LineEnding?,
        val diffAssigned: Boolean,
        val diffDisabled: Boolean?,
        val mergeAssigned: Boolean,
        val mergeDisabled: Boolean?,
        val identAssigned: Boolean,
        val ident: Boolean?,
        val filterAssigned: Boolean,
        val filter: String?,
        val encodingAssigned: Boolean,
        val encoding: String?
    )

    private class AttributeFileRules(
        val rules: List<AttributeRule>,
        val unsupportedMacros: List<String>
    ) {
        companion object {
            val EMPTY = AttributeFileRules(emptyList(), emptyList())
        }
    }

    private companion object {
        const val ATTRIBUTES_FILE = ".gitattributes"
        const val INFO_ATTRIBUTES = "info/attributes"
        const val BINARY_CHECK_LIMIT = 8000

        fun isBinary(data: ByteArray): Boolean {
            val limit = minOf(data.size, BINARY_CHECK_LIMIT)
            for (index in 0 until limit) {
                if (data[index] == 0.toByte()) return true
            }
            return false
        }

        fun crlfToLf(data: ByteArray): ByteArray {
            var removed = 0
            for (index in 0 until data.size - 1) {
                if (data[index] == '\r'.code.toByte() &&
                    data[index + 1] == '\n'.code.toByte()
                ) {
                    removed++
                }
            }
            if (removed == 0) return data
            val result = ByteArray(data.size - removed)
            var target = 0
            var index = 0
            while (index < data.size) {
                val byte = data[index]
                if (byte == '\r'.code.toByte() &&
                    index + 1 < data.size &&
                    data[index + 1] == '\n'.code.toByte()
                ) {
                    index++
                    continue
                }
                result[target++] = byte
                index++
            }
            return result
        }

        fun lfToCrlf(data: ByteArray): ByteArray {
            var added = 0
            for (index in data.indices) {
                if (data[index] == '\n'.code.toByte() &&
                    (index == 0 || data[index - 1] != '\r'.code.toByte())
                ) {
                    added++
                }
            }
            if (added == 0) return data
            val result = ByteArray(data.size + added)
            var target = 0
            for (index in data.indices) {
                val byte = data[index]
                if (byte == '\n'.code.toByte() &&
                    (index == 0 || data[index - 1] != '\r'.code.toByte())
                ) {
                    result[target++] = '\r'.code.toByte()
                }
                result[target++] = byte
            }
            return result
        }
    }
}

/**
 * One gitattributes pattern compiled to an anchored regular expression.
 *
 * Matching is done against the path relative to the directory that contains
 * the attributes file. Patterns without a slash are matched against the file
 * name at any depth; patterns with a slash are anchored at that directory.
 */
internal class AttributePattern private constructor(
    private val regex: Regex?
) {
    fun matches(path: String): Boolean = regex?.matches(path) == true

    companion object {
        /** Returns `null` for a pattern that can never match a file. */
        fun compile(raw: String): AttributePattern? {
            if (raw.isEmpty()) return null
            if (raw.endsWith("/")) {
                // Directory-only patterns do not match files recursively in
                // Git attributes files.
                return null
            }

            val leadingSlash = raw.startsWith("/")
            var index = if (leadingSlash) 1 else 0
            val body = raw.substring(index)
            if (body.isEmpty()) return null
            val anchored = leadingSlash || body.contains('/')

            val regex = StringBuilder("^")
            if (!anchored) regex.append("(?:.*/)?")
            while (index < raw.length) {
                when (val character = raw[index]) {
                    '\\' -> {
                        if (index + 1 < raw.length) {
                            appendLiteral(regex, raw[index + 1])
                            index += 2
                        } else {
                            appendLiteral(regex, '\\')
                            index++
                        }
                    }
                    '*' -> {
                        var end = index
                        while (end < raw.length && raw[end] == '*') end++
                        val componentStart = index == 0 || raw[index - 1] == '/'
                        if (end - index >= 2 && componentStart &&
                            end < raw.length && raw[end] == '/'
                        ) {
                            // `**/` matches zero or more leading directories.
                            regex.append("(?:.*/)?")
                            end++
                        } else if (end - index >= 2 && componentStart && end == raw.length) {
                            // A trailing `/**` matches everything below.
                            regex.append(".*")
                        } else {
                            // Other consecutive asterisks behave like one `*`.
                            regex.append("[^/]*")
                        }
                        index = end
                    }
                    '?' -> {
                        regex.append("[^/]")
                        index++
                    }
                    '[' -> {
                        val translated = translateClass(raw, index)
                        if (translated == null) {
                            appendLiteral(regex, '[')
                            index++
                        } else {
                            regex.append('[').append(translated.first).append(']')
                            index = translated.second
                        }
                    }
                    else -> {
                        appendLiteral(regex, character)
                        index++
                    }
                }
            }
            regex.append('$')
            return try {
                AttributePattern(Regex(regex.toString()))
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** Returns the class body and the index after the closing `]`. */
        private fun translateClass(pattern: String, start: Int): Pair<String, Int>? {
            var index = start + 1
            if (index >= pattern.length) return null
            val result = StringBuilder()
            if (pattern[index] == '!' || pattern[index] == '^') {
                result.append('^')
                index++
            }
            var first = true
            while (index < pattern.length) {
                val character = pattern[index]
                if (character == ']' && !first) {
                    return result.toString() to (index + 1)
                }
                if (character == '\\' && index + 1 < pattern.length) {
                    appendClassCharacter(result, pattern[index + 1])
                    index += 2
                } else {
                    if (character == ']' && first) result.append('\\')
                    if (character == '\\' || character == '[' || character == '^') {
                        result.append('\\')
                    }
                    result.append(character)
                    index++
                }
                first = false
            }
            return null
        }

        private fun appendClassCharacter(result: StringBuilder, character: Char) {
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
}
