package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.stream.Retry
import com.ditchoom.quic.quiche.core.stream.ShutdownSide
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable
import kotlinx.coroutines.Runnable
import kotlin.time.Duration

/** Resets a stream both ways with [code], inside the connection: the peer stops sending and its sends are refused. */
internal class ResetWork(
    private val stream: QuicStreamId,
    private val code: QuicAppErrorCode,
) : ConnWork() {
    override fun run(inside: Inside) = inside.streams.resetBothWays(stream, code)

    override fun gone(end: ConnEnd) = Unit
}

/**
 * Inside: resets [stream], which has our sending side, with [code]: RESET_STREAM for ours and STOP_SENDING for the
 * peer's, unless the stream has none.
 */
internal fun StreamTable.resetBothWays(
    stream: QuicStreamId,
    code: QuicAppErrorCode,
) {
    stopReading(stream, code)
    io.shutdown(stream, ShutdownSide.Write, code.value, AbortWhy.AppAsked)
    sendReset(stream, code)
}

/**
 * Inside: our sending direction of [stream] ended in a reset made by a caller, not by a write. A send queue's feed parked for
 * room has nothing left to wait for, and quiche reports no more room on a reset stream, so nothing else would wake it:
 * the feed lets go now, and the stream's entry with it.
 */
private fun StreamTable.sendReset(
    stream: QuicStreamId,
    code: QuicAppErrorCode,
) {
    sendEnded(stream, Side.Reset(code))
    val parked = writerOf(stream)
    if (parked is OutboxFeed && parked.retry(this) == Retry.Settled) unpark(stream, parked)
}

/** Resets our sending direction of a stream with [code] (RESET_STREAM), inside the connection. */
internal class ResetSendWork(
    private val stream: QuicStreamId,
    private val code: QuicAppErrorCode,
) : ConnWork() {
    override fun run(inside: Inside) {
        inside.streams.io.shutdown(stream, ShutdownSide.Write, code.value, AbortWhy.AppAsked)
        inside.streams.sendReset(stream, code)
    }

    override fun gone(end: ConnEnd) = Unit
}

/** Sets how our sends on a stream are scheduled against the connection's other streams, inside the connection. */
internal class PrioritizeWork(
    private val stream: QuicStreamId,
    private val priority: StreamPriority,
) : ConnWork() {
    // A stream quiche already let go answers Done as success; any other refusal leaves the stream as it was scheduled.
    override fun run(inside: Inside) {
        inside.streams.io.prioritize(stream, priority)
    }

    override fun gone(end: ConnEnd) = Unit
}

/** Stops the peer's sending direction of a stream with [code] (STOP_SENDING), inside the connection. */
internal class StopWork(
    private val stream: QuicStreamId,
    private val code: QuicAppErrorCode,
    private val why: AbortWhy = AbortWhy.AppAsked,
) : ConnWork() {
    override fun run(inside: Inside) = inside.streams.stopReading(stream, code, why)

    override fun gone(end: ConnEnd) = Unit
}

/** Inside: wakes [stream]'s parked read to look at what is held, and runs [nothing] when it held nothing: see [StreamTable.looked]. */
internal class LookWork(
    private val stream: QuicStreamId,
    private val nothing: Runnable,
) : ConnWork() {
    override fun run(inside: Inside) = inside.streams.looked(stream, nothing)

    // The connection ended: its end answers the parked read with what it held.
    override fun gone(end: ConnEnd) = Unit
}

/** Abandons the receiving direction of a stream its caller closed: what still arrives is dropped. */
internal class AbandonWork(
    private val stream: QuicStreamId,
) : ConnWork() {
    override fun run(inside: Inside) = inside.streams.abandon(stream)

    override fun gone(end: ConnEnd) = Unit
}

/**
 * Inside: [stream], which a cancelled block gave up, is reset with [code] once the [queued] bytes its callers queued are
 * acknowledged, or after [within]; [release] frees what its queue still holds when that happens.
 */
internal class ResetAfterAckWork(
    private val stream: QuicStreamId,
    private val code: QuicAppErrorCode,
    private val queued: Long,
    private val within: Duration,
    private val release: Runnable,
) : ConnWork() {
    override fun run(inside: Inside) {
        val streams = inside.streams
        val slots = inside.slots
        val deadline = inside.now() + within.inWholeNanoseconds
        slots.resetsAfterAck.add(stream, deadline, queued) {
            release.run()
            streams.io.shutdown(stream, ShutdownSide.Write, code.value, AbortWhy.AppAsked)
            streams.sendReset(stream, code)
        }
    }

    override fun gone(end: ConnEnd) = release.run()
}
