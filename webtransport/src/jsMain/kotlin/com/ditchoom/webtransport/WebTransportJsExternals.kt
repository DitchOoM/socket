package com.ditchoom.webtransport

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.wrap
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise

// --- External declarations for the browser WebTransport + WHATWG Streams API ---
//
// Only the members this bridge uses are declared. WebTransport is a browser global (no module).
// The streams are described structurally (external interface) — WebTransport hands them to us, we
// never construct them, so their JS runtime names don't matter.

/** The browser `WebTransport` object (https://www.w3.org/TR/webtransport/). A browser global. */
external class WebTransport(
    url: String,
    options: dynamic = definedExternally,
) {
    /** Resolves once the session is established (the CONNECT handshake completed). */
    val ready: Promise<Unit>

    /** Resolves with the close info when the session ends cleanly; rejects on error. */
    val closed: Promise<WebTransportCloseInfoJs>

    val datagrams: WebTransportDatagramDuplexStream

    /** A `ReadableStream` whose chunks are peer-initiated [WebTransportBidirectionalStreamJs]s. */
    val incomingBidirectionalStreams: ReadableStreamJs

    /** A `ReadableStream` whose chunks are peer-initiated receive-only [ReadableStreamJs]s. */
    val incomingUnidirectionalStreams: ReadableStreamJs

    fun createBidirectionalStream(): Promise<WebTransportBidirectionalStreamJs>

    fun createUnidirectionalStream(): Promise<WritableStreamJs>

    fun close(info: dynamic = definedExternally)
}

external interface WebTransportCloseInfoJs {
    val closeCode: Int
    val reason: String
}

external interface WebTransportBidirectionalStreamJs {
    val readable: ReadableStreamJs
    val writable: WritableStreamJs
}

external interface WebTransportDatagramDuplexStream {
    val readable: ReadableStreamJs
    val writable: WritableStreamJs

    /** The most bytes one datagram carries now. */
    val maxDatagramSize: Number
}

external interface ReadableStreamJs {
    fun getReader(): ReadableStreamDefaultReaderJs
}

external interface ReadableStreamDefaultReaderJs {
    /** Resolves to `{ value, done }`. For data streams `value` is a `Uint8Array`; for incoming-stream streams it's a stream object. */
    fun read(): Promise<ReadChunkJs>

    fun cancel(reason: dynamic = definedExternally): Promise<Unit>
}

external interface ReadChunkJs {
    val value: dynamic
    val done: Boolean
}

external interface WritableStreamJs {
    fun getWriter(): WritableStreamDefaultWriterJs
}

external interface WritableStreamDefaultWriterJs {
    fun write(chunk: dynamic): Promise<Unit>

    /** The room the stream has left before it pushes back: at most zero when full, null once the stream errored or closed. */
    val desiredSize: dynamic

    fun close(): Promise<Unit>

    fun abort(reason: dynamic = definedExternally): Promise<Unit>
}

// --- Buffer <-> Uint8Array boundary (the sanctioned JS-edge copy, §9 / CLAUDE.md) ---

/** Wrap a `Uint8Array` chunk from a `ReadableStream` as a read-ready [ReadBuffer] (no copy). */
internal fun Uint8Array.asReadBuffer(): ReadBuffer {
    val i8 = Int8Array(buffer, byteOffset, length)
    val buf = PlatformBuffer.wrap(i8)
    buf.position(length)
    buf.resetForRead()
    return buf
}
