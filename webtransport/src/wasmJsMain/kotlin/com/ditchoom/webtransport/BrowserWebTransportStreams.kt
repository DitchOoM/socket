@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.io.ExperimentalIoApi::class,
    ExperimentalWasmJsInterop::class,
)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.ChunkedReads
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.chunk.ChunkReads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Whether [e] is a `WebTransportError` with `source === "stream"` and a numeric `streamErrorCode`. */
private fun jsHasStreamErrorCode(e: JsAny): Boolean = js("e.source === 'stream' && typeof e.streamErrorCode === 'number'")

/** Whether [e] is a `WebTransportError` with `source === "session"`. */
private fun jsIsSessionSource(e: JsAny): Boolean = js("e.source === 'session'")

/** The `streamErrorCode` of [e]; only meaningful when [jsHasStreamErrorCode] holds. */
private fun jsStreamErrorCode(e: JsAny): Double = js("e.streamErrorCode")

/** Whether [e] is a `DOMException` named `NetworkError` (Chrome's code-less remote stream abort). */
private fun jsIsNetworkErrorDomException(e: JsAny): Boolean =
    js("typeof DOMException === 'function' && e instanceof DOMException && e.name === 'NetworkError'")

/**
 * A caught JS promise rejection that **preserves** the original JS reason [value]. kotlinx-coroutines'
 * wasmJs `Promise.await()` collapses a non-Kotlin rejection (e.g. a `WebTransportError`) into a generic
 * `Exception` carrying only a string message — which would drop the `streamErrorCode` we need for
 * cross-backend parity. So the stream awaits route through [awaitOrThrowRejection], which preserves the
 * reason here intact for [classifyStreamRejection] to inspect.
 */
private class WebTransportJsRejection(
    val value: JsAny?,
) : Exception()

/**
 * Await [this]. On fulfilment resume with the value; on rejection throw a [WebTransportJsRejection]
 * carrying the JS reason verbatim (unlike `await()`, which discards it — see [WebTransportJsRejection]).
 * Modeled on coroutines' own `Promise.await`, only differing in how the rejection is surfaced.
 */
private suspend fun <T : JsAny?> Promise<T>.awaitOrThrowRejection(): T =
    suspendCancellableCoroutine { cont ->
        then(
            { value ->
                cont.resumeWith(Result.success(value))
                null
            },
            { reason ->
                cont.resumeWith(Result.failure(WebTransportJsRejection(reason)))
                null
            },
        )
    }

/**
 * Classify a stream read/write rejection [e] — the inbound counterpart to [webTransportResetReason]. See
 * [BrowserStreamRejection] for the rules.
 */
private fun classifyStreamRejection(e: Throwable): BrowserStreamRejection {
    val reason = (e as? WebTransportJsRejection)?.value ?: return BrowserStreamRejection.NotPeerAbort
    return when {
        jsHasStreamErrorCode(reason) ->
            BrowserStreamRejection.PeerAborted(jsStreamErrorCode(reason).toLong().toUInt())
        jsIsNetworkErrorDomException(reason) -> BrowserStreamRejection.PeerAbortedWithoutCode
        jsIsSessionSource(reason) -> BrowserStreamRejection.SessionEnded
        else -> BrowserStreamRejection.NotPeerAbort
    }
}

/**
 * The browser WebTransport streams, bridging WHATWG `ReadableStream`/`WritableStream` onto the WebTransport stream halves
 * ([WebTransportSendStream], [WebTransportReceiveStream], [WebTransportStream]): the one set of types the native streams answer too.
 *
 * Liveness is the QUIC idle-timeout (inside the browser), so reads default to [Deadline.UntilClosed]; writes carry a
 * [Deadline.Within] application deadline. JavaScript has one thread, so the plain state below is never shared.
 */
private val DEFAULT_WRITE_POLICY = Deadline.Within(15.seconds)

/** One half of a stream: open, or over as [end] says, which every later call answers. */
private sealed interface HalfState {
    data object Open : HalfState

    class Over(
        val end: End,
    ) : HalfState
}

/** The read the page started and did not see the end of (its wait passed), which the next read waits for: a second `read()` would drop a chunk. */
private sealed interface PendingRead {
    data object None : PendingRead

    class Waiting(
        val chunk: Promise<ReadChunkJs>,
    ) : PendingRead
}

/** The reading half's state: [HalfState] and the unfinished read. */
private class ReadSide(
    private val reader: ReadableStreamDefaultReaderJs,
    private val sessionEnd: CompletableDeferred<End>,
) : ChunkReads {
    var state: HalfState = HalfState.Open
    private var pending: PendingRead = PendingRead.None

    override suspend fun next(deadline: Duration): Any {
        (state as? HalfState.Over)?.let { return it.end }
        val chunk =
            try {
                val promise =
                    when (val waiting = pending) {
                        is PendingRead.Waiting -> waiting.chunk
                        PendingRead.None -> reader.read().also { pending = PendingRead.Waiting(it) }
                    }
                withTimeout(deadline) { promise.awaitOrThrowRejection() }.also { pending = PendingRead.None }
            } catch (t: TimeoutCancellationException) {
                return DeadlinePassed(0)
            } catch (e: Throwable) {
                pending = PendingRead.None
                return classifyStreamRejection(e).toReadEnd(sessionEnd, deadline).also { state = HalfState.Over(it) }
            }
        if (chunk.done) return End.PeerFinished.also { state = HalfState.Over(it) }
        return chunk.value!!.uint8ArrayToReadBuffer()
    }
}

