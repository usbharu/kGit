package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.fs.FileStore
import org.kgit.core.pack.PackFile
import org.kgit.core.pack.PackIndex

/** One valid loose object file below `objects/xx/yyyy...`. */
internal data class LooseObjectFile(
    val id: ObjectId,
    val path: String,
    val size: Long
)

/** An `<basename>.idx`/`<basename>.pack` pair that can be read as one pack. */
internal data class PackFilePair(
    val indexPath: String,
    val packPath: String,
    val index: PackIndex,
    val indexSize: Long,
    val packSize: Long
)

/** A file below the object database that is not a recognized object or pack. */
internal data class GarbageObjectFile(
    val path: String,
    val size: Long
)

/** Result of scanning the on-disk object store without reading object payloads. */
internal data class ObjectStorageSnapshot(
    val loose: List<LooseObjectFile>,
    val packs: List<PackFilePair>,
    val garbage: List<GarbageObjectFile>
)

/**
 * Enumerates loose objects, pack/index pairs and garbage files under a Git
 * directory's `objects` tree. This is shared by `gc` and `count-objects` so both
 * commands classify storage the same way.
 */
internal object ObjectStorageScan {
    private const val OBJECTS = "objects"
    private const val PACK_DIRECTORY = "objects/pack"
    private const val HEX = "0123456789abcdefABCDEF"

    fun scan(
        store: FileStore,
        maxIndexSizeBytes: Long = PackFile.DEFAULT_MAX_INDEX_SIZE_BYTES
    ): ObjectStorageSnapshot {
        val loose = ArrayList<LooseObjectFile>()
        val garbage = ArrayList<GarbageObjectFile>()

        if (store.isDirectory(OBJECTS)) {
            for (child in store.list(OBJECTS)) {
                if (!child.isDirectory) continue
                if (!isLoosePrefix(child.name)) continue
                val directory = "$OBJECTS/${child.name}"
                for (entry in store.list(directory)) {
                    if (entry.isDirectory) continue
                    val path = "$directory/${entry.name}"
                    val id = looseId(child.name, entry.name)
                    if (id == null) {
                        garbage.add(GarbageObjectFile(path, entry.size))
                    } else {
                        loose.add(LooseObjectFile(id, path, entry.size))
                    }
                }
            }
        }

        val packs = scanPacks(store, garbage, maxIndexSizeBytes).sortedBy { it.indexPath }
        loose.sortWith(compareBy<LooseObjectFile> { it.id.name() }.thenBy { it.path })
        garbage.sortBy { it.path }
        return ObjectStorageSnapshot(loose, packs, garbage)
    }

    /** Returns the path Git uses for the loose object [id]. */
    fun loosePath(id: ObjectId): String {
        val name = id.name()
        return "$OBJECTS/${name.substring(0, 2)}/${name.substring(2)}"
    }

    private fun scanPacks(
        store: FileStore,
        garbage: MutableList<GarbageObjectFile>,
        maxIndexSizeBytes: Long
    ): List<PackFilePair> {
        if (!store.isDirectory(PACK_DIRECTORY)) return emptyList()
        val entries = store.list(PACK_DIRECTORY)
        val byName = entries.associateBy { it.name }
        val pairs = ArrayList<PackFilePair>()
        for (entry in entries) {
            if (entry.isDirectory) continue
            val name = entry.name
            if (isMultiPackIndexFile(name)) continue
            val parsed = parsePackFileName(name)
            if (parsed == null) {
                garbage.add(GarbageObjectFile("$PACK_DIRECTORY/$name", entry.size))
                continue
            }
            val indexEntry = byName["${parsed.base}.idx"]
            val packEntry = byName["${parsed.base}.pack"]
            val hasPair = indexEntry != null && !indexEntry.isDirectory &&
                packEntry != null && !packEntry.isDirectory
            if (!hasPair) {
                garbage.add(GarbageObjectFile("$PACK_DIRECTORY/$name", entry.size))
                continue
            }
            if (parsed.extension != "idx") continue
            val indexPath = "$PACK_DIRECTORY/$name"
            val index = PackIndex.parse(
                store.readLimited(indexPath, maxIndexSizeBytes)
            )
            pairs.add(
                PackFilePair(
                    indexPath = indexPath,
                    packPath = "$PACK_DIRECTORY/${parsed.base}.pack",
                    index = index,
                    indexSize = entry.size,
                    packSize = requireNotNull(packEntry).size
                )
            )
        }
        return pairs
    }

    private fun looseId(prefix: String, name: String): ObjectId? {
        if (name.length != ObjectId.HEX_CHARS - 2) return null
        if (!name.all { it in HEX }) return null
        return ObjectId.fromHexOrNull(prefix.lowercase() + name.lowercase())
    }

    private fun isLoosePrefix(name: String): Boolean =
        name.length == 2 && name.all { it in HEX }

    private fun isMultiPackIndexFile(name: String): Boolean {
        if (name == "multi-pack-index") return true
        if (!name.startsWith("multi-pack-index-")) return false
        val rest = name.removePrefix("multi-pack-index-")
        val extension = rest.substringAfterLast('.', "")
        if (extension !in MULTI_PACK_INDEX_EXTENSIONS) return false
        val hash = rest.substringBeforeLast('.')
        return hash.length == ObjectId.HEX_CHARS && hash.all { it in HEX }
    }

    private data class PackFileName(val base: String, val extension: String)

    /**
     * Splits any pack-related file name into its basename and extension.
     *
     * Git does not require `pack-<hash>` names for local packs, so neither does
     * kGit: `custom.idx` and `custom.pack` form a valid pair. Files whose
     * extension is not pack-related are garbage.
     */
    private fun parsePackFileName(name: String): PackFileName? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return null
        val base = name.substring(0, dot)
        val extension = name.substring(dot + 1)
        if (extension !in PACK_EXTENSIONS) return null
        return PackFileName(base, extension)
    }

    private val PACK_EXTENSIONS = setOf(
        "pack", "idx", "rev", "bitmap", "keep", "mtimes", "promisor"
    )

    /** Auxiliary multi-pack-index files; none of them is a pack. */
    private val MULTI_PACK_INDEX_EXTENSIONS = setOf(
        "bitmap", "rev", "mtimes", "midx"
    )
}
