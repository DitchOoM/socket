@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.WebTransportAbort
import com.ditchoom.http.h3.webtransport.WebTransportAppErrorCode
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportDatagramReceive
import com.ditchoom.http.h3.webtransport.WebTransportDatagramSend
import com.ditchoom.http.h3.webtransport.WebTransportGone
import com.ditchoom.http.h3.webtransport.WebTransportIncomingStream
import com.ditchoom.http.h3.webtransport.WebTransportLife
import com.ditchoom.http.h3.webtransport.WebTransportNeverThis
import com.ditchoom.http.h3.webtransport.WebTransportNotNow
import com.ditchoom.http.h3.webtransport.WebTransportRead
import com.ditchoom.http.h3.webtransport.WebTransportReceiveStream
import com.ditchoom.http.h3.webtransport.WebTransportSendStream
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportStream
import com.ditchoom.http.h3.webtransport.WebTransportStreamCode
import com.ditchoom.http.h3.webtransport.WebTransportStreamOpen
import com.ditchoom.http.h3.webtransport.WebTransportViolation
import com.ditchoom.http.h3.webtransport.WebTransportWrite
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.asEnd
import com.ditchoom.transport.PlatformDetail
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import com.ditchoom.http.h3.webtransport.WebTransportSession as Http3Session

/**
 * The neutral [WebTransportSession] over an http3 session. The peer's streams reach [incomingBidiStreams] and
 * [incomingUniStreams] through one handler, which holds each stream open until the consumer is done with it or the
 * session ends. Reads lend QUIC's own bytes to the caller's block; nothing is copied unless the block asks.
 */
