package org.kgit.core.repo

import org.kgit.core.ObjectId

/**
 * A Git reference: either a direct pointer to an object or a symbolic pointer to
 * another ref (used by `HEAD`).
 */
sealed interface Ref {
    /** The fully qualified ref name, for example `refs/heads/main` or `HEAD`. */
    val name: String
}

/**
 * A ref whose file contains a 40-hex object id.
 *
 * @property peeledObjectId the fully peeled target recorded by `packed-refs`
 * (`^<id>` line), when known.
 */
data class DirectRef(
    override val name: String,
    val objectId: ObjectId,
    val peeledObjectId: ObjectId? = null
) : Ref

/** A ref whose file contains `ref: <target>`. */
data class SymbolicRef(
    override val name: String,
    val target: String
) : Ref
