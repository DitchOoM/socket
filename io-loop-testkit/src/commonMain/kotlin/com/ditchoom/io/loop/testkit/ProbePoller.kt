package com.ditchoom.io.loop.testkit

import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.NextDue
import com.ditchoom.io.loop.Poller
import com.ditchoom.io.loop.ReadyTokens
import com.ditchoom.io.loop.SocketRef
import com.ditchoom.io.loop.WakeCause
import com.ditchoom.io.loop.WriteInterest
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * The poller [LoopContract] hands the loop under test: [inner] with its wakes, waits and closes counted, and a gate that
 * holds the loop's next wait at its door (after the loop decided to block, before it blocks) until the suite opens it.
 * Holding there is how the suite forces news to land in the window a lost wakeup lives in.
 */
class ProbePoller(
    private val inner: Poller,
) : Poller {
    private val wakeCount = AtomicInt(0)
    private val waitCount = AtomicInt(0)
    private val closeCount = AtomicInt(0)
    private val gate = AtomicInt(OPEN)

    val wakes: Int get() = wakeCount.load()
    val waits: Int get() = waitCount.load()
    val closes: Int get() = closeCount.load()

    /** Whether a wait is held at the gate now. */
    val holding: Boolean get() = gate.load() == HOLDING

    /** The next wait that may block (one with a deadline in the future, or none) stops at the gate. */
    fun holdNextWait() = gate.store(ARMED)

    /** The held wait goes on into [inner]. */
    fun release() = gate.store(OPEN)

    override fun add(
        socket: SocketRef,
        token: Int,
    ) = inner.add(socket, token)

    override fun remove(token: Int) = inner.remove(token)

    override fun interest(
        token: Int,
        write: WriteInterest,
    ) = inner.interest(token, write)

    override fun await(
        until: NextDue,
        ready: ReadyTokens,
        now: Nanos,
    ): WakeCause {
        waitCount.incrementAndFetch()
        val blocks = until.fold(none = { true }, due = { it > now.value })
        if (blocks && gate.compareAndSet(ARMED, HOLDING)) {
            while (gate.load() == HOLDING) pauseMillis(1)
        }
        return inner.await(until, ready, now)
    }

    override fun wake() {
        wakeCount.incrementAndFetch()
        inner.wake()
    }

    override fun close() {
        closeCount.incrementAndFetch()
        inner.close()
    }

    private companion object {
        const val OPEN = 0
        const val ARMED = 1
        const val HOLDING = 2
    }
}
