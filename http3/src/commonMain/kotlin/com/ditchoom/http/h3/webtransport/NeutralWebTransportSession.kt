@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class, ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Arrival
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Lent
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.StreamOpen
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.Busy
import com.ditchoom.outcome.BusyKind
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.TooLarge
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.asEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportCloseInfo
import com.ditchoom.webtransport.WebTransportException
import com.ditchoom.webtransport.WebTransportFailure
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportSession
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.webtransport.WebTransportStreamCode
import com.ditchoom.webtransport.end
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import com.ditchoom.http.h3.webtransport.WebTransportReceiveStream as RichReceive
import com.ditchoom.http.h3.webtransport.WebTransportSendStream as RichSend
import com.ditchoom.http.h3.webtransport.WebTransportSession as Http3Session
import com.ditchoom.http.h3.webtransport.WebTransportStream as RichBidi

/**
 * The neutral [WebTransportSession] over an http3 session: its streams are the io stream halves, opened and accepted through
 * [com.ditchoom.io.BidiStreams] and [com.ditchoom.io.UniStreams]. The peer's streams reach [acceptEach] and [acceptUniEach] through
 * one handler, which holds each stream open until the block that took it returns or the session ends.
 *
 * Reads copy the bytes QUIC holds into the block's lent buffer (a [ChunkedReads] source over the rich read): the rich stream
 * family beside this one lends QUIC's own bytes in place.
 */
@OptIn(InternalQuicApi::class)
internal class NeutralWebTransportSession(
    private val session: Http3Session,
) : WebTransportSession {
    private class Held<S>(
        val stream: S,
        val done: CompletableDeferred<Unit>,
    )

    private val bidi = Channel<Held<WebTransportStream>>(Channel.UNLIMITED)
    private val uni = Channel<Held<WebTransportReceiveStream>>(Channel.UNLIMITED)

    // Hosts the one call that hands the peer's streams over; it ends with the session, which ends with its connection at the latest.
    private val scope = CoroutineScope(SupervisorJob())

    init {
        scope.launch {
            try {
                session.handleStreams { hold(this) }
            } finally {
                bidi.close()
                uni.close()
            }
        }
    }

    private suspend fun hold(incoming: WebTransportIncomingStream) {
        val done = CompletableDeferred<Unit>()
        when (incoming) {
            is RichBidi -> bidi.send(Held(NeutralStream(incoming, session), done))
            is RichReceive -> uni.send(Held(NeutralReceiveStream(incoming, session), done))
        }
        coroutineScope {
            val ended =
                launch {
                    session.awaitEnd()
                    done.complete(Unit)
                }
            done.await()
            ended.cancel()
        }
    }

    override val isClosed: Boolean get() = session.life() is WebTransportLife.Ended

    override val closeInfo: WebTransportCloseInfo?
        get() =
            when (val now = session.life()) {
                is WebTransportLife.Ended -> now.end.toCloseInfo()
                is WebTransportLife.Open, is WebTransportLife.Draining -> null
            }

    override suspend fun awaitClosed(): WebTransportCloseInfo = session.awaitEnd().toCloseInfo()

    override suspend fun awaitEnd(): End = session.awaitEnd().toEnd()

    override suspend fun open(wait: Deadline): StreamOpen<WebTransportStream> =
        when (val opened = session.openStream(wait)) {
            is WebTransportStreamOpen.Opened -> StreamOpen.Opened(NeutralStream(opened.stream, session))
            is WebTransportStreamOpen.NotOpened -> opened.toNeutral()
        }

    override suspend fun openUni(wait: Deadline): StreamOpen<WebTransportSendStream> =
        when (val opened = session.openSendStream(wait)) {
            is WebTransportStreamOpen.Opened -> StreamOpen.Opened(NeutralSendStream(opened.stream, session))
            is WebTransportStreamOpen.NotOpened -> opened.toNeutral()
        }

    override suspend fun acceptEach(each: suspend (Arrival<WebTransportStream>) -> Unit): End = accepting(bidi, each)

    override suspend fun acceptUniEach(each: suspend (Arrival<WebTransportReceiveStream>) -> Unit): End = accepting(uni, each)

    // Each stream's block runs on its own coroutine; the stream is released when it returns. The loop ends with the session.
    private suspend fun <S> accepting(
        from: Channel<Held<S>>,
        each: suspend (Arrival<S>) -> Unit,
    ): End {
        coroutineScope {
            for (held in from) {
                launch {
                    try {
                        each(Arrival.Confirmed(held.stream))
                    } finally {
                        held.done.complete(Unit)
                    }
                }
            }
        }
        return session.awaitEnd().toEnd()
    }

    override suspend fun sendDatagram(payload: ReadBuffer) {
        while (true) {
            when (val sent = session.datagrams.send(payload)) {
                WebTransportDatagramSend.Queued -> return
                is WebTransportNotNow.QueueFull -> sent.awaitRoom()
                is WebTransportNeverThis.TooLarge -> throw WebTransportException(
                    WebTransportFailure.PayloadTooLarge(sent.neededBytes, sent.maxBytes),
                )
                is WebTransportGone.SessionEnded -> throw WebTransportException(
                    WebTransportFailure.SessionEnded(PlatformDetail.Text(sent.end.toString())),
                )
                WebTransportGone.SessionNotEstablished -> throw WebTransportException(WebTransportFailure.SessionNotEstablished)
                WebTransportGone.NotNegotiated -> throw WebTransportException(WebTransportFailure.DatagramsNotEnabled)
            }
        }
    }

    override suspend fun <R> receiveDatagram(block: Lent.() -> R): Outcome<R> =
        when (val received = session.datagrams) {
            is SessionDatagrams.Queued ->
                received.receive(block).fold(
                    received = { Outcome.ok(it) },
                    notReceived = {
                        when (it) {
                            is WebTransportDatagramReceive.SessionEnded -> Outcome.failed(it.end.toEnd())
                            WebTransportDatagramReceive.ReceiverBusy -> throw WebTransportException(
                                WebTransportFailure.DatagramReceiverBusy,
                            )
                        }
                    },
                )
            // Datagrams a handler takes as they arrive are never queued for a receive: there is none to wait for.
            is SessionDatagrams.Direct -> Outcome.failed(End.PeerFinished)
        }

    override suspend fun close(
        code: UInt,
        reason: String,
    ) {
        when (val made = WebTransportClose.of(code, reason)) {
            is WebTransportCloseOf.Made -> session.close(made.close)
            is WebTransportCloseOf.ReasonTooLong -> throw WebTransportException(WebTransportFailure.CloseReasonTooLong(made.bytes))
        }
    }
}

