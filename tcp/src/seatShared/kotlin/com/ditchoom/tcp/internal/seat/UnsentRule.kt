package com.ditchoom.tcp.internal.seat

/**
 * How many bytes one connection may keep in the kernel that were never sent (its unsent limit), and how that follows what the
 * connection does:
 *
 *     limit = clamp(FLOOR, CEILING, 2 x rate x absence)
 *
 * A cycle runs from one wait to the next. `rate` is what the kernel took in the cycle over the cycle's length; `absence` is how
 * long nobody was there to refill the kernel in it (the loop's lateness, the hop to the writer, the writer making its bytes), so
 * `rate x absence` is what the kernel drains while nobody is there, and the 2 is the wake at half the limit. The limit rises at
 * once and falls by an eighth a cycle, except when the reader made no progress for a whole round trip: a wake that came later
 * than one round trip after the wait began means the kernel needed longer than the path to drain half the limit, so the limit
 * is halved at once.
 *
 * Plain fields, no allocation, no lock: only the queue's owner touches the rule, one thread at a time (the queue's
 * compare-and-set hands ownership over). Times are nanoseconds of the caller's clock; the rule reads no clock itself.
 */
internal class UnsentRule(
    private val floor: Long = FLOOR,
    private val ceiling: Long = CEILING,
) {
    /** The bytes the kernel may hold unsent. */
    var limit: Long = floor
        private set

    /** The most unsent bytes the connection ever held, as its owner reported them ([sawUnsent]). */
    var peakUnsent: Long = 0L
        private set

    /** What the last cycle that moved the limit measured: the bytes a second the kernel took, and how long of it nobody was there. */
    var cycleRate: Long = 0L
        private set
    var cycleAbsenceNanos: Long = 0L
        private set

    private var moved = 0L
    private var parkedAt = 0L
    private var awayFrom = 0L

    /** The kernel took [bytes] more. */
    fun wrote(bytes: Long) {
        moved += bytes
    }

    /** [unsent] bytes were in the kernel's send queue, as it said. */
    fun sawUnsent(unsent: Long) {
        if (unsent > peakUnsent) peakUnsent = unsent
    }

    /**
     * The connection begins to wait at [now]: the cycle that ends here sets the limit. True when the limit changed. A first wait
     * has no cycle behind it and changes nothing.
     */
    fun parked(now: Long): Boolean {
        val before = limit
        if (parkedAt != 0L && awayFrom != 0L && now > parkedAt) {
            val cycle = now - parkedAt
            val away = minOf(now - awayFrom, cycle)
            val need = (2.0 * moved * (away.toDouble() / cycle)).toLong()
            cycleRate = (moved.toDouble() * 1e9 / cycle).toLong()
            cycleAbsenceNanos = away
            val gentle = limit - limit / FALL_DIVISOR
            limit = (if (need >= limit) need else maxOf(need, gentle)).coerceIn(floor, ceiling)
        }
        parkedAt = now
        awayFrom = 0L
        moved = 0L
        return limit != before
    }

    /**
     * The kernel woke the waiting connection at [now] (the start of the loop's turn that saw it); its owner was first able to
     * refill at [absentSince]. [path] says the round trip, asked only when the wait was long enough for it to matter. True when
     * the limit changed (a wake after more than a round trip halves it).
     */
    fun woken(
        now: Long,
        absentSince: Long,
        path: RoundTrip,
    ): Boolean {
        awayFrom = absentSince
        val waited = now - parkedAt
        if (parkedAt == 0L || waited < MIN_STALL_NANOS || limit == floor) return false
        val trip = path.nanos()
        if (trip <= 0L || waited < maxOf(trip, MIN_STALL_NANOS)) return false
        limit = maxOf(floor, limit / 2)
        return true
    }

    internal companion object {
        /** Above one TLS record and one TSO segment. */
        const val FLOOR = 64L * 1024

        /** What the kernels grow their send buffers to on their own. */
        const val CEILING = 4L * 1024 * 1024

        /** The limit falls by 1 / this each cycle. */
        const val FALL_DIVISOR = 8L

        /** A wait shorter than this is never a stall, and the round trip is not asked for it. */
        const val MIN_STALL_NANOS = 1_000_000L
    }
}

/** How long a segment takes there and back on the connection's path, in nanoseconds; 0 when unknown. */
internal fun interface RoundTrip {
    fun nanos(): Long

    companion object {
        val Unknown = RoundTrip { 0L }
    }
}
