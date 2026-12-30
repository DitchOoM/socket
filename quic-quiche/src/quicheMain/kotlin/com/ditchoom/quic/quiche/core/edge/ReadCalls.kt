package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.HeldLend
import com.ditchoom.quic.quiche.core.conn.HeldOver
import com.ditchoom.quic.quiche.core.conn.HeldTake
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.InHand
import kotlin.time.Duration

/**
 * A read through [lend]: parks until the stream has the bytes it [want]s in one piece, its end, or [bound]; after the
 * connection's end, what it held for the stream. It makes no frame of its own: the park is its last call, and the caller
 * takes the answer ([ReadInbox.took]) after it.
 */
internal suspend fun CoreConnection.readNext(
    lend: ReadLend,
    bound: Duration,
    place: CallerPlace,
    want: ReadWant,
    question: Question,
): ReadNext {
    when (lend.now()) {
        // While the ended connection's bytes are put to rest the read waits for them, which is moments.
        is ReadHold.Idle, is ReadHold.BeingRested.Alone -> Unit
        is ReadHold.BeingRested.For, is ReadHold.BeingRested.LetGo, is ReadHold.BeingRested.ToReceiver -> return lend.notIdle(want.need)
        is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
        is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
        is ReadHold.SpentLent,
        -> return lend.notIdle(want.need)
    }
    return lend.parked(bound, place, ops.id(), want, question)
}

/**
 * What a read of [stream] after the connection's end gets: the next of what the end held for the stream, when that is [need] bytes at least; the
 * stream's end, or the close.
 */
internal fun CoreConnection.afterEnd(
    stream: QuicStreamId,
    need: Int,
): ReadNext =
    when (val held = edge.lend(stream, need)) {
        is HeldTake.Bytes -> ReadNext.Held(held.buffer)
        is HeldLend.Short -> unmetAfterEnd(stream)
        is HeldTake.Busy -> ReadNext.Busy
        is HeldOver -> ReadNext.Ended(readEnd(held))
    }

/** What a read of [stream] after the connection's end is answered when all that is left is fewer bytes than it needs. */
internal fun CoreConnection.unmetAfterEnd(stream: QuicStreamId): ReadNext = ReadNext.Unmet(readEnd(edge.over(stream)))

/** How a stream that was [over] as its connection ended is told: its own end when it had one, else the connection's. */
internal fun CoreConnection.readEnd(over: HeldOver): ScopedRead.End =
    when (over) {
        is HeldOver.Finished -> ScopedRead.End.PeerFinished
        is HeldOver.Reset -> ScopedRead.End.PeerReset(over.code)
        is HeldOver.Closed -> ScopedRead.End.ConnectionEnded(publicEndNow())
    }

/** Whether a read's caller still has to take bytes it was handed. */
internal fun ReadHoldCell.inHand(): InHand =
    when (now()) {
        is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent -> InHand.Yes
        is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
        is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent,
        -> InHand.No
    }

/** The connection's end as reads are told it; one still open let the stream go. */
internal fun CoreConnection.publicEndNow(): QuicConnectionEnd =
    when (val end = end()) {
        is EdgeEnd.Ended -> publicEndOf(end.end)
        is EdgeEnd.Open -> publicEndOf(ConnEnd.Released)
    }

/**
 * A read's block is done with [bytes], a copy of what the connection's end held for [stream]: it is freed, and what the block left of it is the next
 * read's when [unread] keeps it.
 */
internal fun EdgeState.heldDone(
    stream: QuicStreamId,
    bytes: ReadBuffer,
    unread: Unread,
) {
    val left =
        when (unread) {
            Unread.Kept -> bytes.remaining()
            Unread.Dropped -> 0
        }
    bytes.freeIfNeeded()
    when (val now = end()) {
        is EdgeEnd.Open -> Unit
        is EdgeEnd.Ended -> now.held.back(stream, left)
    }
    returned(stream)
}
