package com.ditchoom.tcp

import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** How many callers may wait on one lane's handshakes at once. */
internal const val HANDSHAKE_CALLERS = 64

/** How many handshakes whose caller left may still hold a thread on one lane (a trust check that does not return) before it refuses more. */
internal const val HANDSHAKE_LEFT_BEHIND = 128

/**
 * The seats handshakes run in: one lane for the dials of a process and one for its accepts, which share nothing.
 *
 * A seat belongs to the caller that waits for the handshake, and is free the moment that caller leaves (its budget rang, or it was
 * cancelled). The thread it leaves behind (a trust check that blocks cannot be called back) is counted apart, and no longer takes a
 * seat from anyone: when [leftBehindCap] of them are still out, the lane refuses the next handshake at once, typed, and never makes
 * it wait for them. The most threads a lane has at any time is [callers] plus the left behind, which are [leftBehindCap] and the
 * handshakes that were left while the lane was at its cap.
 */
internal class HandshakeLane(
    private val callers: Int = HANDSHAKE_CALLERS,
    private val leftBehindCap: Int = HANDSHAKE_LEFT_BEHIND,
) {
    /** One token per free seat: a caller takes one to wait for its handshake, and a token a cancelled take had extracted goes back. */
    private val seats: Channel<Unit> =
        Channel<Unit>(callers, onUndeliveredElement = { seatsFree(it) }).also { free -> repeat(callers) { free.trySend(Unit) } }

    private fun seatsFree(token: Unit) {
        seats.trySend(token)
    }

    private val left = AtomicInteger(0)

    /** Handshakes whose caller left and whose thread has not returned yet. */
    val leftBehind: Int get() = left.get()

    /** A seat for one handshake: waits (cancellably, so within the caller's budget) while [callers] others hold theirs; refuses while the lane is at its cap of left-behind threads. */
    suspend fun admit(): Seat {
        if (left.get() >= leftBehindCap) throw TransportException(TlsFault.SetupFailed(TlsSetupStep.HandshakeThread))
        seats.receive()
        return Seat()
    }

    /** One handshake's seat, and what becomes of its thread. */
    inner class Seat {
        private val held = AtomicBoolean(true)
        private val thread = AtomicInteger(RUNNING)

        /** The caller is done waiting, with the answer or without: its seat is free, and a thread still running is counted as left behind. */
        fun callerLeft() {
            if (held.compareAndSet(true, false)) seatsFree(Unit)
            if (thread.compareAndSet(RUNNING, LEFT_BEHIND)) left.incrementAndGet()
        }

        /** The handshake's coroutine ended, and its thread is free. */
        fun threadReturned() {
            if (thread.getAndSet(RETURNED) == LEFT_BEHIND) left.decrementAndGet()
        }
    }

    private companion object {
        const val RUNNING = 0
        const val LEFT_BEHIND = 1
        const val RETURNED = 2
    }
}

/** The lanes of a process: dials and accepts do not share a seat. */
internal class HandshakeLanes(
    val dials: HandshakeLane = HandshakeLane(),
    val accepts: HandshakeLane = HandshakeLane(),
) {
    companion object {
        val Process = HandshakeLanes()
    }
}
