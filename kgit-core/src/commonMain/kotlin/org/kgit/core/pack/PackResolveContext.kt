package org.kgit.core.pack

import org.kgit.core.ObjectId
import org.kgit.core.errors.CorruptPackException

/**
 * Shared budget and cycle state for resolving one object, including delta bases
 * that live in other packs.
 *
 * [PackRegistry] creates one context per top-level read and passes it to every
 * [PackFile] it consults. This keeps the depth limit and the cumulative
 * inflation budget effective across pack boundaries instead of restarting at
 * zero in each pack.
 *
 * The context is mutable and must only be used by the thread performing the
 * resolution.
 *
 * @property maxDeltaDepth maximum number of delta links from a non-delta base.
 * @property maxInflatedBytes maximum number of bytes inflated while resolving
 * the object (entries and applied delta results). Use [Long.MAX_VALUE] to
 * disable the budget.
 */
class PackResolveContext(
    val maxDeltaDepth: Int,
    val maxInflatedBytes: Long
) {
    init {
        require(maxDeltaDepth >= 0) {
            "maxDeltaDepth must not be negative: $maxDeltaDepth"
        }
        require(maxInflatedBytes >= 0) {
            "maxInflatedBytes must not be negative: $maxInflatedBytes"
        }
    }

    private val activeIds = HashSet<ObjectId>()
    private var depth = 0
    private var inflatedBytes = 0L

    /** Current delta-chain depth, starting at 0 for a non-delta root. */
    val currentDepth: Int get() = depth

    /** Inflated bytes accounted so far by this resolution. */
    val totalInflatedBytes: Long get() = inflatedBytes

    /** Records [id] as being resolved and rejects cycles across packs. */
    fun enter(id: ObjectId) {
        if (!activeIds.add(id)) {
            throw CorruptPackException(
                "cross-pack delta cycle detected while resolving ${id.name()}"
            )
        }
    }

    /** Removes [id] from the active set after a resolution attempt. */
    fun exit(id: ObjectId) {
        activeIds.remove(id)
    }

    /** Descends one delta link, enforcing the shared depth limit. */
    fun descendDelta() {
        val next = depth + 1
        if (next > maxDeltaDepth) {
            throw CorruptPackException(
                "delta chain exceeds the depth limit of $maxDeltaDepth " +
                    "(including cross-pack bases)"
            )
        }
        depth = next
    }

    /** Ascends one delta link after its base has been resolved. */
    fun ascendDelta() {
        if (depth > 0) depth--
    }

    /**
     * Accounts [bytes] of newly inflated data against the cumulative budget.
     *
     * @throws CorruptPackException when the budget would be exceeded.
     */
    fun accountInflated(bytes: Long) {
        if (bytes < 0) return
        if (bytes > maxInflatedBytes - inflatedBytes) {
            throw CorruptPackException(
                "delta resolution inflated $inflatedBytes bytes and would exceed " +
                    "the cumulative limit of $maxInflatedBytes bytes"
            )
        }
        inflatedBytes += bytes
    }
}
