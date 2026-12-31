package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.NoLimitReason

/** What the seat's owner asks of one connection's socket to keep its unsent bytes in the kernel within the limit. */
internal interface UnsentSocket {
    /** Stops writes (Linux) or the writable event (Darwin) at [bytes] unsent (`TCP_NOTSENT_LOWAT`). False when the kernel refused. */
    fun setUnsentLowat(bytes: Int): Boolean

    /** The bytes the kernel holds that were never sent, or -1 when it cannot say. */
    fun unsent(): Long

    /** The smoothed round trip in nanoseconds, 0 when unknown. */
    fun roundTripNanos(): Long

    /** The seat left its loop: hold nothing of the socket any more (a duplicated descriptor is closed). Idempotent. */
    fun release() = Unit
}

/** What the limit tells the connection's observer: nothing is built or asked of the kernel unless [watched]. */
internal interface UnsentTold {
    val watched: Boolean

    fun moved(
        limit: Long,
        rate: Long,
        absenceNanos: Long,
    )

    fun waited(
        unsent: Long,
        limit: Long,
    )

    fun seen(unsent: Long)

    object Silent : UnsentTold {
        override val watched: Boolean get() = false

        override fun moved(
            limit: Long,
            rate: Long,
            absenceNanos: Long,
        ) = Unit

        override fun waited(
            unsent: Long,
            limit: Long,
        ) = Unit

        override fun seen(unsent: Long) = Unit
    }
}

/**
 * Who keeps one connection's unsent bytes within its limit ([UnsentRule]), fixed when the socket opens. Every method is the
 * queue owner's, one thread at a time, like the gathers; none allocates.
 */
internal sealed interface UnsentLimit {
    /** How many of [asked] bytes may go to the kernel now; 0 means wait for the kernel's wake. */
    fun allow(asked: Long): Long

    /** The kernel took [bytes]. */
    fun wrote(bytes: Long)

    /** The connection begins to wait at [now] (the loop's clock): the cycle that ends sets the limit. */
    fun parked(now: Long)

    /** The kernel woke the waiting connection at [now]; its owner could first have refilled it at [absentSince]. */
    fun woken(
        now: Long,
        absentSince: Long,
    )

    /** The most unsent bytes this limit saw the kernel hold. */
    val peakUnsent: Long

    /** The limit now, in bytes; 0 where there is none. */
    val limit: Long

    /** The bytes the kernel holds that were never sent, or -1 when it cannot say. */
    fun unsentNow(): Long

    /** The seat left its loop: the limit asks nothing more of the socket. */
    fun release() = Unit

    /** The platform's own behaviour, for [why]: nothing is limited and nothing is asked. */
    class PlatformKept(
        val why: NoLimitReason,
    ) : UnsentLimit {
        override fun allow(asked: Long): Long = asked

        override fun wrote(bytes: Long) = Unit

        override fun parked(now: Long) = Unit

        override fun woken(
            now: Long,
            absentSince: Long,
        ) = Unit

        override fun unsentNow(): Long = -1L

        override val peakUnsent: Long get() = 0L
        override val limit: Long get() = 0L
    }

    /** Behaviour common to the two that limit: the rule, the socket, and what is told. */
    sealed class Kept(
        protected val rule: UnsentRule,
        protected val socket: UnsentSocket,
        protected val told: UnsentTold,
    ) : UnsentLimit,
        RoundTrip {
        private var toldLimit = rule.limit

        override val peakUnsent: Long get() = rule.peakUnsent
        override val limit: Long get() = rule.limit

        override fun nanos(): Long = socket.roundTripNanos()

        override fun unsentNow(): Long = socket.unsent()

        override fun release() = socket.release()

        override fun wrote(bytes: Long) = rule.wrote(bytes)

        /** The kernel's option for [limit] changed: set it, and say so when the move was a quarter or more. */
        protected fun moved() {
            applyLowat()
            val now = rule.limit
            if (kotlin.math.abs(now - toldLimit) * 4 >= toldLimit) {
                toldLimit = now
                told.moved(now, rule.cycleRate, rule.cycleAbsenceNanos)
            }
        }

        /** Sets `TCP_NOTSENT_LOWAT` for the rule's limit. */
        protected abstract fun applyLowat()

        protected fun snapshot() {
            if (!told.watched) return
            val unsent = socket.unsent()
            if (unsent >= 0) {
                rule.sawUnsent(unsent)
                told.seen(unsent)
                told.waited(unsent, rule.limit)
            }
        }
    }

    /**
     * Linux and Android: `TCP_NOTSENT_LOWAT` is the limit. The kernel stops a write at it and wakes the writer when the unsent
     * bytes fall below half of it, so nothing is asked of the kernel per write.
     */
    class KernelKept(
        rule: UnsentRule,
        socket: UnsentSocket,
        told: UnsentTold = UnsentTold.Silent,
    ) : Kept(rule, socket, told) {
        init {
            applyLowat()
        }

        override fun applyLowat() {
            socket.setUnsentLowat(rule.limit.toInt())
        }

        override fun allow(asked: Long): Long = asked

        override fun parked(now: Long) {
            if (rule.parked(now)) moved()
            snapshot()
        }

        override fun woken(
            now: Long,
            absentSince: Long,
        ) {
            if (rule.woken(now, absentSince, this)) moved()
        }
    }

    /**
     * Darwin: `TCP_NOTSENT_LOWAT` only moves the writable event (to half the limit), so the limit is a byte allowance here,
     * refreshed from the kernel's connection info when it is used up. After a wake the first half needs no question: the kernel
     * just said at most half is left.
     */
    class Counted(
        rule: UnsentRule,
        socket: UnsentSocket,
        told: UnsentTold = UnsentTold.Silent,
    ) : Kept(rule, socket, told) {
        private var room = rule.limit

        init {
            applyLowat()
        }

        override fun applyLowat() {
            socket.setUnsentLowat((rule.limit / 2).toInt())
        }

        override fun allow(asked: Long): Long {
            // The allowance is what was free when it was last asked; the kernel has drained since. Asked again only when it would
            // not cover this write, so a write is never split at a stale allowance (one question for about each limit's worth of
            // bytes, and for each write larger than the limit).
            if (room < asked) {
                val unsent = socket.unsent()
                if (unsent < 0L) {
                    // The kernel will not say: this connection runs unlimited until it does, never stuck.
                    room = maxOf(room, rule.limit)
                } else {
                    rule.sawUnsent(unsent)
                    told.seen(unsent)
                    val fresh = rule.limit - unsent
                    if (room <= 0L) {
                        room = fresh
                        // The very line the kernel wakes at, so a wait is never answered at once.
                        if (room <= rule.limit / 2) {
                            room = 0L
                            return 0L
                        }
                    } else if (fresh > room) {
                        room = fresh
                    }
                }
            }
            return if (room < asked) room else asked
        }

        override fun wrote(bytes: Long) {
            room -= bytes
            rule.wrote(bytes)
        }

        override fun parked(now: Long) {
            if (rule.parked(now)) moved()
            snapshot()
        }

        override fun woken(
            now: Long,
            absentSince: Long,
        ) {
            if (rule.woken(now, absentSince, this)) moved()
            room = rule.limit / 2
        }
    }
}
