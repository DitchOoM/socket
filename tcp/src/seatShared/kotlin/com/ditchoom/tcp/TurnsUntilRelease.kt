@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.tcp

import kotlinx.coroutines.sync.Mutex
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Turns on something a connection holds until it is over (what its TLS keeps): one [use] at a time, and [free] exactly once, after the last
 * of them. A class to extend, so that who holds it needs no object more for each idle connection. [releaseHeld] and the end of a turn are steps on one state, so whichever comes second frees: a release never relies on who has the
 * turn, or waits for it, to look again. Who waits for a turn may be cancelled at any moment, also as it is handed the turn; it owes nothing.
 */
internal abstract class TurnsUntilRelease {
    private enum class Now { Idle, InUse, InUseAndReleased, Released }

    private val now = AtomicReference(Now.Idle)

    /** Who is next. It says nothing of [now], which alone decides who frees. */
    private val order = Mutex()

    /** Gives back what is held: called once, with no turn under way and none to come. */
    protected abstract fun free()

    /** Any thread: whether [releaseHeld] was called, so no turn begins any more. */
    val isReleased: Boolean get() = now.load().let { it == Now.InUseAndReleased || it == Now.Released }

    /** [call] in a turn of its own, after those before it; [released] instead once there is nothing left to use. */
    suspend inline fun <T> use(
        released: () -> T,
        call: () -> T,
    ): T {
        order.lock()
        return inTurn(released, call)
    }

    /** As [use], but [busy] while another has the turn: it never waits. */
    inline fun <T> useNow(
        busy: () -> T,
        released: () -> T,
        call: () -> T,
    ): T = if (order.tryLock()) inTurn(released, call) else busy()

    private inline fun <T> inTurn(
        released: () -> T,
        call: () -> T,
    ): T {
        if (!begun()) return released()
        try {
            return call()
        } finally {
            leave()
        }
    }

    /** Who has the lock begins its turn, or lets go of the lock when there will be none. */
    private fun begun(): Boolean {
        if (now.compareAndSet(Now.Idle, Now.InUse)) return true
        order.unlock()
        return false
    }

    private fun leave() {
        try {
            if (!now.compareAndSet(Now.InUse, Now.Idle)) {
                now.store(Now.Released)
                free()
            }
        } finally {
            order.unlock()
        }
    }

    /** Any thread, any number of times: no turn begins from now on, and what was held is freed, here or by the turn under way as it ends. */
    fun releaseHeld() {
        while (true) {
            when (now.load()) {
                Now.Idle -> if (now.compareAndSet(Now.Idle, Now.Released)) return free()
                Now.InUse -> if (now.compareAndSet(Now.InUse, Now.InUseAndReleased)) return
                Now.InUseAndReleased, Now.Released -> return
            }
        }
    }
}
