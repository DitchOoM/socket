package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ByteSink
import com.ditchoom.buffer.flow.ByteSource
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.HalfCloseable
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.Resettable
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.http.h3.webtransport.SessionDatagrams
import com.ditchoom.http.h3.webtransport.WebTransportAppErrorCode
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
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
import com.ditchoom.http.h3.webtransport.WebTransportWrite
import com.ditchoom.http.h3.webtransport.read
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import com.ditchoom.http.h3.webtransport.WebTransportSession as Http3Session

/**
 * The neutral [WebTransportSession] over an http3 session. The peer's streams reach [incomingBidiStreams] and
 * [incomingUniStreams] through one handler, which holds each stream open until the consumer is done with it or the
 * session ends. Reads copy the lent bytes into a buffer the caller owns.
 */
internal class NativeWebTransportSession(
    private val session: Http3Session,
    scope: CoroutineScope,
) : WebTransportSession {
    private val bidi = Channel<ByteStream>(Channel.UNLIMITED)
    private val uni = Channel<ByteSource>(Channel.UNLIMITED)

    init {
        scope.launch {
            try {
                session.handleStreams { incoming -> hold(incoming) }
            } finally {
                bidi.close()
                uni.close()
            }
        }
    }

    private suspend fun hold(incoming: WebTransportIncomingStream) {
        val done = CompletableDeferred<Unit>()
        when (incoming) {
            is WebTransportStream -> bidi.send(NeutralBidiStream(incoming, done))
            is WebTransportReceiveStream -> uni.send(NeutralReceiveStream(incoming, done))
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

    override suspend fun openBidiStream(): ByteStream =
        when (val opened = session.openStream()) {
            is WebTransportStreamOpen.Opened -> NeutralBidiStream(opened.stream, CompletableDeferred())
            is WebTransportStreamOpen.NotOpened -> throw opened.toException()
        }

    override suspend fun openUniStream(): ByteSink =
        when (val opened = session.openSendStream()) {
            is WebTransportStreamOpen.Opened -> NeutralSendStream(opened.stream)
            is WebTransportStreamOpen.NotOpened -> throw opened.toException()
        }

    override val incomingBidiStreams: Flow<ByteStream> get() = bidi.receiveAsFlow()

    override val incomingUniStreams: Flow<ByteSource> get() = uni.receiveAsFlow()

    override suspend fun sendDatagram(payload: ReadBuffer) {
        while (true) {
            when (val sent = session.datagrams.send(payload)) {
                WebTransportDatagramSend.Sent -> return
                is WebTransportNotNow.QueueFull -> sent.awaitRoom()
                is WebTransportNeverThis.TooLarge -> throw WebTransportException(
                    "datagram of ${sent.neededBytes} bytes exceeds ${sent.maxBytes}",
                )
                is WebTransportGone.SessionEnded -> throw WebTransportException("the session ended: ${sent.end}")
                WebTransportGone.SessionNotEstablished -> throw WebTransportException("the session is not established")
                WebTransportGone.NotNegotiated -> throw WebTransportException(WebTransportFailure.DatagramsNotEnabled)
            }
        }
    }

    override val datagrams: Flow<ReadBuffer>
        get() =
            when (val received = session.datagrams) {
                is SessionDatagrams.Queued ->
                    flow {
                        while (true) {
                            val next = received.receive { lent -> lent.copied() }
                            val buffer = next.fold({ it }, { return@flow })
                            emit(buffer)
                        }
                    }
                is SessionDatagrams.Direct -> emptyFlow()
            }

    override suspend fun close(
        code: UInt,
        reason: String,
    ) {
        when (val made = WebTransportClose.of(code, reason)) {
            is WebTransportCloseOf.Made -> session.close(made.close)
            is WebTransportCloseOf.ReasonTooLong -> throw WebTransportException("close reason of ${made.bytes} bytes is too long")
        }
    }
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
        is WebTransportStreamOpen.SessionEnded -> WebTransportException("the session ended: $end")
        WebTransportStreamOpen.DeadlinePassed -> WebTransportException("the peer's stream limit held the open past its deadline")
    }

/** The bytes lent for one read, as a buffer the caller owns. */
private fun ReadBuffer.copied(): ReadBuffer =
    BufferFactory.Default.allocate(remaining()).also {
        it.write(this)
        it.resetForRead()
    }

private fun WebTransportStreamCode.toException(): WebTransportException =
    when (this) {
        is WebTransportStreamCode.Application -> WebTransportStreamException(code.value)
        WebTransportStreamCode.SessionGone,
        WebTransportStreamCode.BufferedStreamRejected,
        is WebTransportStreamCode.Other,
        -> WebTransportStreamAbortedWithoutCodeException()
    }

private fun readPolicyOf(deadline: Duration): ReadPolicy =
    if (deadline.isInfinite()) ReadPolicy.UntilClosed else ReadPolicy.Bounded(deadline)

private fun writePolicyOf(deadline: Duration): WritePolicy =
    if (deadline.isInfinite()) WritePolicy.UntilClosed else WritePolicy.Bounded(deadline)

private suspend fun WebTransportReceiveStream.readNeutral(deadline: Duration): ReadResult =
    read(readPolicyOf(deadline)) { lent -> lent.copied() }.fold(
        data = { ReadResult.Data(it) },
        noData = {
            when (it) {
                WebTransportRead.End.PeerFinished -> ReadResult.End
                is WebTransportRead.End.PeerReset -> ReadResult.Reset
                is WebTransportRead.End.SessionEnded ->
                    when (it.end) {
                        is WebTransportSessionEnd.ByPeer, is WebTransportSessionEnd.ByLocal -> ReadResult.End
                        else -> ReadResult.Reset
                    }
                WebTransportRead.DeadlinePassed -> throw WebTransportException("the read deadline passed")
                is WebTransportRead.Broken -> throw WebTransportException("the stream is broken: $it")
            }
        },
    )

private suspend fun WebTransportSendStream.writeNeutral(
    buffer: ReadBuffer,
    deadline: Duration,
): BytesWritten {
    val length = buffer.remaining()
    refuse(write(buffer, policy = writePolicyOf(deadline)))
    return BytesWritten(length)
}

private fun refuse(written: WebTransportWrite) {
    when (written) {
        WebTransportWrite.Written -> Unit
        is WebTransportWrite.NotWritten ->
            throw when (written) {
                WebTransportGone.Finished -> WebTransportException("the stream's sending side is finished")
                is WebTransportGone.PeerStopped -> written.code.toException()
                is WebTransportGone.SessionEnded -> WebTransportException("the session ended: ${written.end}")
                is WebTransportGone.DeadlinePassed -> WebTransportException("the write deadline passed")
                WebTransportNotNow.SenderBusy -> WebTransportException("another write is in flight on the stream")
                is WebTransportNeverThis.TooLarge ->
                    WebTransportException(
                        "a write of ${written.neededBytes} bytes exceeds ${written.maxBytes}",
                    )
            }
    }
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
    private val done: CompletableDeferred<Unit>,
) : ByteStream,
    HalfCloseable,
    Resettable {
    private val flag = OpenFlag()
    override val isOpen: Boolean get() = flag.isOpen
    override val readPolicy: ReadPolicy get() = stream.receive.readPolicy
    override val writePolicy: WritePolicy get() = stream.send.writePolicy

    override suspend fun read(deadline: Duration): ReadResult = stream.receive.readNeutral(deadline)

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten = stream.send.writeNeutral(buffer, deadline)

    override suspend fun shutdownSend() {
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
            shutdownSend()
            stream.receive.stop(WebTransportAppErrorCode(0u))
        }
        done.complete(Unit)
    }
}

/** The sending half of a stream this side opened. */
private class NeutralSendStream(
    private val send: WebTransportSendStream,
) : ByteSink,
    Resettable {
    private val flag = OpenFlag()
    override val isOpen: Boolean get() = flag.isOpen
    override val writePolicy: WritePolicy get() = send.writePolicy

    override suspend fun write(
        buffer: ReadBuffer,
        deadline: Duration,
    ): BytesWritten = send.writeNeutral(buffer, deadline)

    override suspend fun reset(errorCode: Long) {
        send.abort(errorCode)
        flag.close()
    }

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
    private val done: CompletableDeferred<Unit>,
) : ByteSource {
    private val flag = OpenFlag()
    override val isOpen: Boolean get() = flag.isOpen
    override val readPolicy: ReadPolicy get() = receive.readPolicy

    override suspend fun read(deadline: Duration): ReadResult {
        val result = receive.readNeutral(deadline)
        if (result !is ReadResult.Data) {
            flag.close()
            done.complete(Unit)
        }
        return result
    }
}
