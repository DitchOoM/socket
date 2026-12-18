package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.CancellableContinuation

/**
 * Who may read the channel, and what a read finds. The reader reads it itself while [Idle] (the loop never does), and
 * the loop reads it while a reader waits or after one gave up ([Waiting], [Abandoned]); so the channel always has one
 * reader, and bytes keep their order. Bytes the loop reads always wait in [Ahead] for a reader to take on its own
 * thread: a wake carries no bytes, so a reader cancelled after it was woken loses none.
 */
internal sealed interface ReadState {
    /**
     * Nobody waits and nothing is read ahead: the next read reads the channel on its own thread. Which [Idle] it is
     * says whether the loop has read interest on, so a reader that has to wait knows, in the same compare-and-set that
     * publishes its wait, whether it must ask the loop for interest.
     */
    sealed interface Idle : ReadState {
        /** Read interest is on: a wait asks the loop for nothing, and the loop reads for it once bytes come. */
        data object Armed : Idle

        /** Read interest is off (the loop dropped it, or never had it): a wait asks the loop to turn it on. */
        data object Unarmed : Idle
    }

    /** A reader waits; the loop reads for it when the channel is readable, and wakes it. */
    open class Waiting(
        val reader: CancellableContinuation<Unit>,
    ) : ReadState

    /**
     * A wait with a deadline. [due] names it to that deadline: the deadline of an earlier wait that fires late finds
     * another [due] and does nothing. A wait with no deadline is a plain [Waiting], so it costs nothing extra.
     */
    class Timed(
        reader: CancellableContinuation<Unit>,
        val due: Long,
    ) : Waiting(reader)

    /** The reader that waited gave up (a deadline or a cancellation): the loop still reads, and keeps the bytes for the next read. */
    data object Abandoned : ReadState

    /**
     * Bytes read and not taken yet: the next read takes them, and leaves the state [then]. A seat has two, one per
     * [Idle], over one [Slot]: the loop fills it while the state is [Waiting] or [Abandoned], and a reader that left bytes
     * unread ([SeatReader.unread]) while it is [Idle], so it has one filler at a time, and the compare-and-set that
     * publishes it orders the fill before any read of it. One slot, so the loop dropping read interest moves the state from
     * one [Ahead] to the other and no buffer: a move decided on an older delivery still hands over the bytes there now.
     */
    class Ahead(
        val then: Idle,
        val slot: Slot,
    ) : ReadState

    /** Where a seat's bytes read ahead are, reused for all of them: nothing is allocated to keep them. */
    class Slot {
        lateinit var buffer: PlatformBuffer
    }

    /**
     * A receiver ([com.ditchoom.transport.receiveFrames]) has the connection for good: the loop reads whenever the channel
     * is readable and hands the bytes to it on its own thread. No reader waits or reads inline again.
     */
    data object Pushing : ReadState

    /** The peer finished sending. */
    data object Finished : ReadState

    /** The channel failed or closed: every read from now fails with [cause]. */
    class Failed(
        val cause: Throwable,
    ) : ReadState
}

/** A second read started while one waited: reads are one at a time. */
internal class ConcurrentRead : IllegalStateException("a read is already waiting on this socket")

/** The loop found the read state where only a reader puts it: the seat's hand-off is broken. */
internal class ReadOutOfTurn : IllegalStateException("the loop delivered bytes while no read was owed them")

/** Bytes were left unread with no read just returned: only the bytes of the last read can go back. */
internal class UnreadOutOfTurn : IllegalStateException("bytes left unread that the last read did not return")
