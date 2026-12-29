package org.kgit.core.storage

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.FileTooLargeException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.ObjectTooLargeException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.objects.GitObject
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.pack.PackFile
import org.kgit.core.pack.PackRegistry
import org.kgit.core.pack.PackResolveContext
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.Sha1
import org.kgit.core.util.Zlib

/**
 * One object directory that can contain loose objects and packs.
 *
 * The primary directory is `objects` inside the repository's [FileStore];
 * alternate directories are stores rooted directly at the object directory
 * named by `objects/info/alternates`.
 *
 * @property store filesystem containing the object directory.
 * @property path object directory inside [store], empty for an alternate.
 * @property hostPath host path of the object directory, or `null` when the
 * platform did not expose one.
 */
data class ObjectDirectory(
    val store: FileStore,
    val path: String,
    val hostPath: String? = null
) {
    /** Returns [relative], which is relative to the object directory, inside [store]. */
    internal fun resolve(relative: String): String =
        if (path.isEmpty()) relative else "$path/$relative"

    /**
     * Returns a display path for [relative], which is relative to the object
     * directory. The primary directory keeps its repository-relative form;
     * an alternate is shown through its host path when one is available.
     */
    internal fun display(relative: String): String {
        if (path.isNotEmpty()) return resolve(relative)
        val root = hostPath ?: return relative
        if (relative.isEmpty()) return root
        val separator = if (root.endsWith('/') || root.endsWith('\\')) "" else "/"
        return root + separator + relative
    }
}

/**
 * On-disk storage details for an object.
 *
 * @property diskSize bytes the object occupies in loose storage (the compressed
 * file size) or in its pack entry (the complete packed representation).
 * @property deltaBase immediate delta base when the object is stored as a packed
 * delta, or `null` when it is stored directly or as a loose object.
 */
data class ObjectStorageInfo(
    val diskSize: Long,
    val deltaBase: ObjectId?
)

/**
 * Reads `objects/info/alternates` recursively and opens every reachable
 * alternate object directory.
 *
 * Entries are resolved the way Git resolves them: relative names are relative
 * to the object directory containing the alternates file. Empty lines and
 * lines starting with `#` are ignored. Recursion is bounded so a cycle or a
 * chain of hostile links cannot make repository access loop forever.
 */
internal object AlternateObjectDirectoryResolver {
    private const val ALTERNATES = "info/alternates"
    private const val MAX_DEPTH = 5
    private const val MAX_ALTERNATES_BYTES = 1024L * 1024L

    data class Result(
        val directories: List<ObjectDirectory>,
        val diagnostics: List<String>
    )

    /** The primary object directory (`objects` inside the Git directory). */
    fun primary(gitDir: FileStore): ObjectDirectory {
        val root = gitDir as? RootedFileStore
        val hostPath = root?.rootPath?.let { base ->
            val separator = if (base.endsWith('/') || base.endsWith('\\')) "" else "/"
            "$base${separator}objects"
        }
        return ObjectDirectory(gitDir, "objects", hostPath)
    }

