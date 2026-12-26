@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.OneShot
import com.ditchoom.sansio.after
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What a [ReadBufferSource] of one connection does with the buffers it keeps while the connection is quiet. */
internal sealed interface WhenQuiet {
    /** Keeps them for the next read, however long that takes. */
    data object Keeps : WhenQuiet

    /** Gives them back to the factory between one and two times [QUIET] after the last buffer came back; its timer sleeps on [on]. */
    class GivesBack(
        val clock: Clock,
        val on: CoroutineContext,
    ) : WhenQuiet

    companion object {
        val QUIET: Duration = 1.seconds
    }
}

/**
 * Runs [trim] once a connection's pool was quiet for a while. One timer at most, set by the first buffer that comes back and set again only
 * while more do: a busy connection sets one each [WhenQuiet.QUIET] and not one for each message, a quiet one has none.
 */
internal class QuietTrim(
    private val config: WhenQuiet.GivesBack,
    private val trim: () -> Unit,
) {
    private sealed interface Timer {
        data object None : Timer

        data object Over : Timer
    }

    private inner class Waiting(
        private val seen: Int,
    ) : Timer,
        LaneWake {
        @Volatile
        var shot = OneShot.None

        override fun wake() {
            if (timer.load() !== this) return
            // First no timer, then the trim: a buffer that comes back between the two sets the next one.
            if (returns != seen) return arm(this)
            if (timer.compareAndSet(this, Timer.None)) trim()
        }
    }

    private val timer = AtomicReference<Timer>(Timer.None)

    /** How many buffers came back. Two threads may count one between them: it moves all the same. */
    @Volatile
    private var returns = 0

    /** Any thread, after a buffer came back to the pool. */
    fun cameBack() {
        returns++
        if (timer.load() === Timer.None) arm(Timer.None)
    }

    private fun arm(instead: Timer) {
        val next = Waiting(returns)
        if (!timer.compareAndSet(instead, next)) return
        next.shot = config.clock.wakeAt(config.clock.now().after(WhenQuiet.QUIET), config.on, next)
        // Closed meanwhile, or it rang already.
        if (timer.load() !== next) next.shot.cancel()
    }

    /** Any thread: no timer is left, and none is set from now on. */
    fun close() {
        val was = timer.exchange(Timer.Over)
        if (was is Waiting) was.shot.cancel()
    }
}
