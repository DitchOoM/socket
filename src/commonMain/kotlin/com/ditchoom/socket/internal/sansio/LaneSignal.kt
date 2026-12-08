package com.ditchoom.socket.internal.sansio

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Runs a parked lane again. Called once per park, by the [LaneSignal.post] that found it parked. */
internal fun interface Rouse {
    fun rouse()
}

/** A named point in [LaneSignal] where a test holds one thread so another can run. */
internal fun interface SignalPause {
    fun at(point: Int)

    companion object {
        val None = SignalPause { }

        /** A poster read the state and has not yet tried its compare-and-set. */
        const val POST_READ = 1

        /** The lane stored its rouse and has not yet tried to park. */
        const val PARK_STORED = 2
    }
}

/**
 * Events for one lane: any thread [post]s bits, the one lane takes them. The state is one word: the bits posted since
 * the lane last took them, or [PARKED] (the lane is waiting and nothing is posted). A post that finds the lane parked
 * replaces [PARKED] with its bits in the same compare-and-set and rouses it; so the lane cannot be parked while bits
 * are pending, which is the lost wake-up, and is roused exactly once per park.
 *
 * Lock-free and allocation-free.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LaneSignal(
    private val pause: SignalPause = SignalPause.None,
) {
    private val state = AtomicInt(0)

    /** Written by the lane before the compare-and-set that parks it; read by the post that unparks it. */
    private var parked: Rouse = Idle

    /** Adds [bits] (non-zero, below [PARKED]); rouses the lane if it was parked. Any thread. */
    fun post(bits: Int) {
        while (true) {
            val s = state.load()
            pause.at(SignalPause.POST_READ)
            if (s == PARKED) {
                val r = parked
                if (state.compareAndSet(PARKED, bits)) {
                    r.rouse()
                    return
                }
            } else {
                val n = s or bits
                if (n == s || state.compareAndSet(s, n)) return
            }
        }
    }

    /** The bits posted since the last take, or zero. Lane only. */
    fun take(): Int = state.exchange(0)

    /**
     * The bits posted since the last take; or, when there are none, zero after parking: [rouse] then runs once, at the
     * next [post]. Lane only, and never while parked.
     */
    fun takeOrPark(rouse: Rouse): Int {
        parked = rouse
        pause.at(SignalPause.PARK_STORED)
        while (true) {
            val s = state.load()
            if (s != 0) {
                if (state.compareAndSet(s, 0)) return s
            } else if (state.compareAndSet(0, PARKED)) {
                return 0
            }
        }
    }

    /** Whether the lane is parked now. For tests. */
    val isParked: Boolean get() = state.load() == PARKED

    private object Idle : Rouse {
        override fun rouse() = Unit
    }

    companion object {
        /** Not a bit: the lane is parked. */
        const val PARKED = 1 shl 30
    }
}
