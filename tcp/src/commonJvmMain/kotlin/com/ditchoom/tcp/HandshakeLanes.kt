package com.ditchoom.tcp

import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsSetupStep
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** How many callers may wait on one lane's handshakes at once. */
internal const val HANDSHAKE_CALLERS = 64

/** How many handshakes whose caller left may still hold a thread on one lane (a trust check that does not return) before it refuses more. */
internal const val HANDSHAKE_LEFT_BEHIND = 128

/**
 * The seats handshakes run in: one lane for the dials of a process and one for its accepts, which share nothing.
 *
 * A handshake has a seat while there is work for it (sealing, opening, a trust check), not while it waits for the peer ([Turns]): peers that
 * say nothing keep no seat from the ones that do. A seat belongs to the caller that waits for the handshake, and is free the moment that caller leaves (its budget rang, or it was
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

    /** The seats of one handshake, one after the other: it begins in [first], which its caller waited for. */
    inner class Turns(
        first: Seat,
    ) {
        private val now = AtomicReference<Turn>(Turn.Working(first))

        /** Waits for the peer with [wait], in no seat, and for the next seat after it. Only the handshake calls this. */
        suspend fun <T> away(wait: suspend () -> T): T {
            when (val turn = now.get()) {
                is Turn.Working ->
                    // A caller that leaves now finds this turn and gives its seat back itself; the handshake is cancelled then.
                    if (now.compareAndSet(turn, Turn.Away)) {
                        turn.seat.threadReturned()
                        turn.seat.callerLeft()
                    }
                Turn.Away, is Turn.Left -> Unit
            }
            val came = wait()
            if (now.get() === Turn.Away) {
                val seat = admit()
                if (!now.compareAndSet(Turn.Away, Turn.Working(seat))) {
                    seat.threadReturned()
                    seat.callerLeft()
                }
            }
            return came
        }

        /** The caller is done waiting, with the answer or without. */
        fun callerLeft() {
            while (true) {
                val turn = now.get()
                val left =
                    when (turn) {
                        is Turn.Working -> Turn.Left.InASeat(turn.seat)
                        Turn.Away -> Turn.Left.Away
                        is Turn.Left -> return
                    }
                if (!now.compareAndSet(turn, left)) continue
                if (turn is Turn.Working) turn.seat.callerLeft()
                return
            }
        }

        /** The handshake's coroutine ended, and its thread is free. */
        fun threadReturned() {
            when (val turn = now.get()) {
                is Turn.Working -> turn.seat.threadReturned()
                is Turn.Left.InASeat -> turn.seat.threadReturned()
                Turn.Away, Turn.Left.Away -> Unit
            }
        }
    }

    /** Where a handshake is between its seats. */
    private sealed interface Turn {
        class Working(
            val seat: Seat,
        ) : Turn

        /** It waits for the peer, or for its next seat. */
        data object Away : Turn

        /** Its caller left, and it takes no seat any more. */
        sealed interface Left : Turn {
            /** Its thread was in [seat] then. */
            class InASeat(
                val seat: Seat,
            ) : Left

            data object Away : Left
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