@OptIn(InternalQuicApi::class)
internal class NativeWebTransportSession(
    private val session: Http3Session,
) : WebTransportSession {
    private val bidi = Channel<WebTransportBidi>(Channel.UNLIMITED)
    private val uni = Channel<WebTransportIn>(Channel.UNLIMITED)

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
            is WebTransportStream -> bidi.send(NeutralBidiStream(incoming, session, done))
            is WebTransportReceiveStream -> uni.send(NeutralReceiveStream(incoming, session, done))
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
        get() = (session.life() as? WebTransportLife.Ended)?.end?.toCloseInfo()

    override suspend fun awaitClosed(): WebTransportCloseInfo = session.awaitEnd().toCloseInfo()

    override suspend fun awaitEnd(): End = session.awaitEnd().toEnd()

    override suspend fun openBidiStream(): WebTransportBidi =
        when (val opened = session.openStream()) {
            is WebTransportStreamOpen.Opened -> NeutralBidiStream(opened.stream, session, CompletableDeferred())
            is WebTransportStreamOpen.NotOpened -> throw opened.toException()
        }

    override suspend fun openUniStream(): WebTransportOut =
        when (val opened = session.openSendStream()) {
            is WebTransportStreamOpen.Opened -> NeutralSendStream(opened.stream)
            is WebTransportStreamOpen.NotOpened -> throw opened.toException()
        }

    override val incomingBidiStreams: Flow<WebTransportBidi> get() = bidi.receiveAsFlow()

    override val incomingUniStreams: Flow<WebTransportIn> get() = uni.receiveAsFlow()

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

private fun WebTransportStreamOpen.NotOpened.toException(): WebTransportException =
    when (this) {
        is WebTransportStreamOpen.SessionEnded ->
            WebTransportException(
                WebTransportFailure.SessionEnded(PlatformDetail.Text(end.toString())),
            )
        WebTransportStreamOpen.DeadlinePassed -> WebTransportException(WebTransportFailure.StreamOpenDeadlinePassed)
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
            try {
                withTimeout(deadline) { session.awaitEnd() }.toEnd()
            } catch (_: TimeoutCancellationException) {
                End.PeerReset(toEndCode())
            }
        else -> End.PeerReset(toEndCode())
    }

/** The draft-ietf-webtrans-http3 §9.5 stream error codes. */
private const val WT_SESSION_GONE: Long = 0x170d7b68
private const val WT_BUFFERED_STREAM_REJECTED: Long = 0x3994bd84

private fun WebTransportStreamCode.toEndCode(): EndCode =
    when (this) {
        is WebTransportStreamCode.Application -> RawCode(code.value.toLong())
        WebTransportStreamCode.SessionGone -> RawCode(WT_SESSION_GONE)
        WebTransportStreamCode.BufferedStreamRejected -> RawCode(WT_BUFFERED_STREAM_REJECTED)
        is WebTransportStreamCode.Other -> RawCode(wire)
    }

private fun WebTransportStreamCode.toException(): WebTransportException =
    when (this) {
        is WebTransportStreamCode.Application -> WebTransportStreamException(code.value)
        WebTransportStreamCode.SessionGone,
        WebTransportStreamCode.BufferedStreamRejected,
        is WebTransportStreamCode.Other,
        -> WebTransportStreamAbortedWithoutCodeException()
    }

private fun writePolicyOf(deadline: Duration): Deadline = if (deadline.isInfinite()) Deadline.UntilClosed else Deadline.Within(deadline)

private suspend inline fun <R> WebTransportReceiveStream.readNeutral(
    policy: Deadline,
    session: Http3Session,
    block: Lent.() -> R,
): Outcome<R> =
    read(policy, block).fold(
        data = { Outcome.ok(it) },
        noData = {
            when (it) {
                WebTransportRead.End.PeerFinished -> Outcome.failed(End.PeerFinished)
                is WebTransportRead.End.PeerReset -> Outcome.failed(it.code.resetEnd(session, policy.toDuration()))
                is WebTransportRead.End.SessionEnded -> Outcome.failed(it.end.toEnd())
                WebTransportRead.DeadlinePassed -> Outcome.failed(DeadlinePassed(0))
                is WebTransportRead.Broken -> throw WebTransportException(
                    WebTransportFailure.StreamBroken(PlatformDetail.Text(it.toString())),
                )
            }
        },
    )

private suspend fun WebTransportSendStream.writeNeutral(
    buffer: ReadBuffer,
    deadline: Duration,
): WriteResult {
    val length = buffer.remaining()
    return when (val written = write(buffer, policy = writePolicyOf(deadline))) {
        WebTransportWrite.Written -> WriteResult.Wrote.of(length, 0)
        is WebTransportGone.DeadlinePassed -> WriteResult.TimedOut(length)
        is WebTransportWrite.NotWritten -> refuse(written)
    }
}

private fun refuse(written: WebTransportWrite.NotWritten): Nothing =
    throw when (written) {
        WebTransportGone.Finished -> WebTransportException(WebTransportFailure.StreamSendFinished)
        is WebTransportGone.PeerStopped -> written.code.toException()
        is WebTransportGone.SessionEnded ->
            WebTransportException(
                WebTransportFailure.SessionEnded(PlatformDetail.Text(written.end.toString())),
            )
        is WebTransportGone.DeadlinePassed -> WebTransportException(WebTransportFailure.WriteDeadlinePassed)
        WebTransportNotNow.SenderBusy -> WebTransportException(WebTransportFailure.WriterBusy)
        is WebTransportNeverThis.TooLarge ->
            WebTransportException(
                WebTransportFailure.PayloadTooLarge(written.neededBytes, written.maxBytes),
            )
    }

private fun WebTransportSendStream.abort(errorCode: Long) = reset(WebTransportAppErrorCode(errorCode.toUInt()))

@OptIn(ExperimentalAtomicApi::class)
private class OpenFlag {
    private val open = AtomicInt(1)

    val isOpen: Boolean get() = open.load() == 1

    /** Whether this call is the one that closed it. */
    fun close(): Boolean = open.compareAndSet(1, 0)
}

/** A bidirectional stream: reads and writes its two directions; [done] ends the hold the session keeps on a peer's stream. */
private class NeutralBidiStream(
    private val stream: WebTransportStream,
    private val session: Http3Session,
    private val done: CompletableDeferred<Unit>,
) : WebTransportBidi {
    private val flag = OpenFlag()
    override val isOpen: Boolean get() = flag.isOpen
    override val readPolicy: Deadline get() = stream.receive.readPolicy
    override val writePolicy: Deadline get() = stream.send.writePolicy

    override suspend fun <R> read(
        policy: Deadline,
        block: Lent.() -> R,
    ): Outcome<R> = stream.receive.readNeutral(policy, session, block)

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = stream.send.writeNeutral(buffer, deadline)

    override suspend fun finishWriting() {
        when (val finished = stream.send.finish()) {
            WebTransportWrite.Written, WebTransportGone.Finished -> Unit
            is WebTransportWrite.NotWritten -> refuse(finished)
        }
    }

    override suspend fun reset(errorCode: Long) {
        stream.send.abort(errorCode)
        stream.receive.stop(WebTransportAppErrorCode(errorCode.toUInt()))
        flag.close()
        done.complete(Unit)
    }

    override suspend fun close() {
        if (flag.close()) {
            finishWriting()
            stream.receive.stop(WebTransportAppErrorCode(0u))
        }
        done.complete(Unit)
    }
}

/** The sending half of a stream this side opened. */
private class NeutralSendStream(
    private val send: WebTransportSendStream,
) : WebTransportOut {
    private val flag = OpenFlag()
    override val isOpen: Boolean get() = flag.isOpen
    override val writePolicy: Deadline get() = send.writePolicy

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = send.writeNeutral(buffer, deadline)

    override suspend fun reset(errorCode: Long) {
        send.abort(errorCode)
        flag.close()
    }

    override suspend fun finishWriting() = close()

    override suspend fun close() {
        if (flag.close()) {
            when (val finished = send.finish()) {
                WebTransportWrite.Written, WebTransportGone.Finished -> Unit
                is WebTransportWrite.NotWritten -> refuse(finished)
            }
        }
    }
}

/** A stream the peer opened to send on: held until its bytes end or reset, or the session ends. */
private class NeutralReceiveStream(
    private val receive: WebTransportReceiveStream,
    private val session: Http3Session,
    private val done: CompletableDeferred<Unit>,
) : WebTransportIn {
    private val flag = OpenFlag()
    override val readPolicy: Deadline get() = receive.readPolicy

    override suspend fun <R> read(
        policy: Deadline,
        block: Lent.() -> R,
    ): Outcome<R> {
        val result = receive.readNeutral(policy, session, block)
        // A read that ended the stream releases the session's hold on it; a deadline that passed leaves it open.
        result.fold({}, {
            if (it is End) {
                flag.close()
                done.complete(Unit)
            }
        })
        return result
    }

    override suspend fun reset(errorCode: Long) {
        receive.stop(WebTransportAppErrorCode(errorCode.toUInt()))
        flag.close()
        done.complete(Unit)
    }
}
