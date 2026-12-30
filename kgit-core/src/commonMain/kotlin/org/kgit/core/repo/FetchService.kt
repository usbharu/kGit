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
        val secondaryForce: Boolean = false,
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
        val currentBranch = local.headBranchName()
        val branchRemoteMatches = currentBranch != null &&
            local.config.getString("branch", currentBranch, "remote") ==
            options.remoteName
        val configuredMergeOrder = currentBranch?.let { branch ->
            local.config.getAll("branch", branch, "merge")
        }.orEmpty()
        val configuredMergeRefs = configuredMergeOrder.toSet()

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
            if (sourceRef.length < prefix.length + suffix.length) return null
            if (!sourceRef.startsWith(prefix) || !sourceRef.endsWith(suffix)) return null
            val middle = sourceRef.substring(prefix.length, sourceRef.length - suffix.length)
            return destination.replace("*", middle)
        }

        fun implicitDestination(sourceRef: String): Pair<String, Boolean>? {
            if (!explicitRefspec) return null
            val configured = options.remoteName?.let {
                local.config.getAll("remote", it, "fetch")
            }.orEmpty()
            for (spec in configured) {
                if (spec.startsWith("^")) continue
                val forced = spec.startsWith("+")
                val clean = spec.removePrefix("+")
                val colon = clean.indexOf(':')
                if (colon < 0) continue
                val mapped = mapDestination(
                    sourceRef,
                    clean.substring(0, colon),
                    clean.substring(colon + 1)
                )
                if (!mapped.isNullOrEmpty()) return mapped to forced
            }
            return null
        }

        val negativePatterns = ArrayList<String>()
        var matchedAnySource = false

        fun refPatternMatches(pattern: String, name: String): Boolean {
            val star = pattern.indexOf('*')
            if (star < 0) return pattern == name
            val prefix = pattern.substring(0, star)
            val suffix = pattern.substring(star + 1)
            return name.length >= prefix.length + suffix.length &&
                name.startsWith(prefix) && name.endsWith(suffix)
        }

        fun validRefspec(raw: String): Boolean {
            if (raw.startsWith("^")) {
                val pattern = raw.removePrefix("^")
                return pattern.isNotEmpty() && ':' !in pattern &&
                    !isObjectIdText(pattern) &&
                    local.refDatabase.isValidRefSpecPattern(pattern)
            }
            val body = raw.removePrefix("+")
            val colon = body.indexOf(':')
            val sourcePattern = if (colon < 0) body else body.substring(0, colon)
            val destinationPattern = if (colon < 0) null else body.substring(colon + 1)
            if (sourcePattern.isNotEmpty() &&
                !local.refDatabase.isValidRefSpecPattern(sourcePattern)
            ) {
                return false
            }
            if (destinationPattern == null) {
                // A wildcard source requires a destination; Git rejects both
                // `refs/heads/*` and `refs/heads/*:`.
                if ('*' in sourcePattern) return false
            } else {
                if (destinationPattern.isEmpty()) {
                    if ('*' in sourcePattern) return false
                } else {
                    if (!local.refDatabase.isValidRefSpecPattern(destinationPattern)) {
                        return false
                    }
                    if (sourcePattern.count { it == '*' } !=
                        destinationPattern.count { it == '*' }
                    ) {
                        return false
                    }
                }
            }
            return true
        }

        // Applies Git's destination-name DWIM rules. A short non-wildcard
        // destination is a branch, while a wildcard destination must already
        // be fully qualified under refs/: Git ignores the resulting "funny
        // ref" for short wildcard destinations.
        fun normalizeDestinationPattern(pattern: String): String? {
            if (pattern.isEmpty()) return null
            if (pattern.startsWith("refs/")) return pattern
            if ('*' in pattern) return null
            return "refs/heads/$pattern"
        }

        fun addMapping(raw: String, missingIsFatal: Boolean = true) {
            var spec = raw
            var force = options.force
            if (spec.startsWith("+")) {
                force = true
                spec = spec.drop(1)
            }
            val colon = spec.indexOf(':')
            val sourcePattern = if (colon >= 0) spec.substring(0, colon) else spec
            val destinationPattern = if (colon >= 0) spec.substring(colon + 1) else null
            if (!destinationPattern.isNullOrEmpty() &&
                normalizeDestinationPattern(destinationPattern) == null
            ) {
                // Git ignores a short wildcard destination instead of creating
                // refs outside refs/ or pruning unrelated namespaces.
                return
            }
            if (sourcePattern.isEmpty()) {
                if (negativePatterns.any { refPatternMatches(it, "HEAD") }) return
                val id = source.refDatabase.resolve("HEAD") ?: return
                val destination = destinationPattern
                    ?.let { normalizeDestinationPattern(it) }
                mappings.add(
                    Mapping(
                        sourceRef = "HEAD",
                        sourceId = id,
                        destinationRef = destination,
                        force = force,
                        mergeable = true,
                        explicitSourceOnly = explicitRefspec && destination == null
                    )
                )
                destination?.let { fetchedDestinations.add(it) }
                return
            }
            val objectId = if (isObjectIdText(sourcePattern)) {
                ObjectId.fromHexOrNull(sourcePattern)
            } else {
                null
            }
            if (objectId != null) {
                matchedAnySource = true
                if (!source.objectDatabase.has(objectId)) {
                    if (missingIsFatal) {
                        stderr.add("fatal: couldn't find remote ref $sourcePattern")
                    }
                    return
                }
                val destination = destinationPattern
                    ?.let { normalizeDestinationPattern(it) }
                mappings.add(
                    Mapping(
                        sourceRef = sourcePattern,
                        sourceId = objectId,
                        destinationRef = destination,
                        force = force,
                        mergeable = true,
                        explicitSourceOnly = explicitRefspec && destination == null
                    )
                )
                destination?.let { fetchedDestinations.add(it) }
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
                // A glob that matches nothing is a successful no-op in Git.
                if ('*' !in sourcePattern && missingIsFatal) {
                    stderr.add("fatal: couldn't find remote ref $sourcePattern")
                }
                return
            }
            matchedAnySource = true
            val selectedNames = sourceNames.filterNot { sourceName ->
                negativePatterns.any { refPatternMatches(it, sourceName) }
            }
            if (selectedNames.isEmpty()) return
            for (sourceName in selectedNames) {
                val id = source.refDatabase.resolve(sourceName) ?: continue
                val star = sourcePattern.indexOf('*')
                val destination = when {
                    destinationPattern.isNullOrEmpty() -> null
                    star >= 0 -> {
                        val sourcePrefixLength = sourcePattern.substring(0, star).length
                        val sourceSuffixLength = sourcePattern.length - star - 1
                        val sourceMiddle = sourceName.substring(
                            sourcePrefixLength,
                            sourceName.length - sourceSuffixLength
                        )
                        val destinationStar = destinationPattern.indexOf('*')
                        destinationPattern.substring(0, destinationStar) +
                            sourceMiddle +
                            destinationPattern.substring(destinationStar + 1)
                    }
                    else -> destinationPattern
                }?.let { normalizeDestinationPattern(it) }
                val mergeable = if (!explicitRefspec) {
                    (branchRemoteMatches &&
                        (sourceName in configuredMergeRefs ||
                            sourceName == options.currentMerge)) ||
                        sourceName == "HEAD"
                } else {
                    true
                }
                val implicitMapping = implicitDestination(sourceName)
                val implicit = implicitMapping?.first
                val primary = destination ?: implicit
                val secondary = if (destination != null && implicit != null &&
                    implicit != destination
                ) {
                    implicit
                } else {
                    null
                }
                val implicitForce = implicitMapping?.second == true
                val primaryForce = force || (destination == null && implicitForce)
                mappings.add(
                    Mapping(
                        sourceName,
                        id,
                        primary,
                        secondary,
                        primaryForce,
                        secondaryForce = force || implicitForce,
                        mergeable = mergeable,
                        explicitSourceOnly = explicitRefspec && destination == null
                    )
                )
                primary?.let { fetchedDestinations.add(it) }
                secondary?.let { fetchedDestinations.add(it) }
            }
        }

        val baseSpecs = if (options.refspecs.isNotEmpty()) {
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
                val branch = local.headBranchName()
                val merges = if (branch != null &&
                    local.config.getString("branch", branch, "remote") ==
                    options.remoteName
                ) {
                    local.config.getAll("branch", branch, "merge")
                } else {
                    emptyList()
                }
                if (merges.isNotEmpty()) merges else listOf("HEAD")
            }
        }
        val mergeSpecs = if (!explicitRefspec && branchRemoteMatches) {
            configuredMergeOrder
        } else {
            emptyList()
        }
        val requestedSpecs = baseSpecs + mergeSpecs
        val invalidSpec = requestedSpecs.firstOrNull { !validRefspec(it) }
        if (invalidSpec != null) {
            stderr.add("fatal: invalid refspec '$invalidSpec'")
            return FetchResult(128, stderr, stdout)
        }
        val implicitSpecs = options.refspecs.isEmpty() &&
            options.remoteName != null &&
            local.config.getAll("remote", options.remoteName, "fetch").isEmpty()
        negativePatterns.addAll(
            requestedSpecs.filter { it.startsWith("^") }.map { it.removePrefix("^") }
        )
        val specs = requestedSpecs.filterNot { it.startsWith("^") }
        for (spec in baseSpecs.filterNot { it.startsWith("^") }) {
            addMapping(spec, missingIsFatal = !implicitSpecs)
        }
        val coveredSources = mappings.map { it.sourceRef }.toSet()
        for (merge in mergeSpecs) {
            if (merge !in coveredSources) addMapping(merge, missingIsFatal = false)
        }
        if (stderr.any { it.startsWith("fatal:") }) {
            return FetchResult(128, stderr, stdout)
        }

        // Git fetches the current branch's merge refs before the configured
        // wildcard refspecs, which also determines summary and FETCH_HEAD order.
        if (!explicitRefspec && branchRemoteMatches && configuredMergeOrder.isNotEmpty()) {
            val ordered = ArrayList<Mapping>()
            for (merge in configuredMergeOrder) {
                ordered.addAll(mappings.filter { it.sourceRef == merge })
            }
            ordered.addAll(mappings.filter { it.sourceRef !in configuredMergeRefs })
            mappings.clear()
            mappings.addAll(ordered)
        }

        // With one implicit branch and no merge target, Git marks that branch
        // as the merge candidate in FETCH_HEAD.
        if (!explicitRefspec && options.currentMerge == null && mappings.size == 1 &&
            mappings[0].destinationRef == null &&
            !mappings[0].sourceRef.startsWith("refs/tags/")
        ) {
            val only = mappings[0]
            if (!only.mergeable) mappings[0] = only.copy(mergeable = true)
        }

        // Auto-follow tags: fetch all with --tags, or tags whose peeled commit
        // is reachable from a fetched branch by default.
        val fetchedCommits = HashSet<ObjectId>()
        if (!options.noTags) {
            val mappedTips = mappings
                .filter {
                    it.destinationRef != null && it.sourceRef.startsWith("refs/heads/")
                }
                .map { it.sourceId }
            // Source-only refspecs do not auto-follow tags. An implicit fetch
            // (branch.<name>.merge) or a positive refspec whose refs were all
            // excluded by negatives still scans the remote branches.
            val branchTips = when {
                mappedTips.isNotEmpty() -> mappedTips
                mappings.isEmpty() && specs.isNotEmpty() && matchedAnySource ->
                    source.refDatabase.list("refs/heads/")
                        .filter { it !is SymbolicRef }
                        .mapNotNull { source.refDatabase.resolve(it.name) }
                else -> emptyList()
            }
            if (branchTips.isNotEmpty()) {
                fetchedCommits.addAll(Reachability(source).collect(branchTips))
            }
        }
        val tagMappings = ArrayList<Mapping>()
        if (!options.noTags) {
            for (ref in source.refDatabase.list("refs/tags/")) {
                if (mappings.any {
                        it.sourceRef == ref.name && it.destinationRef != null
                    }
                ) {
                    continue
                }
                if (negativePatterns.any { refPatternMatches(it, ref.name) }) continue
                val id = source.refDatabase.resolve(ref.name) ?: continue
                if (!options.tags) {
                    val commit = peelToCommit(source, id) ?: continue
                    if (commit !in fetchedCommits) continue
                    // Auto-followed tags that are already up to date are not
                    // reported in FETCH_HEAD by Git.
                    if (local.refDatabase.resolve(ref.name) == id) continue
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

        fun sourceForDestination(destination: String): String? {
            for (spec in specs) {
                val clean = spec.removePrefix("+")
                val colon = clean.indexOf(':')
                if (colon < 0) continue
                val sourcePattern = clean.substring(0, colon)
                val destinationPattern = normalizeDestinationPattern(clean.substring(colon + 1))
                    ?: continue
                mapDestination(destination, destinationPattern, sourcePattern)
                    ?.let { return it }
            }
            return null
        }

        val pruneTargets = ArrayList<String>()
        if (options.prune) {
            val destinationPatterns = specs.mapNotNull { spec ->
                val destination = spec.substringAfter(':', "")
                if (destination.isEmpty() || '*' !in destination) {
                    null
                } else {
                    normalizeDestinationPattern(destination)
                }
            }.distinct()
            for (destinationPattern in destinationPatterns) {
                val prefix = destinationPattern.substringBefore('*')
                val suffix = destinationPattern.substringAfter('*')
                for (ref in local.refDatabase.list(prefix)) {
                    if (ref is SymbolicRef) continue
                    if (ref.name.length < prefix.length + suffix.length) continue
                    if (!ref.name.startsWith(prefix) || !ref.name.endsWith(suffix)) continue
                    if (ref.name in fetchedDestinations) continue
                    val sourceName = sourceForDestination(ref.name)
                    if (sourceName != null &&
                        negativePatterns.any { refPatternMatches(it, sourceName) }
                    ) {
                        continue
                    }
                    pruneTargets.add(ref.name)
                }
            }
        }

        // Git refuses to update or prune a local branch that any worktree has
        // checked out. Validate every destination and prune target before the
        // first ref update so a wildcard fetch fails as one transaction.
        if (!local.isBare) {
            val destinations = ArrayList<String>()
            for (mapping in mappings) {
                mapping.destinationRef?.let { destinations.add(it) }
                mapping.secondaryDestination?.let { destinations.add(it) }
            }
            for (mapping in tagMappings) {
                mapping.destinationRef?.let { destinations.add(it) }
            }
            destinations.addAll(pruneTargets)
            for (destination in destinations) {
                if (!destination.startsWith("refs/heads/")) continue
                val branch = destination.removePrefix("refs/heads/")
                val inUse = LinkedWorktree.branchInUse(local, branch) ?: continue
                val location = inUse.worktreePath?.let { " at '$it'" } ?: ""
                stderr.add(
                    "fatal: refusing to fetch into branch '$destination' " +
                        "checked out$location"
                )
                return FetchResult(128, stderr, stdout)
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
        fun updateDestination(
            mapping: Mapping,
            destination: String,
            destinationForce: Boolean
        ) {
            val current = local.refDatabase.resolve(destination)
            val isTag = destination.startsWith("refs/tags/")
            if (current != null && current == mapping.sourceId) return
            val oldCommit = current?.let {
                peelToCommit(source, it) ?: peelToCommit(local, it)
            }
            val newCommit = peelToCommit(source, mapping.sourceId)
            val nonFastForward = current != null && !isTag &&
                (oldCommit == null || newCommit == null ||
                    !source.objectDatabase.has(oldCommit) ||
                    !source.objectDatabase.has(newCommit) ||
                    !MergeBase.isAncestor(source, oldCommit, newCommit))
            if (current != null && nonFastForward && !destinationForce) {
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
                return
            }
            if (current != null && isTag && current != mapping.sourceId &&
                !destinationForce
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
                return
            }
            if (!options.dryRun) {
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

        val deferredSecondary = ArrayList<Triple<Mapping, String, Boolean>>()
        for (mapping in mappings) {
            if (!options.dryRun) copyObjects(mapping.sourceId)
            val primary = mapping.destinationRef
            if (primary == null) {
                fetchHead.add(mapping to fetchHeadDescription(mapping))
                continue
            }
            updateDestination(mapping, primary, mapping.force)
            mapping.secondaryDestination?.let {
                deferredSecondary.add(Triple(mapping, it, mapping.secondaryForce))
            }
            fetchHead.add(mapping to fetchHeadDescription(mapping))
        }

        // Git processes auto-followed tags after explicit destinations and
        // before the implicit tracking destinations.
        for (mapping in tagMappings) {
            if (!options.dryRun) copyObjects(mapping.sourceId)
            val destination = mapping.destinationRef ?: continue
            updateDestination(mapping, destination, mapping.force)
            fetchHead.add(mapping to fetchHeadDescription(mapping))
        }
        for ((mapping, destination, destinationForce) in deferredSecondary) {
            updateDestination(mapping, destination, destinationForce)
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
                    // Git 2.56's default followRemoteHEAD=create only creates
                    // the symref; a later remote HEAD change is not followed.
                    if (existing == null) {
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

        if (pruneTargets.isNotEmpty()) {
            if (!options.quiet) {
                for (target in pruneTargets) {
                    summaryLines.add(
                        SummaryLine('-', "[deleted]", "(none)", shortName(target))
                    )
                }
            }
            if (!options.dryRun) {
                local.refDatabase.deleteAll(pruneTargets)
            }
        }

        if (!options.quiet) {
            val summaryWidth = if (rejected) 17 else 18
            for (line in summaryLines) {
                if (line.rejectedLine) {
                    stderr.add(
                        " ! [rejected] " +
                            (if (line.name.length >= 11) {
                                line.name + " "
                            } else {
                                line.name.padEnd(11)
                            }) +
                            "-> ${line.destination}${line.suffix}"
                    )
                } else {
                    val summary = if (rejected && line.destination == "FETCH_HEAD") {
                        "${line.summary} "
                    } else {
                        line.summary.padEnd(summaryWidth)
                    }
                    stderr.add(
                        " ${line.code} $summary" +
                            (if (line.name.length >= 11) {
                                line.name + " "
                            } else {
                                line.name.padEnd(11)
                            }) +
                            "-> ${line.destination}${line.suffix}"
                    )
                }
            }
        }

        if (!options.dryRun && (fetchHead.isNotEmpty() || !options.appendFetchHead)) {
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
        if (isObjectIdText(mapping.sourceRef)) {
            return "'${mapping.sourceRef}' of ${remoteUrl.removeSuffix(".git")}"
        }
        val name = shortName(mapping.sourceRef)
        val kind = if (mapping.sourceRef.startsWith("refs/tags/")) "tag" else "branch"
        return "$kind '$name' of ${remoteUrl.removeSuffix(".git")}"
    }

    private fun isObjectIdText(value: String): Boolean =
        value.length == ObjectId.HEX_CHARS && value.all { character ->
            character in '0'..'9' || character.lowercaseChar() in 'a'..'f'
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
