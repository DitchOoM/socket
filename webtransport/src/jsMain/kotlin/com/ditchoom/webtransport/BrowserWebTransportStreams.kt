@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.io.ByteSink
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.WriteResult
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.withTimeout
import org.khronos.webgl.Uint8Array
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Classify a stream read/write rejection [e] (the JS reason itself: coroutines' js `await()` throws it
 * as-is) — the inbound counterpart to [webTransportResetReason]. See [BrowserStreamRejection] for the rules.
 */
private fun classifyStreamRejection(e: Throwable): BrowserStreamRejection {
    val reason = e.asDynamic()
    if (reason == null) return BrowserStreamRejection.NotPeerAbort
    val code = reason.streamErrorCode
    if (reason.source == "stream" && jsTypeOf(code) == "number") {
        return BrowserStreamRejection.PeerAborted(code.unsafeCast<Double>().toLong().toUInt())
    }
    if (isNetworkErrorDomException(reason)) {
        return BrowserStreamRejection.PeerAbortedWithoutCode
    }
    if (reason.source == "session") return BrowserStreamRejection.SessionEnded
    return BrowserStreamRejection.NotPeerAbort
}

private fun isNetworkErrorDomException(reason: dynamic): Boolean =
    js("typeof DOMException === 'function' && reason instanceof DOMException && reason.name === 'NetworkError'")
        .unsafeCast<Boolean>()

/**
 * The browser WebTransport streams, bridging WHATWG `ReadableStream`/`WritableStream` onto the
 * WebTransport stream types. These implement the transport's [WebTransportIn]/[WebTransportOut]/[WebTransportBidi], the one set of
 * types the native streams answer too.
 *
 * Liveness is the QUIC idle-timeout (inside the browser), so reads default to [Deadline.UntilClosed]
 * like the native WebTransport streams; writes carry a [Deadline.Within] application deadline.
 */
private val DEFAULT_WRITE_POLICY = Deadline.Within(15.seconds)

private suspend fun readChunk(
    reader: ReadableStreamDefaultReaderJs,
    deadline: Duration,
    sessionEnd: CompletableDeferred<End>,
): Outcome<ReadBuffer> {
    val chunk =
        try {
            withTimeout(deadline) { reader.read().await() }
        } catch (t: TimeoutCancellationException) {
            throw t
        } catch (e: Throwable) {
            return Outcome.failed(classifyStreamRejection(e).toReadEnd(sessionEnd, deadline))
        }
    if (chunk.done) return Outcome.failed(End.PeerFinished)
    return Outcome.ok((chunk.value.unsafeCast<Uint8Array>()).asReadBuffer())
}

private suspend fun writeChunk(
    writer: WritableStreamDefaultWriterJs,
    buffer: ReadBuffer,
    deadline: Duration,
): WriteResult {
    val n = buffer.remaining()
    if (n == 0) return WriteResult.Wrote.of(0, 0)
    val chunk = buffer.asUint8Array(buffer.position(), n)
    try {
        withTimeout(deadline) { writer.write(chunk).await() }
    } catch (t: TimeoutCancellationException) {
        throw t
    } catch (e: Throwable) {
        // A peer STOP_SENDING → the neutral stream-scoped exception (the native backend's
        // QuicStreamException analog).
        when (val rejection = classifyStreamRejection(e)) {
            is BrowserStreamRejection.PeerAborted -> throw WebTransportStreamException(rejection.errorCode, e)
            BrowserStreamRejection.PeerAbortedWithoutCode -> throw WebTransportStreamAbortedWithoutCodeException(e)
            BrowserStreamRejection.NotPeerAbort, BrowserStreamRejection.SessionEnded -> throw e
        }
    }
    buffer.position(buffer.position() + n)
    return WriteResult.Wrote.of(n, buffer.remaining())
}

/**
 * A WHATWG abort/cancel reason carrying the WebTransport application [code] as the stream error code.
 * W3C WebTransport maps a `WebTransportError.streamErrorCode` onto RESET_STREAM / STOP_SENDING in the
 * HTTP/3 error space, so aborting the writable (or cancelling the readable) with this reason carries the
 * code to the peer. Returns `undefined` when the runtime lacks the `WebTransportError` constructor, so the
 * caller falls back to a plain abort (RESET_STREAM with code 0). Untested in-repo (no headless WT harness);
 * the fallback guarantees no regression versus a plain abort.
 */
private fun webTransportResetReason(code: Double): dynamic =
    js("typeof WebTransportError === 'function' ? new WebTransportError('stream reset', { streamErrorCode: code }) : undefined")

