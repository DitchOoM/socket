@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.outcome.End
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.await
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise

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

/** Waits for [this]; a rejection is a [BrowserRejected]. */
private suspend fun <T> Promise<T>.awaitClassified(): T =
    try {
        await()
    } catch (left: CancellationException) {
        throw left
    } catch (rejected: Throwable) {
        throw BrowserRejected(classifyStreamRejection(rejected))
    }

/**
 * A WHATWG abort/cancel reason carrying the WebTransport application [code] as the stream error code.
 * W3C WebTransport maps a `WebTransportError.streamErrorCode` onto RESET_STREAM / STOP_SENDING in the
 * HTTP/3 error space, so aborting the writable (or cancelling the readable) with this reason carries the
 * code to the peer. Returns `undefined` when the runtime lacks the `WebTransportError` constructor, so the
 * caller falls back to a plain abort (RESET_STREAM with code 0).
 */
private fun webTransportResetReason(code: Double): dynamic =
    js("typeof WebTransportError === 'function' ? new WebTransportError('stream reset', { streamErrorCode: code }) : undefined")

/** A `WritableStream`'s writer. */
internal class JsWriter(
    private val writer: WritableStreamDefaultWriterJs,
) : BrowserWriter {
    override suspend fun write(bytes: ReadBuffer) {
        writer.write(bytes.asUint8Array(bytes.position(), bytes.remaining())).awaitClassified()
    }

    override suspend fun close() {
        writer.close().awaitClassified()
    }

    override fun abort(code: UInt) {
        val _ = writer.abort(webTransportResetReason(code.toDouble())).catch { }
    }
}

/** A `ReadableStream`'s reader. */
internal class JsReader(
    private val reader: ReadableStreamDefaultReaderJs,
) : BrowserReader {
    private val pending = PendingRead { reader.read() }

    override suspend fun read(): BrowserChunk {
        val chunk = pending.taken { it.awaitClassified() }
        return if (chunk.done) BrowserChunk.Done else BrowserChunk.Bytes(chunk.value.unsafeCast<Uint8Array>().asReadBuffer())
    }

    override fun cancel(code: UInt) {
        val _ = reader.cancel(webTransportResetReason(code.toDouble())).catch { }
    }
}

/** A bidirectional stream the page made or was given. */
internal fun WebTransportBidirectionalStreamJs.asBidi() = BrowserBidi(JsWriter(writable.getWriter()), JsReader(readable.getReader()))

internal fun BrowserSendStream(
    writer: WritableStreamDefaultWriterJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
    memory: BufferFactory = BufferFactory.Default,
) = BrowserSendStream(JsWriter(writer), sessionEnd, memory)

internal fun BrowserReceiveStream(
    reader: ReadableStreamDefaultReaderJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) = BrowserReceiveStream(JsReader(reader), sessionEnd)

internal fun BrowserBidiStream(
    stream: WebTransportBidirectionalStreamJs,
    sessionEnd: CompletableDeferred<End> = CompletableDeferred(),
) = BrowserBidiStream(stream.asBidi(), sessionEnd)
