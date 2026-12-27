@file:OptIn(ExperimentalWasmJsInterop::class, UnsafeWasmMemoryApi::class)

package com.ditchoom.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.NativeMemoryAccess
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.Promise
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.WebAssembly
import kotlin.wasm.unsafe.wasmMemory

// --- External declarations for the browser WebTransport + WHATWG Streams API (wasmJs) ---
//
// Mirrors the js externals (WebTransportJsExternals.kt) but in the Kotlin/Wasm interop model: every JS
// value is an opaque `JsAny` (no `dynamic`), browser objects are `external interface : JsAny`, and the
// few object literals we *construct* (the connect/close option bags) are built by `@JsFun` factories.
// `WebTransport` is reached through a `@JsFun` `new` factory rather than an `external class` so there is
// no constructor-interop ambiguity — the instance is just a `WebTransportJs` handle.

/** `new WebTransport(url, options)` — the browser global (https://www.w3.org/TR/webtransport/). */
@JsFun("(url, options) => new WebTransport(url, options)")
internal external fun createWebTransport(
    url: String,
    options: JsAny,
): WebTransportJs

/**
 * Build the `WebTransport` constructor's init bag: `{ allowPooling }`, plus `serverCertificateHashes`
 * when [serverCertificateHashes] is a non-empty array (W3C WebTransport), and `protocols` when [protocols] is. An empty array is
 * omitted so the browser keeps ordinary trust evaluation rather than treating it as "pin to nothing".
 */
@JsFun(
    "(allowPooling, serverCertificateHashes, protocols) => { " +
        "const o = { allowPooling }; " +
        "if (serverCertificateHashes && serverCertificateHashes.length) o.serverCertificateHashes = serverCertificateHashes; " +
        "if (protocols.length) o.protocols = protocols; " +
        "return o; }",
)
internal external fun makeWtInit(
    allowPooling: Boolean,
    serverCertificateHashes: JsAny,
    protocols: JsAny,
): JsAny

/** Append [text] to [array]. */
@JsFun("(array, text) => { array.push(text); }")
internal external fun jsPushString(
    array: JsAny,
    text: String,
)

/** A fresh empty JS array, to accumulate `serverCertificateHashes` entries into. */
@JsFun("() => []")
internal external fun jsNewArray(): JsAny

/** Append a `{ algorithm, value }` `serverCertificateHashes` entry to [array]. */
@JsFun("(array, algorithm, value) => { array.push({ algorithm, value }); }")
internal external fun jsPushCertHash(
    array: JsAny,
    algorithm: String,
    value: JsAny,
)

/** Build the `WebTransport.close()` info bag: `{ closeCode, reason }` (draft §6). */
@JsFun("(closeCode, reason) => ({ closeCode, reason })")
internal external fun makeCloseInfo(
    closeCode: Int,
    reason: String,
): JsAny

/** A live browser `WebTransport` session object. */
internal external interface WebTransportJs : JsAny {
    /** Resolves once the session is established (the CONNECT handshake completed). */
    val ready: Promise<JsAny?>

    /** Resolves with the close info when the session ends cleanly; rejects on error. */
    val closed: Promise<WebTransportCloseInfoJs>

    /** Resolves when the server asks for a drain; absent in a browser that does not say. */
    val draining: Promise<JsAny?>?

    /** The subprotocol the server chose, empty for none; absent in a browser that does not negotiate one. */
    val protocol: String?

    val datagrams: WebTransportDatagramDuplexStream

    /** A `ReadableStream` whose chunks are peer-initiated [WebTransportBidirectionalStreamJs]s. */
    val incomingBidirectionalStreams: ReadableStreamJs

    /** A `ReadableStream` whose chunks are peer-initiated receive-only [ReadableStreamJs]s. */
    val incomingUnidirectionalStreams: ReadableStreamJs

    fun createBidirectionalStream(): Promise<WebTransportBidirectionalStreamJs>

    fun createUnidirectionalStream(): Promise<WritableStreamJs>

    fun close(info: JsAny)
}

internal external interface WebTransportCloseInfoJs : JsAny {
    val closeCode: Int
    val reason: String
}

internal external interface WebTransportBidirectionalStreamJs : JsAny {
    val readable: ReadableStreamJs
    val writable: WritableStreamJs
}

internal external interface WebTransportDatagramDuplexStream : JsAny {
    val readable: ReadableStreamJs
    val writable: WritableStreamJs

    /** The most bytes one datagram carries now. */
    val maxDatagramSize: Int
}

