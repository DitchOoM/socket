package com.ditchoom.quic.quiche.core.testing

/**
 * What the I/O pool's runs still out at the end of a run say. The count has two parts that are not the same thing:
 *
 *  - the RESIDENT part: the runs the process takes once, before the first class, and keeps for its life on purpose. They are
 *    the receive and send buffers of the process's shared client loops (the warm-up starts every loop of every datagram class
 *    so no class is charged for them). They are not a retention, and the report names them as such.
 *  - everything above that: runs a class took and nobody gave back. Each one is a retention, in a test (a fixture or a payload
 *    it kept) or in the library (a run handed out by production code and never returned), and the run fails on it.
 *
 * The check is exact: the allowed excess is [ALLOWED_EXCESS], zero. A run that ends with one run more than it began with, after
 * the bounded wait for loops that are still stopping, is red and names every run left by the place that took it.
 */
internal sealed interface EndOfRun {
    val resident: Int
    val total: Int

    /** The run ended with exactly its resident runs out. */
    data class Clean(
        override val resident: Int,
        override val total: Int,
    ) : EndOfRun

    /** The run ended with [excess] runs out above its resident ones: a retention. */
    data class Retained(
        override val resident: Int,
        override val total: Int,
        val excess: Int,
    ) : EndOfRun

    /**
     * The report's line for this end: what is resident by design, what is left above it. [copySlots] are the runs the shared loops
     * made on use and keep for their life (at most a cap a loop): resident by design as well, and not in [total].
     */
    fun line(copySlots: Int = 0): String {
        val slots = "; the shared loops also keep $copySlots copy slots made on use, by design, not counted"
        return when (this) {
            is Clean -> "END CLEAN: $total runs out, all $resident of them resident by design (the shared client loops' own buffers)$slots"
            is Retained ->
                "END RETAINED: $total runs out = $resident resident by design (the shared client loops' own buffers) + $excess " +
                    "left by classes$slots"
        }
    }

    companion object {
        /** No run above the resident ones may be out at the end. */
        const val ALLOWED_EXCESS = 0

        /** The verdict of a run that began (after its warm-up) with [resident] runs out and ended with [total]. */
        fun judge(
            resident: Int,
            total: Int,
        ): EndOfRun =
            if (total - resident <= ALLOWED_EXCESS) Clean(resident, total) else Retained(resident, total, total - resident)
    }
}