    fun resolve(gitDir: FileStore): Result {
        val root = gitDir as? RootedFileStore
        val primary = primary(gitDir)
        val windows = primary.hostPath?.let(::isWindowsHostPath) == true
        val visited = LinkedHashSet<String>()
        val seenLiterals = LinkedHashSet<String>()
        primary.hostPath?.let { path ->
            normalizeHostPath(path, windows)?.let { visited.add(visitKey(it, windows)) }
            // Remember the canonical spelling too, so an alternate that points
            // back at the primary through a symlink is recognized as a cycle.
            root?.openFileStore(path)?.let { store ->
                (store as? RootedFileStore)?.rootPath?.let {
                    visited.add(visitKey(it, windows))
                }
            }
        }
        val directories = ArrayList<ObjectDirectory>()
        val diagnostics = ArrayList<String>()
        val pending = ArrayDeque<Pair<ObjectDirectory, Int>>()
        pending.addLast(primary to 0)

        // Breadth-first so a directory first seen through a long chain is not
        // rejected at the depth limit when a shorter path to it also exists.
        while (pending.isNotEmpty()) {
            val (directory, depth) = pending.removeFirst()
            val alternatesPath = directory.resolve(ALTERNATES)
            val text = try {
                if (!directory.store.isFile(alternatesPath)) continue
                directory.store.readLimited(alternatesPath, MAX_ALTERNATES_BYTES).decodeToString()
            } catch (exception: NoSuchFileException) {
                continue
            } catch (exception: Exception) {
                diagnostics.add(
                    "cannot read ${directory.display(ALTERNATES)}: ${exception.message}"
                )
                continue
            }

            for ((lineIndex, rawLine) in text.lineSequence().withIndex()) {
                val trimmedLine = rawLine.removeSuffix("\r")
                if (trimmedLine.isEmpty() || trimmedLine.startsWith("#")) continue
                val location = "${directory.display(ALTERNATES)}:${lineIndex + 1}"
                // Git accepts C-style quoted paths in alternates lines, as
                // written by `git clone --shared` when a path contains spaces
                // or other characters that quote_path_fully() escapes.
                val line = if (trimmedLine.startsWith("\"")) {
                    val unquoted = unquoteCStyle(trimmedLine)
                    if (unquoted == null) {
                        diagnostics.add(
                            "ignoring invalid alternate path at $location: $trimmedLine"
                        )
                        continue
                    }
                    unquoted
                } else {
                    trimmedLine
                }
                if ('\u0000' in line) {
                    diagnostics.add("ignoring invalid alternate path at $location")
                    continue
                }
                val base = directory.hostPath
                if (base == null) {
                    diagnostics.add(
                        "cannot resolve the alternate path at $location: " +
                            "the host does not expose a filesystem path"
                    )
                    continue
                }
                val resolved = resolveHostPath(base, line, windows)
                if (resolved == null) {
                    diagnostics.add("ignoring invalid alternate path at $location: $line")
                    continue
                }
                // Skip duplicate literal spellings cheaply, but do not put them
                // in the canonical set: on a host without symlinked temp roots
                // the literal path equals the canonical path.
                if (!seenLiterals.add(visitKey(resolved, windows))) continue
                if (depth >= MAX_DEPTH) {
                    diagnostics.add(
                        "alternate object directory at $location exceeds the maximum " +
                            "depth of $MAX_DEPTH: $resolved"
                    )
                    continue
                }
                val store = root?.openFileStore(resolved)
                if (store == null) {
                    diagnostics.add(
                        "alternate object directory is missing or unreadable: $resolved"
                    )
                    continue
                }
                val canonical = (store as? RootedFileStore)?.rootPath ?: resolved
                if (!visited.add(visitKey(canonical, windows))) continue
                val alternate = ObjectDirectory(store, "", canonical)
                directories.add(alternate)
                pending.addLast(alternate to depth + 1)
            }
        }
        return Result(directories, diagnostics)
    }

    /**
     * Decodes a C-style double-quoted alternates entry the way Git's
     * `unquote_c_style()` does: `\"`, `\\`, `\a`, `\b`, `\f`, `\n`, `\r`,
     * `\t`, `\v` and one to three octal digits. Returns `null` for an
     * unterminated string, an unknown escape, or trailing characters after the
     * closing quote, so a malformed line is ignored instead of misresolved.
     */
    private fun unquoteCStyle(quoted: String): String? {
        val bytes = quoted.encodeToByteArray()
        if (bytes.isEmpty() || bytes[0] != '"'.code.toByte()) return null
        val output = ByteArrayBuilder()
        var index = 1
        while (index < bytes.size) {
            val byte = bytes[index].toInt() and 0xFF
            if (byte == '"'.code) {
                if (index != bytes.lastIndex) return null
                val decoded = output.toByteArray().decodeToString()
                return if ('\u0000' in decoded) null else decoded
            }
            if (byte != '\\'.code) {
                output.writeByte(byte)
                index++
                continue
            }
            index++
            if (index >= bytes.size) return null
            val escape = bytes[index].toInt() and 0xFF
            index++
            val decoded = when (escape) {
                'a'.code -> 0x07
                'b'.code -> 0x08
                'f'.code -> 0x0C
                'n'.code -> 0x0A
                'r'.code -> 0x0D
                't'.code -> 0x09
                'v'.code -> 0x0B
                '\\'.code -> '\\'.code
                '"'.code -> '"'.code
                in '0'.code..'7'.code -> {
                    var value = escape - '0'.code
                    var digits = 1
                    while (digits < 3 && index < bytes.size) {
                        val next = bytes[index].toInt() and 0xFF
                        if (next !in '0'.code..'7'.code) break
                        value = (value shl 3) + (next - '0'.code)
                        index++
                        digits++
                    }
                    value and 0xFF
                }
                else -> return null
            }
            output.writeByte(decoded)
        }
        return null
    }