internal external interface ReadableStreamJs : JsAny {
    fun getReader(): ReadableStreamDefaultReaderJs
}

internal external interface ReadableStreamDefaultReaderJs : JsAny {
    /** Resolves to `{ value, done }`. For data streams `value` is a `Uint8Array`; for incoming-stream streams it's a stream object. */
    fun read(): Promise<ReadChunkJs>

    fun cancel(reason: JsAny?): Promise<JsAny?>
}

internal external interface ReadChunkJs : JsAny {
    val value: JsAny?
    val done: Boolean
}

internal external interface WritableStreamJs : JsAny {
    fun getWriter(): WritableStreamDefaultWriterJs
}

internal external interface WritableStreamDefaultWriterJs : JsAny {
    fun write(chunk: JsAny?): Promise<JsAny?>

    fun close(): Promise<JsAny?>

    fun abort(reason: JsAny?): Promise<JsAny?>
}

// --- Buffer <-> Uint8Array boundary (the sanctioned JS-edge copy, §9 / CLAUDE.md) ---
//
// Unlike js (where a buffer IS a JS Int8Array and the conversion is a view), wasm buffers live in
// linear memory — a separate ArrayBuffer from the JS heap — so each crossing is a single physical copy.
// The copy (not a view) is mandatory because every WebTransport handoff is async: a zero-copy
// `Uint8Array` view onto linear memory would be invalidated by `memory.grow()` across the `await`, and
// the Streams API may retain the chunk past the synchronous call (precedent: buffer-compression's
// JsInteropActual `toJsByteArray`/`toPlatformBuffer`). The memory is passed in as [wasmMemory], never read off
// the `wasmExports` global: Kotlin 2.4.20 made that global a deprecated Proxy and Kotlin 2.5 no longer defines it.

@JsFun(
    """
(memory, offset, length) => {
    const bytes = memory.buffer;
    const src = new Uint8Array(bytes, offset, length);
    const copy = new Uint8Array(length);
    copy.set(src);
    return copy;
}
""",
)
private external fun jsCopyFromWasmMemory(
    memory: WebAssembly.Memory,
    offset: Int,
    length: Int,
): JsAny

@JsFun(
    """
(memory, jsArray, dstOffset) => {
    const dst = new Uint8Array(memory.buffer, dstOffset, jsArray.length);
    dst.set(jsArray);
}
""",
)
private external fun jsCopyToWasmMemory(
    memory: WebAssembly.Memory,
    jsArray: JsAny,
    dstOffset: Int,
)

@JsFun("(arr) => arr.length")
private external fun jsArrayLength(arr: JsAny): Int

@JsFun("() => new Uint8Array(0)")
private external fun jsEmptyUint8Array(): JsAny

/**
 * Copy [this]'s next [length] bytes (from its current position) into a fresh JS `Uint8Array` for handing
 * to a `WritableStream`. Does **not** advance the buffer's position — the caller advances once the write
 * is accepted (mirrors the js [asUint8Array] contract).
 */
internal fun ReadBuffer.toJsUint8Array(length: Int): JsAny {
    if (length == 0) return jsEmptyUint8Array()
    val native = this as? NativeMemoryAccess
    if (native != null) {
        val offset = native.nativeAddress.toInt() + position()
        return jsCopyFromWasmMemory(wasmMemory, offset, length)
    }
    // Non-native buffer (e.g. a managed ByteArrayBuffer): stage it into linear memory with one bulk write, copy
    // out, then rewind so position() is unchanged for the caller to advance after the write is accepted.
    @Suppress("NoByteArrayInProd") // the staging bridge from a managed buffer into linear memory
    val bytes = readByteArray(length)
    position(position() - length)
    val staged = BufferFactory.deterministic().allocate(length.bytes)
    try {
        staged.writeBytes(bytes, 0, length)
        return jsCopyFromWasmMemory(wasmMemory, (staged as NativeMemoryAccess).nativeAddress.toInt(), length)
    } finally {
        staged.freeNativeMemory()
    }
}

/** Copy a `Uint8Array` chunk from a `ReadableStream` into a fresh read-ready native [ReadBuffer]. */
internal fun JsAny.uint8ArrayToReadBuffer(): ReadBuffer {
    val length = jsArrayLength(this)
    val buf = BufferFactory.deterministic().allocate(length.bytes)
    if (length > 0) {
        jsCopyToWasmMemory(wasmMemory, this, (buf as NativeMemoryAccess).nativeAddress.toInt())
        buf.position(length)
    }
    buf.resetForRead()
    return buf
}
