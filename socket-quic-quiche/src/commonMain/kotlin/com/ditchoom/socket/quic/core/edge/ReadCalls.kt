package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.conn.HeldTake
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.OpEndWhy
import com.ditchoom.socket.quic.core.observe.OpKind
import com.ditchoom.socket.quic.core.stream.InHand
import kotlin.time.Duration

/**
 * A read of [stream] through [lend]: parks until the stream has [need] bytes in one piece, its end, or [bound]; after
 * the connection's end, what it held for the stream. [unread] says what becomes of the bytes the read's block leaves.
 */
internal suspend fun CoreConnection.readNext(
    lend: ReadLend,
    stream: QuicStreamId,
    bound: Duration,
    place: CallerPlace,
    need: Int,
    unread: Unread,
): ReadNext {
    when (lend.now()) {
        is ReadHold.Idle -> Unit
        is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
        is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
        is ReadHold.SpentLent,
        -> return lend.notIdle(need)
    }
    val mark = ops.mark(OpKind.ScopedRead)
    // No cancellation handler is installed, as one makes every resume allocate: a cancelled caller withdraws here.
    var came = ReadReturn.Cancelled
    try {
        return lend.parked(bound, place, mark, need, unread).also {
            came = ReadReturn.Answered
            ops.took(mark, stream.id, it)
        }
    } finally {
        when (came) {
            ReadReturn.Cancelled -> lend.withdrawn().also { ops.ended(mark, stream.id, OpEndWhy.Cancelled) }
            ReadReturn.Answered -> Unit
        }
    }
}

/**
 * What a read of [stream] after the connection's end gets: the next piece of what the end held for the stream, when it
 * has the [need] bytes; the stream's end, or the close.
 */
internal fun CoreConnection.afterEnd(
    stream: QuicStreamId,
    need: Int,
): ReadNext =
    when (val held = edge.take(stream)) {
        is HeldTake.Bytes ->
            if (held.buffer.remaining() < need) {
                // The pieces the end holds are not joined: this one stays the next, for a read that needs no more.
                edge.putBack(stream, held.buffer)
                unmetAfterEnd()
            } else {
                ReadNext.Held(held.buffer)
            }
        is HeldTake.Finished -> ReadNext.Ended(ScopedRead.End.PeerFinished)
        is HeldTake.Reset -> ReadNext.Ended(ScopedRead.End.PeerReset(held.code))
        is HeldTake.Closed -> ReadNext.Ended(ScopedRead.End.ConnectionEnded(endNow()))
    }

/** What a read after the connection's end is answered when fewer bytes are kept in one piece than it needs. */
internal fun CoreConnection.unmetAfterEnd(): ReadNext = ReadNext.Unmet(ScopedRead.End.ConnectionEnded(endNow()))

/** Whether a read's caller still has to take bytes it was handed. */
internal fun ReadLend.inHand(): InHand =
    when (now()) {
        is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent -> InHand.Yes
        is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.EndedKept, is ReadHold.Passing, is ReadHold.Leaving,
        is ReadHold.Left, is ReadHold.Spent,
        -> InHand.No
    }

private fun CoreConnection.endNow() =
    when (val end = end()) {
        is EdgeEnd.Ended -> publicEndOf(end.end)
        is EdgeEnd.Open -> publicEndOf(ConnEnd.Released)
    }

/**
 * A read's block is done with [bytes] the connection's end held for [stream]: what it left goes back to the end's
 * held bytes when [unread] keeps it, and is freed otherwise.
 */
internal fun EdgeState.heldDone(
    stream: QuicStreamId,
    bytes: ReadBuffer,
    unread: Unread,
) {
    when (unread) {
        Unread.Kept -> if (bytes.remaining() > 0 && bytes is PlatformBuffer) putBack(stream, bytes) else bytes.freeIfNeeded()
        Unread.Dropped -> bytes.freeIfNeeded()
    }
    returned(stream)
}

/**
 * Any thread, after the end: a read left [rest] of what it took of [stream], which the next read of the stream takes
 * first. Freed when nothing is held for the stream any more.
 */
internal fun EdgeState.putBack(
    stream: QuicStreamId,
    rest: PlatformBuffer,
) {
    when (val now = end()) {
        is EdgeEnd.Open -> rest.freeIfNeeded()
        is EdgeEnd.Ended -> now.held.back(stream, rest)
    }
}