    private fun resolveHostPath(base: String, entry: String, windows: Boolean): String? {
        val normalizedEntry = if (windows) entry.replace('\\', '/') else entry
        if ('\u0000' in normalizedEntry) return null
        if (isAbsoluteHostPath(normalizedEntry, windows)) return normalizedEntry
        val normalizedBase = if (windows) base.replace('\\', '/') else base
        val separator = if (normalizedBase.endsWith('/')) "" else "/"
        val combined = "$normalizedBase$separator$normalizedEntry"
        // An absolute base lets the host resolve `..` with symlink semantics.
        // A relative base has no trustworthy root, so keep the lexical check
        // that rejects paths escaping it.
        return if (isAbsoluteHostPath(normalizedBase, windows)) {
            combined
        } else {
            normalizeHostPath(combined, windows)
        }
    }

    private fun isAbsoluteHostPath(path: String, windows: Boolean): Boolean {
        if (path.startsWith("/")) return true
        if (!windows) return false
        if (path.length >= 3 && path[0].isLetter() && path[1] == ':' &&
            (path[2] == '/' || path[2] == '\\')
        ) {
            return true
        }
        return path.startsWith("\\\\")
    }

    private fun isWindowsHostPath(path: String): Boolean =
        (path.length >= 3 && path[0].isLetter() && path[1] == ':' &&
            (path[2] == '/' || path[2] == '\\')) ||
            path.startsWith("\\\\") || path.startsWith("//")

    private fun visitKey(path: String, windows: Boolean): String =
        if (windows) path.lowercase() else path

    private fun normalizeHostPath(path: String, windows: Boolean): String? {
        if (path.isEmpty() || '\u0000' in path) return null
        val text = if (windows) path.replace('\\', '/') else path
        val unc = windows && text.startsWith("//")
        val absolute = text.startsWith("/")
        val drive = windows && text.length >= 2 && text[1] == ':' && text[0].isLetter()
        val rootPrefix: String
        val rest: String
        when {
            unc -> {
                rootPrefix = "//"
                rest = text.substring(2)
            }
            absolute -> {
                rootPrefix = "/"
                rest = text.substring(1)
            }
            drive -> {
                rootPrefix = text.substring(0, 2) + "/"
                rest = text.substring(2).removePrefix("/")
            }
            else -> {
                rootPrefix = ""
                rest = text
            }
        }
        val components = ArrayList<String>()
        for (component in rest.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    // Never let `..` pop `server` or `share` from a UNC root.
                    val protectedCount = if (unc) minOf(components.size, 2) else 0
                    if (components.size > protectedCount) {
                        components.removeAt(components.lastIndex)
                    } else if (rootPrefix.isEmpty()) {
                        return null
                    }
                }
                else -> components.add(component)
            }
        }
        return rootPrefix + components.joinToString("/")
    }
}

