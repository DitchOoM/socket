package com.ditchoom.quic.quiche.core.edge

/**
 * Counts a transfer's reads and takes [take]'s snapshot at the read that crosses [warmBytes], so a measurement counts
 * only the reads after its warm-up. The warm-up is bytes, not reads: how many reads a transfer takes depends on how far
 * the reader fell behind, but a transfer longer than [warmBytes] always crosses it.
 */
internal class WarmCount<T : Any>(
    private val warmBytes: Long,
    private val take: () -> T,
) {
    private var bytes = 0L
    private var readsAtSnapshot = 0L

    var reads = 0L
        private set
    lateinit var from: T
        private set

    /** The reads after the one that took the snapshot. */
    val readsPastWarmUp get() = reads - readsAtSnapshot

    fun onRead(size: Int) {
        reads++
        val before = bytes
        bytes += size
        if (before < warmBytes && bytes >= warmBytes) {
            from = take()
            readsAtSnapshot = reads
        }
    }
}
