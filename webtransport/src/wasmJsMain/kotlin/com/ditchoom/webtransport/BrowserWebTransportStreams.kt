@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.End
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise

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
        val _ =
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

/** [awaitOrThrowRejection], whose rejection is a [BrowserRejected]. */
private suspend fun <T : JsAny?> Promise<T>.awaitClassified(): T =
    try {
        awaitOrThrowRejection()
    } catch (rejected: WebTransportJsRejection) {
        throw BrowserRejected(classifyStreamRejection(rejected))
    }

/**
 * A WHATWG abort/cancel reason carrying the WebTransport application [code] as the stream error code, which W3C WebTransport puts on
 * RESET_STREAM / STOP_SENDING. The W3C's constructor is `(message, options)`; a Chrome that has only the older one, a single dictionary, throws a
 * `TypeError` for it. That dictionary's code is one byte, clamped, so such a Chrome sends 255 for every code above it. `null` when the
 * runtime has no `WebTransportError`: the caller falls back to a plain abort (code 0).
 */
private fun webTransportResetReason(code: Double): JsAny? =
    js(
        "(function () { if (typeof WebTransportError !== 'function') return null; " +
            "try { return new WebTransportError('stream reset', { streamErrorCode: code }); } catch (olderConstructor) { " +
            "return new WebTransportError({ message: 'stream reset', streamErrorCode: code }); } })()",
    )

/** A `WritableStream`'s writer. */
internal class WasmWriter(
    private val writer: WritableStreamDefaultWriterJs,
) : BrowserWriter {
    override suspend fun write(bytes: ReadBuffer) {
        writer.write(bytes.toJsUint8Array(bytes.remaining())).awaitClassified()
    }

    override suspend fun close() {
        writer.close().awaitClassified()
    }

    override fun abort(code: UInt) {
        val _ = writer.abort(webTransportResetReason(code.toDouble())).catch { null }
    }
}

/** A `ReadableStream`'s reader. */
internal class WasmReader(
    private val reader: ReadableStreamDefaultReaderJs,
) : BrowserReader {
    private val pending = PendingRead { reader.read() }

    override suspend fun read(): BrowserChunk {
        val chunk = pending.taken { it.awaitClassified() }
        return if (chunk.done) BrowserChunk.Done else BrowserChunk.Bytes(chunk.value!!.uint8ArrayToReadBuffer())
    }

    override fun cancel(code: UInt) {
        val _ = reader.cancel(webTransportResetReason(code.toDouble())).catch { null }
    }
}

/** A bidirectional stream the page made or was given. */
internal fun WebTransportBidirectionalStreamJs.asBidi() = BrowserBidi(WasmWriter(writable.getWriter()), WasmReader(readable.getReader()))

internal fun BrowserSendStream(
    writer: WritableStreamDefaultWriterJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
    memory: BufferFactory = BufferFactory.Default,
) = BrowserSendStream(WasmWriter(writer), sessionEnd, memory)

internal fun BrowserReceiveStream(
    reader: ReadableStreamDefaultReaderJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) = BrowserReceiveStream(WasmReader(reader), sessionEnd)

internal fun BrowserBidiStream(
    stream: WebTransportBidirectionalStreamJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) = BrowserBidiStream(stream.asBidi(), sessionEnd)
