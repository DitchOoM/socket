package com.ditchoom.io.datagram

import com.ditchoom.sansio.EngineApi
import kotlin.jvm.JvmInline

/**
 * Which route a link's peers are reached over, as a count of the times the route may have changed. Two readings that are
 * equal were taken over the same route; a reading that differs says the path under a peer may now carry more or less, have
 * another MTU, mark packets differently or add other overhead (a relay), so what was learned about it starts again.
 * Holds a bare `Int`, so reading one costs no object.
 */
@EngineApi
@JvmInline
value class PathEpoch private constructor(
    private val raw: Int,
) {
    /** The epoch after this one. It wraps after 2^32 changes, which no link lives to see. */
    fun next(): PathEpoch = PathEpoch(raw + 1)

    override fun toString(): String = "PathEpoch($raw)"

    @EngineApi
    companion object {
        /** Where every link starts, and what one whose route never changes keeps answering. */
        val First: PathEpoch = PathEpoch(0)
    }
}
