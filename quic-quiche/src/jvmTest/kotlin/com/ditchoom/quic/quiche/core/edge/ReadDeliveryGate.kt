package com.ditchoom.quic.quiche.core.edge

/** How many more bytes per echo the loop may pay when reads wait parked than when they find their bytes in place. */
internal const val PARKED_MORE_AT_MOST = 4.0

/**
 * Whether the loop paid no more than [PARKED_MORE_AT_MOST] extra bytes per echo for parked reads, comparing the
 * quietest round of each kind. The loop's idle allocation is time-driven, so it only adds bytes; with the kinds measured
 * in alternating rounds, each stretch of it lands on both, and the quietest rounds are the most comparable.
 */
internal fun parkedWithinMargin(
    parked: List<Double>,
    inPlace: List<Double>,
): Boolean = parked.min() <= inPlace.min() + PARKED_MORE_AT_MOST