/** Clamp a WebTransport application error code to its 32-bit wire range, as a JS number. */
private fun Long.toStreamErrorCode(): Double = (this and 0xFFFFFFFFL).toDouble()

/** Outgoing unidirectional WebTransport stream (draft §4.1): a [WebTransportOut]. */
internal class BrowserSendStream(
    private val writer: WritableStreamDefaultWriterJs,
) : WebTransportOut {
    private var open = true
    override val isOpen: Boolean get() = open
    override val writePolicy: Deadline get() = DEFAULT_WRITE_POLICY

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = writeChunk(writer, buffer, deadline)

    /** Abort the send side (`RESET_STREAM`) carrying [errorCode] via [webTransportResetReason]. */
    override suspend fun finishWriting() = close()

    override suspend fun reset(errorCode: Long) {
        open = false
        writer.abort(webTransportResetReason(errorCode.toStreamErrorCode())).await()
    }

    /** Finish the stream cleanly (FIN) — the [WebTransportOut.finishWriting] contract for a send-only stream. */
    override suspend fun close() {
        open = false
        writer.close().await()
    }
}

/** Incoming unidirectional WebTransport stream (draft §4.1): a [WebTransportIn]. */
internal class BrowserReceiveStream(
    private val reader: ReadableStreamDefaultReaderJs,
    private val sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) : WebTransportIn {
    private var state: BrowserReadState = BrowserReadState.Reading
    override val isOpen: Boolean get() = state is BrowserReadState.Reading
    override val readPolicy: Deadline get() = Deadline.UntilClosed

    override suspend fun <R> read(
        policy: Deadline,
        block: Lent.() -> R,
    ): Outcome<R> {
        (state as? BrowserReadState.Ended)?.let { return Outcome.failed(it.end) }
        return readChunk(reader, policy.toDuration(), sessionEnd).fold(
            { it.lentTo(block).let { value -> Outcome.ok(value) } },
            {
                if (it is End) state = BrowserReadState.Ended(it)
                Outcome.failed(it)
            },
        )
    }

    /** Cancel the receive side (`STOP_SENDING`) carrying [errorCode] — the [Resettable] contract for a receive-only stream. */
    override suspend fun reset(errorCode: Long) {
        state = BrowserReadState.Ended(End.WeReset(RawCode(errorCode.toStreamErrorCode().toLong())))
        reader.cancel(webTransportResetReason(errorCode.toStreamErrorCode())).await()
    }
}

/** Bidirectional WebTransport stream (draft §4.2): a [WebTransportBidi]. */
internal class BrowserBidiStream(
    stream: WebTransportBidirectionalStreamJs,
    private val sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) : WebTransportBidi {
    private val reader = stream.readable.getReader()
    private val writer = stream.writable.getWriter()
    private var open = true
    private var readState: BrowserReadState = BrowserReadState.Reading

    override val isOpen: Boolean get() = open
    override val readPolicy: Deadline get() = Deadline.UntilClosed
    override val writePolicy: Deadline get() = DEFAULT_WRITE_POLICY

    override suspend fun <R> read(
        policy: Deadline,
        block: Lent.() -> R,
    ): Outcome<R> {
        (readState as? BrowserReadState.Ended)?.let { return Outcome.failed(it.end) }
        return readChunk(reader, policy.toDuration(), sessionEnd).fold(
            { it.lentTo(block).let { value -> Outcome.ok(value) } },
            {
                if (it is End) readState = BrowserReadState.Ended(it)
                Outcome.failed(it)
            },
        )
    }

    override suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult = writeChunk(writer, buffer, deadline)

    /** Half-close the send side (FIN) while the read side stays open for the peer's response. */
    override suspend fun finishWriting() {
        writer.close().await()
    }

    /** Abort both directions (`RESET_STREAM` + `STOP_SENDING`) carrying [errorCode]. */
    override suspend fun reset(errorCode: Long) {
        open = false
        readState = BrowserReadState.Ended(End.WeReset(RawCode(errorCode.toStreamErrorCode().toLong())))
        val reason = webTransportResetReason(errorCode.toStreamErrorCode())
        writer.abort(reason).await()
        reader.cancel(reason).await()
    }

    /** Graceful close: FIN the send side and release the read side. */
    override suspend fun close() {
        open = false
        readState = BrowserReadState.Ended(End.WeClosed(EndCode.None))
        writer.close().await()
        reader.cancel().await()
    }
}
