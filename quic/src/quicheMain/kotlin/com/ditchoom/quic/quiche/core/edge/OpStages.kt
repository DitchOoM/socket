package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.OpLog
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpEndWhy
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.observe.OpOutcome
import com.ditchoom.quic.quiche.core.observe.OpPlace

/** [Hand.answer], recorded as [mark]'s wake on [ops]. */
internal fun <A : HandAnswer> Hand<A>.answer(
    given: A,
    ops: OpLog,
    mark: OpMark,
    stream: Long,
): Landed = ops.woken(mark, stream) { answer(given) }

/** [Hand.answer] with [ahead], recorded as [mark]'s wake on [ops]. */
internal inline fun <A : HandAnswer> Hand<A>.answer(
    given: A,
    ops: OpLog,
    mark: OpMark,
    stream: Long,
    crossinline ahead: () -> Unit,
): Landed = ops.woken(mark, stream) { answer(given) { ahead() } }

/** Hands the close [work] makes to the connection, unless it ended, and waits for its end: one close operation. */
internal suspend inline fun CoreConnection.closed(work: () -> ConnWork): EdgeEnd.Ended {
    val mark = ops.mark(OpKind.Close)
    ops.submitted(mark, 0L) { if (edge.closed.isCompleted) OpPlace.AfterEnd else placed(work(), CallerPlace.HandToLoop) }
    return edge.closedByCaller().also {
        ops.resumed(mark, 0L)
        ops.completed(mark, 0L, OpOutcome.Closed, 0L)
    }
}

/** Why [failure] ended an operation. */
internal fun whyEnded(failure: OpFailure): OpEndWhy =
    when (failure) {
        is OpFailure.DeadlinePassed -> OpEndWhy.DeadlinePassed
        is Raised.ConnEnded, is Raised.PastClose -> OpEndWhy.ConnectionEnded
        is Raised.StreamClosed -> OpEndWhy.StreamClosed
        is Raised -> OpEndWhy.Failed
    }

/** The caller of the read [mark] runs on with [answer], and takes it. */
internal fun OpLog.took(
    mark: OpMark,
    stream: Long,
    answer: ReadAnswer,
) {
    resumed(mark, stream)
    when (answer) {
        is ReadAnswer.Data -> completed(mark, stream, OpOutcome.Data, answer.buffer.remaining().toLong())
        is ReadAnswer.End -> completed(mark, stream, OpOutcome.Finished, 0L)
        is ReadAnswer.Reset -> completed(mark, stream, OpOutcome.Reset, 0L)
        is ReadAnswer.Failed -> ended(mark, stream, whyEnded(answer.failure))
        is ReadAnswer.Cancelled -> ended(mark, stream, OpEndWhy.Cancelled)
    }
}

/** The caller of the write [mark] runs on with [answer]; [written] is what quiche took of its bytes. */
internal fun OpLog.took(
    mark: OpMark,
    stream: Long,
    answer: WriteAnswer,
    written: Int,
) {
    resumed(mark, stream)
    when (answer) {
        is WriteAnswer.Written -> completed(mark, stream, OpOutcome.Written, written.toLong())
        is WriteAnswer.Failed -> ended(mark, stream, whyEnded(answer.failure))
        is WriteAnswer.Cancelled -> ended(mark, stream, OpEndWhy.Cancelled)
    }
}

/** The caller of the open [mark] runs on with [answer]; [opened] is the stream it made. */
internal fun OpLog.took(
    mark: OpMark,
    answer: OpenAnswer,
    opened: Long,
) {
    resumed(mark, 0L)
    when (answer) {
        is OpenAnswer.Opened -> completed(mark, opened, OpOutcome.Opened, opened)
        is OpenAnswer.Failed -> ended(mark, 0L, whyEnded(answer.failure))
        is OpenAnswer.Cancelled -> ended(mark, 0L, OpEndWhy.Cancelled)
    }
}

/** The caller of the scoped read [mark] runs on with [next], and takes it. */
internal fun OpLog.took(
    mark: OpMark,
    stream: Long,
    next: ReadNext,
) {
    resumed(mark, stream)
    when (next) {
        is ReadNext.Lent -> completed(mark, stream, OpOutcome.Data, next.bytes.remaining().toLong())
        is ReadNext.Held -> completed(mark, stream, OpOutcome.Data, next.bytes.remaining().toLong())
        is ReadNext.Ended -> tookEnd(mark, stream, next.end)
        is ReadNext.Unmet -> tookEnd(mark, stream, next.end)
        is ReadNext.DeadlinePassed -> ended(mark, stream, OpEndWhy.DeadlinePassed)
        is ReadNext.Closed -> ended(mark, stream, OpEndWhy.StreamClosed)
        is ReadNext.Cancelled -> ended(mark, stream, OpEndWhy.Cancelled)
        is ReadNext.Busy -> ended(mark, stream, OpEndWhy.Failed)
        is ReadNext.Refused -> ended(mark, stream, whyEnded(next.failure))
    }
}

private fun OpLog.tookEnd(
    mark: OpMark,
    stream: Long,
    end: ScopedRead.End,
) = when (end) {
    is ScopedRead.End.PeerFinished -> completed(mark, stream, OpOutcome.Finished, 0L)
    is ScopedRead.End.PeerReset -> completed(mark, stream, OpOutcome.Reset, 0L)
    is ScopedRead.End.ConnectionEnded -> ended(mark, stream, OpEndWhy.ConnectionEnded)
}

/** The caller of the datagram receive [mark] runs on with [answer]. */
internal fun OpLog.took(
    mark: OpMark,
    answer: ReceiveAnswer,
) {
    resumed(mark, 0L)
    when (answer) {
        is ReceiveAnswer.Arrived -> completed(mark, 0L, OpOutcome.Received, answer.buffer.remaining().toLong())
        is ReceiveAnswer.Ended -> ended(mark, 0L, OpEndWhy.ConnectionEnded)
        is ReceiveAnswer.Failed -> ended(mark, 0L, whyEnded(answer.failure))
        is ReceiveAnswer.Cancelled -> ended(mark, 0L, OpEndWhy.Cancelled)
    }
}

/** The caller of the datagram batch [mark] runs on with [answer]. */
internal fun OpLog.took(
    mark: OpMark,
    answer: BatchAnswer,
) {
    resumed(mark, 0L)
    when (answer) {
        is BatchAnswer.Taken -> completed(mark, 0L, OpOutcome.Received, 0L)
        is BatchAnswer.Ended -> ended(mark, 0L, OpEndWhy.ConnectionEnded)
        is BatchAnswer.Failed -> ended(mark, 0L, whyEnded(answer.failure))
        is BatchAnswer.Cancelled -> ended(mark, 0L, OpEndWhy.Cancelled)
    }
}
