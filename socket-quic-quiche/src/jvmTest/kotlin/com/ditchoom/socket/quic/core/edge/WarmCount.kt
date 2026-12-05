package com.ditchoom.socket.quic.core.edge

/**
 * Counts a transfer's reads and takes [take]'s snapshot once [warmReads] reads went by, so a measurement counts only
 * the reads after its warm-up.
 */
internal class WarmCount<T : Any>(
    private val warmReads: Long,
    private val take: () -> T,
) {
    var reads = 0L
        private set
    lateinit var from: T
        private set

    /** The reads after the snapshot. */
    val readsPastWarmUp get() = reads - warmReads

    fun onRead(bytes: Int) {
        reads++
        if (reads == warmReads) from = take()
    }
}