/**
 * How the session ended, in the library's own ends: a close keeps its code; a lost connection, a violation or a reset does not look like one.
 * A violation that is not HTTP/3 framing has no exact [End.Violated], so it answers [End.Lost].
 */
@OptIn(InternalQuicApi::class)
internal fun WebTransportSessionEnd.toEnd(): End =
    when (this) {
        is WebTransportSessionEnd.ByPeer -> End.PeerClosed(RawCode(close.code.toLong()), PeerReason.of(close.reason))
        is WebTransportSessionEnd.ByLocal -> End.WeClosed(RawCode(close.code.toLong()))
        is WebTransportSessionEnd.AbortedByPeer -> End.PeerReset(code)
        is WebTransportSessionEnd.AbortedByLocal ->
            when (val why = why) {
                is WebTransportAbort.HandlerFailed -> End.Threw(why.thrown)
                else -> End.WeReset(EndCode.None)
            }
        is WebTransportSessionEnd.PeerViolated ->
            when (val violation = violation) {
                is WebTransportViolation.Framing -> violation.violation
                else -> End.Lost(LossKind.Other)
            }
        is WebTransportSessionEnd.ConnectionEnded -> end.asEnd()
    }

private fun WebTransportSessionEnd.toCloseInfo(): WebTransportCloseInfo =
    when (this) {
        is WebTransportSessionEnd.ByPeer -> WebTransportCloseInfo(close.code, close.reason)
        is WebTransportSessionEnd.ByLocal -> WebTransportCloseInfo(close.code, close.reason)
        is WebTransportSessionEnd.AbortedByPeer,
        is WebTransportSessionEnd.AbortedByLocal,
        is WebTransportSessionEnd.PeerViolated,
        is WebTransportSessionEnd.ConnectionEnded,
        -> WebTransportCloseInfo()
    }

private fun WebTransportStreamOpen.NotOpened.toNeutral(): StreamOpen.NotOpened =
    when (this) {
        is WebTransportStreamOpen.SessionEnded -> StreamOpen.NotOpened.ConnectionEnded(end.toEnd())
        WebTransportStreamOpen.DeadlinePassed -> StreamOpen.NotOpened.DeadlinePassed
    }

/**
 * A peer's reset with WT_SESSION_GONE says the session ended, and its end may still be on its way (the CONNECT stream's
 * capsule): answer the session's end, waiting for it within [deadline]; none by then, the reset itself.
 */
private suspend fun WebTransportStreamCode.resetEnd(
    session: Http3Session,
    deadline: Duration,
): End =
    when (this) {
        WebTransportStreamCode.SessionGone ->
            when (val ended = withTimeoutOrNull(deadline) { session.awaitEnd() }) {
                null -> End.PeerReset(end)
                else -> ended.toEnd()
            }
        else -> End.PeerReset(end)
    }

private fun policyOf(wait: Duration): Deadline = if (wait.isInfinite()) Deadline.UntilClosed else Deadline.Within(wait)

/** One direction of a stream: open, or over as [end] says, which every later call answers. */
private sealed interface Direction {
    data object Open : Direction

    class Over(
        val end: End,
    ) : Direction
}

