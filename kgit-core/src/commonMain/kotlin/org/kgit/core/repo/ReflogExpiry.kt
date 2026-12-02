package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.fs.FileStore
import org.kgit.core.revwalk.MergeBase

/** Observable result of expiring reflog entries during `gc`. */
data class ReflogExpiryResult(
    val expiredEntries: Int,
    val rewrittenReflogs: Int,
    val warnings: List<String> = emptyList()
)

/**
 * Applies Git's `gc.reflogExpire` / `gc.reflogExpireUnreachable` rules.
 *
 * Entries whose new commit is reachable from the ref's current tip use
 * `gc.reflogExpire` (default 90 days); the other entries use
 * `gc.reflogExpireUnreachable` (default 30 days). Expired reflog files are
 * truncated, not deleted, matching Git.
 */
class ReflogExpiry(private val repository: Repository) {
    private val gitDir: FileStore = repository.gitDir

    fun expire(
        nowEpochSeconds: Long,
        reachableExpire: String? = null,
        unreachableExpire: String? = null
    ): ReflogExpiryResult {
        val warnings = ArrayList<String>()
        val reachableCutoff = expiryCutoff(
            "reflogExpire",
            reachableExpire ?: DEFAULT_REACHABLE,
            reachableExpire,
            warnings
        )
        val unreachableCutoff = expiryCutoff(
            "reflogExpireUnreachable",
            unreachableExpire ?: DEFAULT_UNREACHABLE,
            unreachableExpire,
            warnings
        )
        var expired = 0
        var rewritten = 0
        for (path in reflogFiles()) {
            val refName = refNameFor(path)
            val tip = resolveTip(refName)
            val text = try {
                gitDir.read(path).decodeToString()
            } catch (failure: Throwable) {
                warnings.add("unable to read reflog $path: ${failure.message ?: "unknown error"}")
                continue
            }
            val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
            val kept = ArrayList<String>(lines.size)
            for (line in lines) {
                val entry = ReflogEntryLine.parse(line)
                if (entry == null) {
                    kept.add(line)
                    continue
                }
                val reachable = tip != null && entry.newId != ObjectId.ZERO &&
                    runCatching {
                        MergeBase.isAncestor(repository, entry.newId, tip)
                    }.getOrDefault(false)
                val cutoff = if (reachable) reachableCutoff else unreachableCutoff
                val drop = cutoff != null &&
                    (cutoff == 0L || entry.timestamp < nowEpochSeconds - cutoff)
                if (drop) expired++ else kept.add(line)
            }
            if (kept.size == lines.size) continue
            val bytes = if (kept.isEmpty()) {
                ByteArray(0)
            } else {
                (kept.joinToString("\n") + "\n").encodeToByteArray()
            }
            try {
                gitDir.write(path, bytes)
                rewritten++
            } catch (failure: Throwable) {
                warnings.add("unable to rewrite reflog $path: ${failure.message ?: "unknown error"}")
            }
        }
        return ReflogExpiryResult(expired, rewritten, warnings)
    }

    private fun reflogFiles(): List<String> {
        val files = ArrayList<String>()
        fun visit(path: String) {
            val children = try {
                gitDir.list(path)
            } catch (_: Throwable) {
                return
            }
            for (child in children) {
                val childPath = "$path/${child.name}"
                when {
                    child.isDirectory -> visit(childPath)
                    child.isRegularFile && !child.name.endsWith(".lock") -> files.add(childPath)
                }
            }
        }
        if (gitDir.isDirectory(LOGS)) visit(LOGS)
        return files.sorted()
    }

    private fun refNameFor(path: String): String =
        path.removePrefix("$LOGS/")

    private fun resolveTip(refName: String): ObjectId? {
        if (refName == "HEAD") return repository.headCommitId()
        return runCatching { repository.refDatabase.resolve(refName) }.getOrNull()
    }

    private fun expiryCutoff(
        key: String,
        default: String,
        override: String?,
        warnings: MutableList<String>
    ): Long? {
        val value = override ?: repository.config.getString("gc", key = key) ?: default
        return parseExpiry(value) ?: run {
            warnings.add("ignoring invalid gc.$key value '$value'")
            null
        }
    }

    private fun parseExpiry(value: String): Long? {
        val normalized = value.trim().lowercase().replace('.', ' ')
        if (normalized == "never") return null
        if (normalized == "now" || normalized == "all") return 0
        val tokens = normalized.split(Regex("\\s+"))
            .filter { it.isNotEmpty() && it != "ago" }
        if (tokens.isEmpty()) return null
        val amount = tokens[0].toLongOrNull() ?: return null
        val unit = tokens.getOrNull(1) ?: "days"
        val seconds = when (unit.removeSuffix("s")) {
            "second" -> 1L
            "minute" -> 60L
            "hour" -> 60L * 60
            "day" -> 24L * 60 * 60
            "week" -> 7L * 24 * 60 * 60
            "month" -> 30L * 24 * 60 * 60
            "year" -> 365L * 24 * 60 * 60
            else -> return null
        }
        return amount * seconds
    }

    private data class ReflogEntryLine(val newId: ObjectId, val timestamp: Long) {
        companion object {
            fun parse(line: String): ReflogEntryLine? {
                val header = line.substringBefore('\t')
                val parts = header.split(' ')
                if (parts.size < 4) return null
                val newId = ObjectId.fromHexOrNull(parts[1]) ?: return null
                // The identity may contain spaces; the timestamp and timezone
                // are the last two fields before the tab.
                val timestamp = parts[parts.size - 2].toLongOrNull() ?: return null
                return ReflogEntryLine(newId, timestamp)
            }
        }
    }

    private companion object {
        const val LOGS = "logs"
        const val DEFAULT_REACHABLE = "90 days"
        const val DEFAULT_UNREACHABLE = "30 days"
    }
}
