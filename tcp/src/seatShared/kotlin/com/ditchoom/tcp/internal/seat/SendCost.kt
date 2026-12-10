@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.loop.HostSetting
import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.LoopClock
import com.ditchoom.transport.loop.hostSetting

/** What a link's gather write costs: [Cheap] (write at once) or [Dear] (batch the writers in a turn). */
internal enum class SendCostLevel { Cheap, Dear }

/**
 * A link's send cost, as the seat's gather `write`/`writev` calls show it. Read by any writer; fed only by the queue's
 * owner, one thread at a time.
 */
internal sealed interface SendCost {
    val level: SendCostLevel

    /** Owner: whether this gather's call is timed. */
    fun due(): Boolean

    /** Owner: the call took [nanos]. */
    fun record(nanos: Long)

    /** The clock the owner times a due gather with. */
    val clock: LoopClock

    /** A level that never moves: the forced modes. */
    class Fixed(
        override val level: SendCostLevel,
    ) : SendCost {
        override val clock: LoopClock get() = LoopClock.System

        override fun due() = false

        override fun record(nanos: Long) = Unit
    }

    /**
     * One in [SAMPLE_EVERY] gathers is timed; the first [WARMUP] samples (a cold JIT and a cold socket) are dropped; the
     * rest feed an exponentially smoothed cost (gain 1/[GAIN]) in a plain field: no allocation. The level goes [Dear]
     * at [DEAR_NANOS] or more and back to [Cheap] at [CHEAP_NANOS] or less, and holds between, so a cost near either
     * does not flap it.
     *
     * Measured per gather call, in total (12-07, TcpBurst, 16 B writes): Windows about 10 µs a send; macOS about
     * 3.6 µs a write; Linux about 0.7 µs a write. A turn that packs the writers wins where a send is dear (Windows
     * 4.76x, macOS 1.12x) and loses 8-9% where it is cheap (Linux).
     */
    class Smoothed(
        override val clock: LoopClock,
        start: SendCostLevel,
    ) : SendCost {
        /**
         * A plain field, read by every writer: a volatile read costs a load-acquire on ARM (Android, Apple) per write,
         * and nothing here needs it. A writer that reads a stale level takes the previous level's path once, which is
         * correct either way (a Cheap write goes at once, a Dear one waits a turn), and the next gather sees the
         * owner's update. Only the owner writes it, one thread at a time.
         */
        override var level = start
            private set

        private var untilDue = SAMPLE_EVERY
        private var warm = 0

        /** Seeded on [start]'s side of the band, so the first samples correct a wrong guess rather than make the first one. */
        private var smoothed = if (start == SendCostLevel.Dear) DEAR_NANOS else 0L

        override fun due(): Boolean {
            if (--untilDue > 0) return false
            untilDue = SAMPLE_EVERY
            return true
        }

        override fun record(nanos: Long) {
            if (warm < WARMUP) {
                warm++
                return
            }
            smoothed += (nanos - smoothed) / GAIN
            val now = level
            if (now == SendCostLevel.Cheap && smoothed >= DEAR_NANOS) {
                level = SendCostLevel.Dear
            } else if (now == SendCostLevel.Dear && smoothed <= CHEAP_NANOS) {
                level = SendCostLevel.Cheap
            }
        }
    }

    companion object {
        /**
         * Where a new link on [osName] (`os.name`) starts: [SendCostLevel.Dear] on Windows (~10 µs a send) and macOS
         * (~3.6 µs a write), [SendCostLevel.Cheap] on Linux (Android reports it, ~0.7 µs) and any OS not named. The
         * samples correct a wrong guess.
         */
        fun startFor(osName: String): SendCostLevel =
            if (osName.startsWith("Windows", ignoreCase = true) || osName.startsWith("Mac OS", ignoreCase = true)) {
                SendCostLevel.Dear
            } else {
                SendCostLevel.Cheap
            }

        val platformStart: SendCostLevel by lazy(LazyThreadSafetyMode.PUBLICATION) {
            when (val os = hostSetting("os.name")) {
                is HostSetting.Set -> startFor(os.value)
                HostSetting.Unset -> SendCostLevel.Cheap
            }
        }

        const val SAMPLE_EVERY = 64
        const val WARMUP = 8
        const val GAIN = 4
        const val DEAR_NANOS = 3_000L
        const val CHEAP_NANOS = 1_500L
    }
}
