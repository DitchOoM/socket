package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.PlatformBuffer
import kotlinx.coroutines.CancellableContinuation

/**
 * Who may read the channel, and what a read finds. The reader reads it itself while [Idle] (the loop never does), and
 * the loop reads it while a reader waits or after one gave up ([Waiting], [Abandoned]); so the channel always has one
 * reader, and bytes keep their order. Bytes the loop reads always wait in [Ahead] for a reader to take on its own
 * thread: a wake carries no bytes, so a reader cancelled after it was woken loses none.
 */
internal sealed interface ReadState {
    /** Nobody waits and nothing is read ahead: the next read reads the channel on its own thread. */
    data object Idle : ReadState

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
     * Bytes read and not taken yet: the next read takes them. A seat has one, reused for every delivery (so nothing is
     * allocated): the loop fills it while the state is [Waiting] or [Abandoned], and a reader that left bytes unread
     * ([SeatReader.unread]) while it is [Idle]; the compare-and-set that publishes it orders the fill before any read of it.
     */
    class Ahead : ReadState {
        lateinit var buffer: PlatformBuffer
    }

    /** The peer finished sending. */
    data object Finished : ReadState

    /** The channel failed or closed: every read from now fails with [cause]. */
    class Failed(
        val cause: Throwable,
    ) : ReadState
}