/** Writes [buffer] to [writer] within [deadline]: nothing left of it on success, the end the write found on failure. */
private suspend fun WriteSide.write(
    buffer: ReadBuffer,
    deadline: Duration,
): Outcome<Unit> {
    (state as? HalfState.Over)?.let { return Outcome.failed(it.end) }
    val n = buffer.remaining()
    if (n == 0) return Outcome.ok(Unit)
    val chunk = buffer.toJsUint8Array(n)
    try {
        withTimeout(deadline) { writer.write(chunk).awaitOrThrowRejection() }
    } catch (t: TimeoutCancellationException) {
        // The chunk may still go out: the direction is reset so the peer never reads a part as the whole.
        val cut = End.WeReset(RawCode(0L))
        state = HalfState.Over(cut)
        writer.abort(webTransportResetReason(0.0)).catch { null }
        return Outcome.failed(DeadlinePassed(0))
    } catch (e: Throwable) {
        return Outcome.failed(classifyStreamRejection(e).toReadEnd(sessionEnd, deadline).also { state = HalfState.Over(it) })
    }
    buffer.position(buffer.position() + n)
    return Outcome.ok(Unit)
}

private class WriteSide(
    val writer: WritableStreamDefaultWriterJs,
    val sessionEnd: CompletableDeferred<End>,
    /** Called when the direction is over, however it ends. */
    private val whenOver: () -> Unit,
) {
    var state: HalfState = HalfState.Open
        set(value) {
            field = value
            if (value is HalfState.Over) whenOver()
        }
}

/**
 * A WHATWG abort/cancel reason carrying the WebTransport application [code] as the stream error code.
 * W3C WebTransport maps a `WebTransportError.streamErrorCode` onto RESET_STREAM / STOP_SENDING in the
 * HTTP/3 error space. Returns `null` when the runtime lacks the `WebTransportError` constructor, so the
 * caller falls back to a plain abort (RESET_STREAM with code 0). Untested in-repo (no headless WT harness);
 * the fallback guarantees no regression versus a plain abort.
 */
private fun webTransportResetReason(code: Double): JsAny? =
    js("typeof WebTransportError === 'function' ? new WebTransportError('stream reset', { streamErrorCode: code }) : null")

/** Clamp a WebTransport application error code to its 32-bit wire range, as a JS number. */
private fun Long.toStreamErrorCode(): Double = (this and 0xFFFFFFFFL).toDouble()

/** Clamp a WebTransport application error code to its 32-bit wire range, as a JS number. */
private fun UInt.toStreamErrorCode(): Double = toLong().toDouble()

/** Outgoing unidirectional WebTransport stream (draft section 4.1): a [WebTransportSendStream]. */
internal class BrowserSendStream(
    writer: WritableStreamDefaultWriterJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
    memory: BufferFactory = BufferFactory.Default,
) : WebTransportSendStream {
    private val side = WriteSide(writer, sessionEnd) { kept.over() }

    override val writePolicy: Deadline get() = DEFAULT_WRITE_POLICY

    override val scopedSends: ScopedSends = ScopedSends({ memory }) { buffer, deadline -> side.write(buffer, deadline) }

    private val kept = BrowserSendMemory(scopedSends, sessionEnd)

    override suspend fun closeWrite(): Outcome<Unit> {
        // What a codec write still owes leaves before our direction ends, as every stream's closeWrite does.
        val owed = scopedSends.flushed(Deadline.UntilClosed)
        if (owed is Failure) return Outcome.failed(owed)
        when (val now = side.state) {
            is HalfState.Over -> return if (now.end === End.WeFinished) Outcome.ok(Unit) else Outcome.failed(now.end)
            HalfState.Open -> Unit
        }
        side.state = HalfState.Over(End.WeFinished)
        try {
            side.writer.close().awaitOrThrowRejection()
        } catch (e: Throwable) {
            return Outcome.failed(classifyStreamRejection(e).toReadEnd(side.sessionEnd, DEFAULT_WRITE_POLICY.toDuration()))
        }
        return Outcome.ok(Unit)
    }

    /** Abort the send side (`RESET_STREAM`) carrying [code] via [webTransportResetReason]. */
    override fun reset(code: WebTransportAppErrorCode) {
        if (side.state is HalfState.Over) return
        side.state = HalfState.Over(End.WeReset(code.end))
        side.writer.abort(webTransportResetReason(code.value.toStreamErrorCode())).catch { null }
    }
}

/** Incoming unidirectional WebTransport stream (draft section 4.1): a [WebTransportReceiveStream]. */
internal class BrowserReceiveStream(
    private val reader: ReadableStreamDefaultReaderJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) : WebTransportReceiveStream {
    private val side = ReadSide(reader, sessionEnd)

    override val readPolicy: Deadline get() = Deadline.UntilClosed

    override val scopedReads: ScopedReads = ChunkedReads(side)

    /** Cancel the receive side (`STOP_SENDING`) carrying [code]: our reads end `WeClosed(code)` from now on. */
    override fun stop(code: WebTransportAppErrorCode) {
        if (side.state is HalfState.Over) return
        side.state = HalfState.Over(End.WeClosed(code.end))
        reader.cancel(webTransportResetReason(code.value.toStreamErrorCode())).catch { null }
    }
}

/** Bidirectional WebTransport stream (draft section 4.2): a [WebTransportStream]. */
internal class BrowserBidiStream(
    stream: WebTransportBidirectionalStreamJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) : WebTransportStream {
    override val send = BrowserSendStream(stream.writable.getWriter(), sessionEnd)
    override val receive = BrowserReceiveStream(stream.readable.getReader(), sessionEnd)
}