/** The sending half of a stream: its direction's state beside the rich stream's own. */
private class NeutralSendStream(
    private val rich: RichSend,
    private val session: Http3Session,
) : WebTransportSendStream {
    private val direction = AtomicReference<Direction>(Direction.Open)

    override val writePolicy: Deadline get() = rich.writePolicy

    override val scopedSends: ScopedSends = ScopedSends({ session.bufferFactory }) { buffer, wait -> write(buffer, wait) }

    // Settles the direction as over with [end]; the first end stays.
    private fun over(end: End): End {
        while (true) {
            val now = direction.load()
            if (now is Direction.Over) return now.end
            if (direction.compareAndSet(now, Direction.Over(end))) return end
        }
    }

    private suspend fun write(
        buffer: ReadBuffer,
        wait: Duration,
    ): Outcome<Unit> {
        when (val now = direction.load()) {
            is Direction.Over -> return Outcome.failed(now.end)
            Direction.Open -> Unit
        }
        val length = buffer.remaining()
        return when (val written = rich.write(buffer, policy = policyOf(wait))) {
            // The rich write reads in place and never moves the cursor; a scoped send takes the bytes, so it moves past them.
            WebTransportWrite.Written -> {
                buffer.position(buffer.position() + length)
                Outcome.ok(Unit)
            }
            is WebTransportWrite.NotWritten -> Outcome.failed(refused(written))
        }
    }

    // The failure a refused write or finish answers; a gone direction stays gone.
    private fun refused(written: WebTransportWrite.NotWritten): com.ditchoom.outcome.Failure =
        when (written) {
            WebTransportGone.Finished -> over(End.WeFinished)
            is WebTransportGone.PeerStopped -> over(End.PeerReset(written.code.end))
            is WebTransportGone.SessionEnded -> over(written.end.toEnd())
            is WebTransportGone.DeadlinePassed -> DeadlinePassed(written.bytesTaken)
            WebTransportNotNow.SenderBusy -> Busy(BusyKind.Sender)
            is WebTransportNeverThis.TooLarge ->
                TooLarge(
                    written.neededBytes.toIntOrThrow().toLong(),
                    written.maxBytes.toIntOrThrow().toLong(),
                )
        }

    override suspend fun closeWrite(): Outcome<Unit> {
        when (val now = direction.load()) {
            is Direction.Over -> return if (now.end === End.WeFinished) Outcome.ok(Unit) else Outcome.failed(now.end)
            Direction.Open -> Unit
        }
        return when (val finished = rich.finish()) {
            WebTransportWrite.Written -> {
                over(End.WeFinished)
                Outcome.ok(Unit)
            }
            is WebTransportWrite.NotWritten -> {
                val why = refused(finished)
                if (why === End.WeFinished) Outcome.ok(Unit) else Outcome.failed(why)
            }
        }
    }

    override fun reset(code: WebTransportAppErrorCode) {
        if (over(End.WeReset(code.end)) is End.WeReset) rich.reset(code)
    }
}

/** The receiving half of a stream. */
private class NeutralReceiveStream(
    private val rich: RichReceive,
    private val session: Http3Session,
) : WebTransportReceiveStream {
    private val direction = AtomicReference<Direction>(Direction.Open)

    override val readPolicy: Deadline get() = rich.readPolicy

    private val source =
        object : ChunkReads {
            override suspend fun next(deadline: Duration): Any {
                when (val now = direction.load()) {
                    is Direction.Over -> return now.end
                    Direction.Open -> Unit
                }
                val wait = policyOf(deadline)
                return rich.read(wait) { copy(session.bufferFactory) }.fold(
                    data = { it },
                    noData = { none ->
                        when (none) {
                            WebTransportRead.End.PeerFinished -> over(End.PeerFinished)
                            is WebTransportRead.End.PeerReset -> over(none.code.resetEnd(session, deadline))
                            is WebTransportRead.End.SessionEnded -> over(none.end.toEnd())
                            WebTransportRead.DeadlinePassed -> DeadlinePassed(0)
                            is WebTransportRead.Broken -> over(End.Lost(LossKind.Other))
                        }
                    },
                )
            }
        }

    override val scopedReads: ScopedReads = ChunkedReads(source, memory = session.bufferFactory)

    private fun over(end: End): End {
        while (true) {
            val now = direction.load()
            if (now is Direction.Over) return now.end
            if (direction.compareAndSet(now, Direction.Over(end))) return end
        }
    }

    override fun stop(code: WebTransportAppErrorCode) {
        if (over(End.WeClosed(code.end)) is End.WeClosed) rich.stop(code)
    }
}

/** A bidirectional stream: its two halves, which the stream's own verbs reach. */
private class NeutralStream(
    rich: RichBidi,
    session: Http3Session,
) : WebTransportStream {
    override val send: WebTransportSendStream = NeutralSendStream(rich.send, session)
    override val receive: WebTransportReceiveStream = NeutralReceiveStream(rich.receive, session)
}

/** The session as the neutral [WebTransportSession], for code that holds the rich one (a server's offer handler). */
fun Http3Session.neutral(): WebTransportSession = NeutralWebTransportSession(this)