/**
 * A Git object database backed by loose objects under
 * `<gitDir>/objects/xx/yyyy...` and pack files under `<gitDir>/objects/pack`.
 *
 * Alternate object directories named by `<gitDir>/objects/info/alternates` are
 * read transparently: loose objects, packs, and ref-delta bases may live in any
 * of them. Writes always go to the primary object directory.
 *
 * Reads verify the zlib stream, the header type and size, and re-hash the exact
 * stored bytes, so corruption is reported rather than silently accepted. Loose
 * objects take precedence, but a damaged loose copy does not hide a valid packed
 * copy: [readRaw] falls back to [packRegistry] and reports the loose failure only
 * when no packed copy can be read. Trailing bytes after a loose object's zlib
 * stream are ignored by ordinary reads, as Git does, and rejected by
 * [readRawStrict]. Writes are always loose, compressed with the pure-Kotlin zlib
 * implementation and delegated to [FileStore.write], which is atomic where the
 * platform supports it.
 */
class ObjectDatabase(
    private val gitDir: FileStore,
    /** Largest object payload this database is willing to decompress. */
    val maxObjectSizeBytes: Int = DEFAULT_MAX_OBJECT_SIZE_BYTES,
    /** Largest pack index file this database is willing to read. */
    val maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES,
    /** Maximum delta links, including bases in another pack. */
    val maxDeltaDepth: Int = PackFile.DEFAULT_MAX_DELTA_DEPTH,
    /** Cumulative inflated-byte budget for one cross-pack object resolution. */
    val maxCumulativeDeltaBytes: Long = PackFile.DEFAULT_MAX_CUMULATIVE_DELTA_BYTES
) : ObjectReader, ObjectInserter {
    init {
        require(maxObjectSizeBytes > 0) {
            "maxObjectSizeBytes must be positive, was $maxObjectSizeBytes"
        }
        require(maxIndexSizeBytes >= 0) {
            "maxIndexSizeBytes must not be negative: $maxIndexSizeBytes"
        }
        require(maxDeltaDepth >= 0) {
            "maxDeltaDepth must not be negative: $maxDeltaDepth"
        }
        require(maxCumulativeDeltaBytes >= 0) {
            "maxCumulativeDeltaBytes must not be negative: $maxCumulativeDeltaBytes"
        }
    }

    private val alternates: AlternateObjectDirectoryResolver.Result =
        AlternateObjectDirectoryResolver.resolve(gitDir)

    /** Every object directory consulted, primary first and alternates in order. */
    val objectDirectories: List<ObjectDirectory> =
        listOf(AlternateObjectDirectoryResolver.primary(gitDir)) + alternates.directories

    /** Alternate object directories named by `objects/info/alternates`, recursively. */
    val alternateObjectDirectories: List<ObjectDirectory> get() = alternates.directories

    /** Non-fatal problems encountered while loading alternate object directories. */
    val alternateDiagnostics: List<String> get() = alternates.diagnostics

    /** Reader for `.pack`/`.idx` pairs under the primary and alternate object directories. */
    val packRegistry: PackRegistry = PackRegistry(
        gitDir = gitDir,
        alternateObjectDirectories = alternates.directories,
        maxObjectSizeBytes = maxObjectSizeBytes,
        maxIndexSizeBytes = maxIndexSizeBytes,
        maxDeltaDepth = maxDeltaDepth,
        maxCumulativeDeltaBytes = maxCumulativeDeltaBytes
    )

    // A zlib stream can exceed its payload even with the stored-block fallback:
    // every 64 KiB block costs a five-byte header, plus the two-byte zlib header
    // and four-byte Adler-32 trailer. Keep the historical 64 KiB slack as well so
    // streams produced by other zlib implementations remain readable.
    private val maxCompressedSizeBytes: Long = maxOf(
        maxObjectSizeBytes.toLong() +
            maxOf(64L * 1024, maxObjectSizeBytes.toLong() / 1000),
        Zlib.maxDeflatedSize(maxObjectSizeBytes.toLong() + MAX_HEADER_BYTES)
    )

    /**
     * Returns true when a loose file or a readable pack contains [id].
     *
     * The loose check is deliberately a cheap existence test. A damaged loose
     * file is still reported as present, while [readRaw] falls back to a valid
     * packed copy when one exists.
     */
    override fun has(id: ObjectId): Boolean =
        id == EMPTY_TREE_ID ||
            objectDirectories.any { it.store.isFile(it.resolve(looseName(id))) } ||
            packRegistry.has(id)

    /**
     * Reads [id], preferring a readable loose object and falling back to a
     * packed copy when the loose file is damaged.
     *
     * When neither storage location can provide the object, the original loose
     * object failure is reported rather than a bare "missing object" error.
     */
    override fun readRaw(id: ObjectId): RawObject {
        // Git treats the canonical empty tree as always present, even when no
        // loose/packed copy exists. Several writers (including Git itself for
        // an empty commit) omit the object.
        if (id == EMPTY_TREE_ID) return RawObject(id, ObjectType.TREE, ByteArray(0))
        var looseFailure: CorruptObjectException? = null
        try {
            readLooseRawOrNull(id)?.let { return it }
        } catch (exception: CorruptObjectException) {
            looseFailure = exception
        }
        try {
            return packRegistry.readRaw(id) { baseId -> readLooseRawOrNullForFallback(baseId) }
        } catch (exception: NoSuchObjectException) {
            looseFailure?.let { throw it }
            throw exception
        }
    }

    /**
     * Reads [id] with the strict checks used by verification commands.
     *
     * Unlike [readRaw], a loose object followed by bytes after its zlib stream is
     * rejected, and packed entries must match their index CRC-32. Loose objects
     * still take precedence, so a corrupt loose copy is reported even when an
     * equivalent packed copy exists. This is a strict read of the copy selected
     * by the normal precedence rules; a repository-wide check must additionally
     * walk every loose directory and pack independently.
     *
     * @throws CorruptObjectException for a damaged loose object.
     * @throws CorruptPackException for a damaged pack, an entry CRC mismatch, or
     * a pack that cannot be opened.
     */
    fun readRawStrict(id: ObjectId): RawObject {
        if (id == EMPTY_TREE_ID) return RawObject(id, ObjectType.TREE, ByteArray(0))
        for (directory in objectDirectories) {
            val path = directory.resolve(looseName(id))
            if (directory.store.isFile(path)) {
                return readLooseRaw(directory.store, path, id, strict = true)
            }
        }
        val packs = packRegistry.strictPacks()
        return readPackedStrict(
            id = id,
            packs = packs,
            context = PackResolveContext(maxDeltaDepth, maxCumulativeDeltaBytes)
        )
    }

    /**
     * Returns the loose object [id], or `null` when no loose file exists.
     *
     * This is also the loose-object resolver for ref-delta bases in packs. It
     * deliberately does not consult packs so the pack registry remains the only
     * place that coordinates cross-pack resolution and cycle detection.
     */
    private fun readLooseRawOrNull(id: ObjectId): RawObject? {
        for (directory in objectDirectories) {
            val path = directory.resolve(looseName(id))
            if (directory.store.isFile(path)) {
                return readLooseRaw(directory.store, path, id, strict = false)
            }
        }
        return null
    }

    /**
     * Loose resolver used while falling back to a packed copy. A corrupt loose
     * object returns `null` so [PackRegistry] can finish searching packs and
     * report the absence that lets [readRaw] rethrow the loose failure.
     */
    private fun readLooseRawOrNullForFallback(id: ObjectId): RawObject? = try {
        readLooseRawOrNull(id)
    } catch (_: CorruptObjectException) {
        null
    }

    private fun readPackedStrict(
        id: ObjectId,
        packs: List<PackFile>,
        context: PackResolveContext
    ): RawObject {
        for (pack in packs) {
            if (!pack.has(id)) continue
            return pack.readRawStrict(id, context) { baseId ->
                readStrictBase(baseId, packs, context)
            }
        }
        throw NoSuchObjectException(id)
    }

    private fun readStrictBase(
        id: ObjectId,
        packs: List<PackFile>,
        context: PackResolveContext
    ): RawObject? {
        for (directory in objectDirectories) {
            val path = directory.resolve(looseName(id))
            if (directory.store.isFile(path)) {
                return readLooseRaw(directory.store, path, id, strict = true)
            }
        }
        for (pack in packs) {
            if (!pack.has(id)) continue
            return pack.readRawStrict(id, context) { baseId ->
                readStrictBase(baseId, packs, context)
            }
        }
        return null
    }

    private fun readLooseRaw(
        store: FileStore,
        path: String,
        id: ObjectId,
        strict: Boolean
    ): RawObject {
        if (!store.isFile(path)) throw NoSuchObjectException(id)

        // readLimited opens the file once and stops at the bound, so a file that
        // grows between a stat and a read cannot force a larger allocation.
        val compressed = try {
            store.readLimited(path, maxCompressedSizeBytes)
        } catch (exception: NoSuchFileException) {
            throw NoSuchObjectException(id)
        } catch (exception: FileTooLargeException) {
            throw CorruptObjectException(
                "object ${id.name()} is too large: ${exception.size} compressed bytes " +
                    "(limit $maxCompressedSizeBytes)",
                exception
            )
        }

        val maxInflatedSize = if (maxObjectSizeBytes > Int.MAX_VALUE - MAX_HEADER_BYTES) { // mutflow:ignore removing the overflow guard can make inflation unbounded
            Int.MAX_VALUE
        } else {
            maxObjectSizeBytes + MAX_HEADER_BYTES
        }
        val inflated = try {
            Zlib.inflate(compressed, 0, compressed.size, maxInflatedSize)
        } catch (exception: Exception) {
            throw CorruptObjectException(
                "object ${id.name()} has an invalid or oversized zlib stream: ${exception.message}",
                exception
            )
        }
        if (strict && inflated.bytesConsumed != compressed.size) {
            throw CorruptObjectException(
                "object ${id.name()} has ${compressed.size - inflated.bytesConsumed} " +
                    "trailing byte(s) after its zlib stream"
            )
        }
        val data = inflated.data

        // The header is `<type> <size>\0`; bound the scan so a declaration like
        // a multi-gigabyte size cannot make us allocate based on its text.
        val headerScanLimit = minOf(data.size, MAX_HEADER_BYTES)
        var nul = -1
        var index = 0
        while (index < headerScanLimit) {
            if (data[index].toInt() == 0) {
                nul = index
                break
            }
            index++
        }
        if (nul <= 0) {
            throw CorruptObjectException(
                "object ${id.name()} has no valid header terminator within $MAX_HEADER_BYTES bytes"
            )
        }
        val headerBytes = data.copyOfRange(0, nul)
        val header = try {
            headerBytes.decodeToString(throwOnInvalidSequence = true)
        } catch (exception: Exception) {
            throw CorruptObjectException("object ${id.name()} has a non-UTF-8 header", exception)
        }

        val space = header.indexOf(' ')
        if (space <= 0 || header.indexOf(' ', space + 1) >= 0) {
            throw CorruptObjectException("object ${id.name()} has a malformed header: $header")
        }
        val typeText = header.substring(0, space)
        val sizeText = header.substring(space + 1)
        val type = try {
            ObjectType.fromString(typeText)
        } catch (exception: IllegalArgumentException) {
            throw CorruptObjectException(
                "object ${id.name()} has unknown type '$typeText'",
                exception
            )
        }
        if (sizeText.isEmpty() || sizeText.any { it !in '0'..'9' }) {
            throw CorruptObjectException("object ${id.name()} has an invalid size: '$sizeText'")
        }
        if (sizeText.length > 1 && sizeText[0] == '0') {
            throw CorruptObjectException("object ${id.name()} has a non-canonical size: '$sizeText'")
        }
        val declaredSize = sizeText.toLongOrNull()
            ?: throw CorruptObjectException("object ${id.name()} has an invalid size: '$sizeText'")
        if (declaredSize > maxObjectSizeBytes) {
            throw CorruptObjectException(
                "object ${id.name()} declares $declaredSize bytes, exceeding the limit of " +
                    "$maxObjectSizeBytes"
            )
        }

        val payload = data.copyOfRange(nul + 1, data.size)
        if (declaredSize != payload.size.toLong()) {
            throw CorruptObjectException(
                "object ${id.name()} declares $declaredSize bytes but contains ${payload.size}"
            )
        }

        val actualId = ObjectId(Sha1.digest(data.copyOfRange(0, nul + 1), payload))
        if (actualId != id) {
            throw CorruptObjectException(
                "object ${id.name()} hashes to ${actualId.name()} (corrupt object)"
            )
        }
        return RawObject(id, type, payload)
    }

    override fun read(id: ObjectId): GitObject {
        val raw = readRaw(id)
        return try {
            GitObjectCodec.decode(raw.type, raw.data)
        } catch (exception: IllegalArgumentException) {
            throw CorruptObjectException(
                "object ${id.name()} has a malformed ${raw.type.label} payload: ${exception.message}",
                exception
            )
        }
    }

    override fun insert(obj: GitObject): ObjectId = insert(obj.type, obj.encode())

    override fun insert(type: ObjectType, data: ByteArray): ObjectId {
        if (data.size > maxObjectSizeBytes) {
            throw ObjectTooLargeException(
                maxObjectSizeBytes,
                "object size ${data.size} bytes exceeds the maximum of " +
                    "$maxObjectSizeBytes bytes"
            )
        }
        val header = "${type.label} ${data.size}\u0000".encodeToByteArray()
        val id = ObjectId(Sha1.digest(header, data))
        // Git allows the same object in several storage locations, but an
        // existing loose file is only a reason to skip the write when it is
        // actually readable. A damaged loose copy must be replaced, just as
        // `git hash-object -w` repairs one, so that fsck sees a valid object.
        val primary = objectDirectories.first()
        val primaryPath = primary.resolve(looseName(id))
        val primaryExists = primary.store.isFile(primaryPath)
        val primaryValid = primaryExists && isLooseReadable(primary, id)
        val alreadyStored = when {
            primaryValid -> true
            primaryExists -> false
            else -> hasValidLooseCopyElsewhere(id) || packHas(id)
        }
        if (!alreadyStored) {
            val compressed = Zlib.deflate(header + data)
            gitDir.write(pathOf(id), compressed)
        }
        return id
    }

    /** Returns true when the loose file in [directory] is a valid object. */
    private fun isLooseReadable(directory: ObjectDirectory, id: ObjectId): Boolean {
        val path = directory.resolve(looseName(id))
        if (!directory.store.isFile(path)) return false
        return try {
            readLooseRaw(directory.store, path, id, strict = true)
            true
        } catch (_: CorruptObjectException) {
            false
        } catch (_: NoSuchObjectException) {
            false
        }
    }

    private fun hasValidLooseCopyElsewhere(id: ObjectId): Boolean =
        objectDirectories.drop(1).any { isLooseReadable(it, id) }

    /**
     * A damaged pack must not block writes. If the object cannot be found in
     * readable storage, writing a loose copy is always safe.
     */
    private fun packHas(id: ObjectId): Boolean = try {
        packRegistry.has(id)
    } catch (_: CorruptPackException) {
        false
    }

    override fun flush() {
        // Loose objects are written synchronously by insert().
    }

    override fun resolveAbbrev(prefix: String): List<ObjectId> {
        require(prefix.length in 4..ObjectId.HEX_CHARS) {
            "object id prefix must be 4..${ObjectId.HEX_CHARS} characters, was ${prefix.length}"
        }
        require(prefix.all { isHexChar(it) }) { "invalid object id prefix: $prefix" }

        val lower = prefix.lowercase()
        if (lower.length == ObjectId.HEX_CHARS) {
            val id = ObjectId.fromString(lower)
            return if (has(id)) listOf(id) else emptyList()
        }

        val matches = linkedSetOf<String>()
        val prefixDirectory = lower.substring(0, 2)
        val rest = lower.substring(2)
        for (objectDirectory in objectDirectories) {
            val directory = objectDirectory.resolve(prefixDirectory)
            if (!objectDirectory.store.isDirectory(directory)) continue
            for (info in objectDirectory.store.list(directory)) {
                if (info.isDirectory) continue
                val name = info.name
                if (name.length != ObjectId.HEX_CHARS - 2) continue
                if (!name.all { isHexChar(it) }) continue
                if (!name.lowercase().startsWith(rest)) continue
                matches.add(prefixDirectory + name.lowercase())
            }
        }
        for (id in packRegistry.resolveAbbrev(lower)) {
            matches.add(id.name())
        }
        return matches.map { ObjectId.fromString(it) }.sortedBy { it.name() }
    }

    /**
     * Returns every object id present in loose storage or in a readable pack,
     * sorted ascending and without duplicates.
     *
     * The primary object directory and every alternate directory reachable
     * through `objects/info/alternates` are scanned. Damaged pack indexes are
     * skipped, consistent with [has] and [readRaw]. Only names that form a
     * complete 40-character object id are included, so temporary files under
     * `objects/xx` are ignored.
     */
    fun allObjectIds(): List<ObjectId> {
        val ids = LinkedHashSet<ObjectId>()
        for (directory in objectDirectories) {
            val root = directory.resolve("")
            if (!directory.store.isDirectory(root)) continue
            for (prefix in directory.store.list(root)) {
                if (!prefix.isDirectory) continue
                if (prefix.name.length != 2 || !prefix.name.all(::isHexChar)) continue
                val prefixPath = if (root.isEmpty()) prefix.name else "$root/${prefix.name}"
                if (!directory.store.isDirectory(prefixPath)) continue
                for (entry in directory.store.list(prefixPath)) {
                    if (entry.isDirectory) continue
                    if (entry.name.length != ObjectId.HEX_CHARS - 2) continue
                    val id = ObjectId.fromHexOrNull(prefix.name + entry.name) ?: continue
                    ids.add(id)
                }
            }
        }
        for (id in packRegistry.allObjectIds()) ids.add(id)
        return ids.sortedBy { it.name() }
    }

    /**
     * Returns on-disk size and delta-base metadata for [id], or `null` when the
     * object is absent from both loose storage and readable packs.
     *
     * Loose objects take precedence, matching [readRaw]. A loose object's
     * [ObjectStorageInfo.deltaBase] is always `null`; a packed delta reports its
     * immediate base.
     */
    fun storageInfo(id: ObjectId): ObjectStorageInfo? {
        for (directory in objectDirectories) {
            val path = directory.resolve(looseName(id))
            if (directory.store.isFile(path)) {
                return ObjectStorageInfo(diskSize = directory.store.size(path), deltaBase = null)
            }
        }
        val packed = packRegistry.objectStorage(id) ?: return null
        return ObjectStorageInfo(
            diskSize = packed.compressedSize,
            deltaBase = packed.deltaBaseId
        )
    }

    /** Returns the object's path inside one object directory (`xx/yyyy...`). */
    private fun looseName(id: ObjectId): String {
        val name = id.name()
        return "${name.substring(0, 2)}/${name.substring(2)}"
    }

    /** Returns the primary loose path (`objects/xx/yyyy...`). */
    private fun pathOf(id: ObjectId): String = "objects/${looseName(id)}"

    private fun isHexChar(character: Char): Boolean =
        character in '0'..'9' || character in 'a'..'f' || character in 'A'..'F'

    companion object {
        /** Git's canonical empty tree id, synthesized when not stored. */
        val EMPTY_TREE_ID: ObjectId =
            ObjectId.fromString("4b825dc642cb6eb9a060e54bf8d69288fbee4904")

        /** 256 MiB: large enough for ordinary history, small enough to bound memory. */
        const val DEFAULT_MAX_OBJECT_SIZE_BYTES: Int = 256 * 1024 * 1024

        private const val MAX_HEADER_BYTES: Int = 64
    }
}
