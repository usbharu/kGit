package org.kgit.core.repo

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.revwalk.MergeBase

data class FetchOptions(
    val remoteName: String?,
    val refspecs: List<String> = emptyList(),
    val prune: Boolean = false,
    val tags: Boolean = false,
    val noTags: Boolean = false,
    val force: Boolean = false,
    val dryRun: Boolean = false,
    val quiet: Boolean = false,
    val currentMerge: String? = null,
    val commandArgs: List<String> = emptyList(),
    val appendFetchHead: Boolean = false,
    val notForMerge: Boolean = false
)

data class FetchResult(
    val exitCode: Int,
    val stderr: List<String>,
    val stdout: List<String>
)

/** Fetches from a local repository. Network transports are rejected by the CLI. */
class FetchService(
    private val local: Repository,
    private val source: Repository,
    private val remoteUrl: String,
    private val ident: PersonIdent
) {
    private data class Mapping(
        val sourceRef: String,
        val sourceId: ObjectId,
        val destinationRef: String?,
        val secondaryDestination: String? = null,
        val force: Boolean,
        val mergeable: Boolean,
        val explicitSourceOnly: Boolean = false
    )

    private data class SummaryLine(
        val code: Char,
        val summary: String,
        val name: String,
        val destination: String,
        val suffix: String = "",
        val rejectedLine: Boolean = false
    )

    fun fetch(options: FetchOptions): FetchResult {
        val stderr = ArrayList<String>()
        val stdout = ArrayList<String>()
        val mappings = ArrayList<Mapping>()
        val fetchedDestinations = HashSet<String>()
        val explicitRefspec = options.refspecs.isNotEmpty()

        fun sourceRefs(pattern: String): List<String> {
            val star = pattern.indexOf('*')
            return if (star < 0) {
                if (source.refDatabase.resolve(pattern) != null) {
                    listOf(pattern)
                } else {
                    emptyList()
                }
            } else {
                val prefix = pattern.substring(0, star)
                val suffix = pattern.substring(star + 1)
                source.refDatabase.list("refs/")
                    .map { it.name }
                    .filter {
                        it.length >= prefix.length + suffix.length &&
                            it.startsWith(prefix) && it.endsWith(suffix)
                    }
            }
        }

        fun mapDestination(sourceRef: String, pattern: String, destination: String): String? {
            val star = pattern.indexOf('*')
            if (star < 0) return if (sourceRef == pattern) destination else null
            val prefix = pattern.substring(0, star)
            val suffix = pattern.substring(star + 1)
            if (!sourceRef.startsWith(prefix) || !sourceRef.endsWith(suffix)) return null
            val middle = sourceRef.substring(prefix.length, sourceRef.length - suffix.length)
            return destination.replace("*", middle)
        }

        fun implicitDestination(sourceRef: String): String? {
            if (!explicitRefspec) return null
            val configured = options.remoteName?.let {
                local.config.getAll("remote", it, "fetch")
            }.orEmpty()
            for (spec in configured) {
                val clean = spec.removePrefix("+")
                val colon = clean.indexOf(':')
                if (colon < 0) continue
                val mapped = mapDestination(
                    sourceRef,
                    clean.substring(0, colon),
                    clean.substring(colon + 1)
                )
                if (mapped != null) return mapped
            }
            return null
        }

        fun addMapping(raw: String) {
            var spec = raw
            var force = options.force
            if (spec.startsWith("+")) {
                force = true
                spec = spec.drop(1)
            }
            val colon = spec.indexOf(':')
            val sourcePattern = if (colon >= 0) spec.substring(0, colon) else spec
            val destinationPattern = if (colon >= 0) spec.substring(colon + 1) else null
            if (sourcePattern.isEmpty()) {
                val id = source.refDatabase.resolve("HEAD")
                val destination = destinationPattern?.let {
                    if (it.startsWith("refs/")) it else "refs/heads/$it"
                }
                if (id != null && destination != null) {
                    mappings.add(
                        Mapping(
                            sourceRef = "HEAD",
                            sourceId = id,
                            destinationRef = destination,
                            force = force,
                            mergeable = true
                        )
                    )
                    fetchedDestinations.add(destination)
                }
                return
            }
            val sourceNames = if (sourcePattern.startsWith("refs/") || '*' in sourcePattern) {
                sourceRefs(sourcePattern)
            } else {
                sourceRefs("refs/heads/$sourcePattern").ifEmpty {
                    sourceRefs("refs/tags/$sourcePattern")
                }.ifEmpty {
                    sourceRefs(sourcePattern)
                }
            }
            if (sourceNames.isEmpty()) {
                stderr.add("fatal: couldn't find remote ref $sourcePattern")
                return
            }
            for (sourceName in sourceNames) {
                val id = source.refDatabase.resolve(sourceName) ?: continue
                val star = sourcePattern.indexOf('*')
                val destination = when {
                    destinationPattern == null -> null
                    star >= 0 -> {
                        val sourceSuffix = sourceName.substring(
                            sourcePattern.substring(0, star).length
                        )
                        val prefix = destinationPattern.substring(
                            0,
                            destinationPattern.indexOf('*')
                        )
                        prefix + sourceSuffix
                    }
                    else -> destinationPattern
                }?.let {
                    if (it.startsWith("refs/")) it else "refs/heads/$it"
                }
                val mergeable = if (!explicitRefspec) {
                    sourceName == options.currentMerge || sourceName == "HEAD"
                } else {
                    true
                }
                val implicit = implicitDestination(sourceName)
                val primary = destination ?: implicit
                val secondary = if (destination != null && implicit != null &&
                    implicit != destination
                ) {
                    implicit
                } else {
                    null
                }
                mappings.add(
                    Mapping(
                        sourceName,
                        id,
                        primary,
                        secondary,
                        force,
                        mergeable,
                        explicitSourceOnly = explicitRefspec && destination == null
                    )
                )
                primary?.let { fetchedDestinations.add(it) }
                secondary?.let { fetchedDestinations.add(it) }
            }
        }

        val specs = if (options.refspecs.isNotEmpty()) {
            options.refspecs
        } else {
            val configured = options.remoteName?.let {
                local.config.getAll("remote", it, "fetch")
            }.orEmpty()
            if (configured.isNotEmpty()) {
                configured
            } else if (options.remoteName == null) {
                listOf("HEAD")
            } else {
                listOf("+refs/heads/*:refs/remotes/${options.remoteName}/*")
            }
        }
        for (spec in specs) addMapping(spec)
        if (stderr.any { it.startsWith("fatal:") }) {
            return FetchResult(128, stderr, stdout)
        }

        // Auto-follow tags: fetch all with --tags, or tags whose peeled commit
        // is reachable from a fetched branch by default.
        val fetchedCommits = HashSet<ObjectId>()
        if (!options.noTags) {
            val branchTips = mappings
                .filter { !it.sourceRef.startsWith("refs/tags/") }
                .map { it.sourceId }
            if (branchTips.isNotEmpty()) {
                fetchedCommits.addAll(Reachability(source).collect(branchTips))
            }
        }
        val tagMappings = ArrayList<Mapping>()
        if (!options.noTags) {
            for (ref in source.refDatabase.list("refs/tags/")) {
                if (mappings.any { it.sourceRef == ref.name }) continue
                val id = source.refDatabase.resolve(ref.name) ?: continue
                if (!options.tags) {
                    val commit = peelToCommit(source, id) ?: continue
                    if (commit !in fetchedCommits) continue
                }
                tagMappings.add(
                    Mapping(
                        sourceRef = ref.name,
                        sourceId = id,
                        destinationRef = ref.name,
                        force = options.force,
                        mergeable = false
                    )
                )
            }
        }

        var rejected = false
        val fetchHead = ArrayList<Pair<Mapping, String>>()
        val summaryLines = ArrayList<SummaryLine>()
        // Explicit source-only fetches are also reported as FETCH_HEAD
        // candidates, matching Git's `* branch ... -> FETCH_HEAD` line.
        for (mapping in mappings) {
            if (!mapping.explicitSourceOnly &&
                (mapping.destinationRef != null || mapping.secondaryDestination != null)
            ) {
                continue
            }
            if (!options.quiet) {
                val kind = if (mapping.sourceRef.startsWith("refs/tags/")) "tag" else "branch"
                summaryLines.add(
                    SummaryLine('*', kind, shortName(mapping.sourceRef), "FETCH_HEAD")
                )
            }
        }

        val allMappings = mappings + tagMappings
        val reflogPrefix = buildString {
            append("fetch")
            for (argument in options.commandArgs) {
                append(' ')
                append(argument)
            }
        }
        for (mapping in allMappings) {
            val destinations = listOfNotNull(
                mapping.destinationRef,
                mapping.secondaryDestination
            )
            if (destinations.isEmpty()) {
                fetchHead.add(mapping to fetchHeadDescription(mapping))
                continue
            }
            for (destination in destinations) {
                val current = local.refDatabase.resolve(destination)
                val isTag = destination.startsWith("refs/tags/")
                if (current != null && current == mapping.sourceId) continue
                val oldCommit = current?.let {
                    peelToCommit(source, it) ?: peelToCommit(local, it)
                }
                val newCommit = peelToCommit(source, mapping.sourceId)
                val nonFastForward = current != null && !isTag &&
                    (oldCommit == null || newCommit == null ||
                        !source.objectDatabase.has(oldCommit) ||
                        !source.objectDatabase.has(newCommit) ||
                        !MergeBase.isAncestor(source, oldCommit, newCommit))
                if (current != null && nonFastForward && !mapping.force) {
                    summaryLines.add(
                        SummaryLine(
                            code = '!',
                            summary = "[rejected]",
                            name = shortName(mapping.sourceRef),
                            destination = shortName(destination),
                            suffix = "  (non-fast-forward)",
                            rejectedLine = true
                        )
                    )
                    rejected = true
                    continue
                }
                if (current != null && isTag && current != mapping.sourceId &&
                    !mapping.force
                ) {
                    summaryLines.add(
                        SummaryLine(
                            code = '!',
                            summary = "[rejected]",
                            name = shortName(mapping.sourceRef),
                            destination = shortName(destination),
                            suffix = "  (would clobber existing tag)",
                            rejectedLine = true
                        )
                    )
                    rejected = true
                    continue
                }
                if (!options.dryRun) {
                    copyObjects(mapping.sourceId)
                    local.refDatabase.update(
                        destination,
                        mapping.sourceId,
                        current ?: ObjectId.ZERO
                    )
                    val message = when {
                        current == null && mapping.sourceRef == "HEAD" ->
                            "$reflogPrefix: storing ref"
                        current == null -> "$reflogPrefix: storing head"
                        nonFastForward -> "$reflogPrefix: forced-update"
                        else -> "$reflogPrefix: fast-forward"
                    }
                    ReflogWriter(local.gitDir, local.config).append(
                        destination,
                        current ?: ObjectId.ZERO,
                        mapping.sourceId,
                        ident,
                        message
                    )
                }
                if (!options.quiet) {
                    val sourceName = shortName(mapping.sourceRef)
                    val destinationName = shortName(destination)
                    summaryLines.add(
                        when {
                            current == null && isTag ->
                                SummaryLine('*', "[new tag]", destinationName, destinationName)
                            current == null && mapping.sourceRef == "HEAD" ->
                                SummaryLine('*', "[new ref]", sourceName, destinationName)
                            current == null ->
                                SummaryLine('*', "[new branch]", sourceName, destinationName)
                            nonFastForward ->
                                SummaryLine(
                                    '+',
                                    "${abbreviate(local, current)}..." +
                                        abbreviate(local, mapping.sourceId),
                                    sourceName,
                                    destinationName,
                                    "  (forced update)"
                                )
                            isTag ->
                                SummaryLine('t', "[tag update]", sourceName, destinationName)
                            else ->
                                SummaryLine(
                                    ' ',
                                    "${abbreviate(local, current)}.." +
                                        abbreviate(local, mapping.sourceId),
                                    sourceName,
                                    destinationName
                                )
                        }
                    )
                }
            }
            fetchHead.add(mapping to fetchHeadDescription(mapping))
        }

        // A default fetch maintains refs/remotes/<remote>/HEAD as a symbolic
        // ref to the remote's default branch.
        if (!explicitRefspec && options.remoteName != null && !rejected) {
            val headTarget = (source.refDatabase.head() as? SymbolicRef)?.target
            if (headTarget != null) {
                val mapping = allMappings.firstOrNull {
                    it.sourceRef == headTarget && it.destinationRef != null
                }
                if (mapping != null) {
                    val tracking = "refs/remotes/${options.remoteName}/HEAD"
                    val existing = local.refDatabase.get(tracking)
                    if (existing !is SymbolicRef || existing.target != mapping.destinationRef) {
                        local.refDatabase.link(tracking, mapping.destinationRef!!)
                        val resolved = local.refDatabase.resolve(mapping.destinationRef!!)
                            ?: mapping.sourceId
                        ReflogWriter(local.gitDir, local.config).append(
                            tracking,
                            ObjectId.ZERO,
                            resolved,
                            ident,
                            "fetch"
                        )
                    }
                }
            }
        }

        if (options.prune) {
            val prefixes = specs.mapNotNull { spec ->
                val destination = spec.substringAfter(':', "")
                if (destination.isEmpty() || '*' !in destination) null
                else destination.substringBefore('*')
            }.distinct()
            for (prefix in prefixes) {
                for (ref in local.refDatabase.list(prefix)) {
                    if (ref is SymbolicRef) continue
                    if (ref.name in fetchedDestinations) continue
                    if (!options.dryRun) {
                        local.refDatabase.delete(ref.name)
                    }
                    if (!options.quiet) {
                        summaryLines.add(
                            SummaryLine('-', "[deleted]", "(none)", shortName(ref.name))
                        )
                    }
                }
            }
        }

        if (!options.quiet) {
            val summaryWidth = if (rejected) 17 else 18
            for (line in summaryLines) {
                if (line.rejectedLine) {
                    stderr.add(
                        " ! [rejected] ${line.name.padEnd(11)}-> " +
                            "${line.destination}${line.suffix}"
                    )
                } else {
                    stderr.add(
                        " ${line.code} ${line.summary.padEnd(summaryWidth)}" +
                            "${line.name.padEnd(11)}-> ${line.destination}${line.suffix}"
                    )
                }
            }
        }

        if (!options.dryRun && fetchHead.isNotEmpty()) {
            val text = buildString {
                for ((mapping, description) in fetchHead) {
                    append(mapping.sourceId.name())
                    append('\t')
                    if (!mapping.mergeable || options.notForMerge) append("not-for-merge")
                    append('\t')
                    append(description)
                    append('\n')
                }
            }
            val previous = if (options.appendFetchHead && local.gitDir.exists("FETCH_HEAD")) {
                local.gitDir.read("FETCH_HEAD")
            } else {
                ByteArray(0)
            }
            local.gitDir.write("FETCH_HEAD", previous + text.encodeToByteArray())
        }

        if (!options.quiet && stderr.isNotEmpty()) {
            stderr.add(0, "From ${remoteUrl.removeSuffix(".git")}")
        }
        if (rejected) {
            return FetchResult(1, stderr, stdout)
        }
        return FetchResult(0, stderr, stdout)
    }

    private fun fetchHeadDescription(mapping: Mapping): String {
        if (mapping.sourceRef == "HEAD") return remoteUrl.removeSuffix(".git")
        val name = shortName(mapping.sourceRef)
        val kind = if (mapping.sourceRef.startsWith("refs/tags/")) "tag" else "branch"
        return "$kind '$name' of ${remoteUrl.removeSuffix(".git")}"
    }

    private fun copyObjects(root: ObjectId) {
        val reachable = Reachability(source).collect(setOf(root))
        for (id in reachable.sortedBy { it.name() }) {
            if (local.objectDatabase.has(id)) continue
            val raw = source.objectDatabase.readRaw(id)
            local.objectDatabase.insert(raw.type, raw.data)
        }
    }

    private fun peelToCommit(repository: Repository, id: ObjectId): ObjectId? {
        var current = id
        repeat(16) {
            if (!repository.objectDatabase.has(current)) return null
            val raw = repository.objectDatabase.readRaw(current)
            when (raw.type) {
                ObjectType.COMMIT -> return current
                ObjectType.TAG -> current = Tag.parse(raw.data).objectId
                else -> return null
            }
        }
        return null
    }

    private fun shortName(ref: String): String = when {
        ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
        ref.startsWith("refs/tags/") -> ref.removePrefix("refs/tags/")
        ref.startsWith("refs/remotes/") -> ref.removePrefix("refs/remotes/")
        else -> ref
    }

    private fun abbreviate(repository: Repository, id: ObjectId): String {
        var length = 7
        while (length < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, length)
            if (repository.objectDatabase.resolveAbbrev(prefix).size <= 1) return prefix
            length++
        }
        return id.name()
    }
}
