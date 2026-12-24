@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.Clocks
import com.ditchoom.io.loop.Nanos
import com.ditchoom.quic.quiche.core.time.ClockBase
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The system's clock for a test's loops, which the test holds while it keeps a caller inside a connection: from [hold] to [letGo] only
 * [moveOn] moves it. A caller's stay ends after a long step ([com.ditchoom.quic.quiche.core.sched.ServeStay]), so on the system's clock
 * alone a slow host decides whether the caller or the loop serves what came meanwhile. Deadlines keep running: [clocks] is never held.
 */
internal class HeldClock : RigClock {
    private sealed interface Reading {
        data object Runs : Reading

        class Held(
            val at: Nanos,
        ) : Reading
    }

    private val reading = AtomicReference<Reading>(Reading.Runs)

    override val clocks: Clocks get() = Clocks.System

    override fun now(): Nanos =
        when (val now = reading.load()) {
            is Reading.Runs -> MonotonicClock.now()
            is Reading.Held -> now.at
        }

    override fun base(): ClockBase = MonotonicClock.base()

    fun hold() = reading.store(Reading.Held(now()))

    /** [nanos] pass, for whoever reads the held clock from here on. */
    fun moveOn(nanos: Long) = reading.store(Reading.Held(now() + nanos))

    fun letGo() = reading.store(Reading.Runs)
}
