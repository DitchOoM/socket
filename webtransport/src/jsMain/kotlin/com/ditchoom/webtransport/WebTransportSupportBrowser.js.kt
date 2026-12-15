package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.io.ByteSink
import com.ditchoom.io.ByteSource
import com.ditchoom.io.ByteStream
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.khronos.webgl.Uint8Array

/**
 * The browser WebTransport provider (js). Wraps the platform's own `WebTransport` object; this source
 * set depends on **neither** http3 nor quic — the browser does HTTP/3 internally, so raw
 * QUIC is not on the classpath ("honesty by construction", §5).
 *
 * Within-session multiplexing (many streams + datagrams over one session) is fully present, via the
 * neutral [WebTransportSession]. A plain [WebTransportSupport], **not** [WebTransportSupport.Multiplexed]:
 * the browser pools connections transparently via [WebTransportOptions.allowPooling] but exposes no
 * connection handle to hold — so the explicit held-connection power is a type a browser build cannot
 * reach (the type-gate, not a throwing stub).
 */
internal class BrowserWebTransportSupport : WebTransportSupport {
    override suspend fun connect(
        url: String,
        options: WebTransportOptions,
    ): WebTransportSession {
        val init: dynamic = js("({})")
        init.allowPooling = options.allowPooling
        if (options.serverCertificateHashes.isNotEmpty()) {
            // W3C WebTransport: { serverCertificateHashes: [{ algorithm, value: BufferSource }] }. The
            // browser treats these as the sole trust check (no chain validation). The value is the one
            // sanctioned Uint8Array boundary view; asUint8Array does not advance the source buffer.
            init.serverCertificateHashes =
                options.serverCertificateHashes
                    .map { hash ->
                        val entry: dynamic = js("({})")
                        entry.algorithm = hash.algorithm
                        entry.value = hash.value.asUint8Array()
                        entry
                    }.toTypedArray()
        }
        val wt = WebTransport(url, init)
        try {
            wt.ready.await()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            throw WebTransportException("WebTransport connect to $url failed: ${t.message}", t)
        }
        return BrowserWebTransportSession(wt)
    }
}

/** js: WebTransport is present but single-session (no Multiplexed type to reach). */
actual fun webTransportSupport(): WebTransportSupport = BrowserWebTransportSupport()

/**
 * A [WebTransportSession] backed by the browser `WebTransport` object. Streams/datagrams bridge the
 * WHATWG streams onto the byte trichotomy (see [BrowserBidiStream]/[BrowserSendStream]/[BrowserReceiveStream]);
 * the unavoidable `Uint8Array` ↔ native-buffer copy is localized at the JS boundary (§9).
 */
internal class BrowserWebTransportSession(
    private val wt: WebTransport,
) : WebTransportSession {
    // js is single-threaded (one event loop), so plain vars are safe here.
    private val scope = CoroutineScope(SupervisorJob())
    private val closedSignal = CompletableDeferred<WebTransportCloseInfo>()
    private var _closeInfo: WebTransportCloseInfo? = null
    private val ended = CompletableDeferred<End>()

    // One writer for the session's outbound datagrams (getWriter locks the stream, so reuse it).
    private val datagramWriter by lazy { wt.datagrams.writable.getWriter() }

    init {
        // Watch the peer/transport close so isClosed/closeInfo reflect it even without an awaitClosed caller.
        scope.launch {
            try {
                val closed = wt.closed.await()
                finish(
                    WebTransportCloseInfo(closed.closeCode.toUInt(), closed.reason),
                    End.PeerClosed(RawCode(closed.closeCode.toUInt().toLong()), PeerReason.of(closed.reason)),
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                finish(WebTransportCloseInfo(0u, t.message ?: "session error"), End.Lost(LossKind.Other))
            }
        }
    }

    override val isClosed: Boolean get() = _closeInfo != null
    override val closeInfo: WebTransportCloseInfo? get() = _closeInfo

    override suspend fun awaitClosed(): WebTransportCloseInfo = closedSignal.await()

    override suspend fun awaitEnd(): End = ended.await()

    override suspend fun openBidiStream(): ByteStream = BrowserBidiStream(wt.createBidirectionalStream().await(), ended)

    override suspend fun openUniStream(): ByteSink = BrowserSendStream(wt.createUnidirectionalStream().await().getWriter())

    override val incomingBidiStreams: Flow<ByteStream>
        get() =
            readableStreamFlow(wt.incomingBidirectionalStreams) {
                BrowserBidiStream(it.unsafeCast<WebTransportBidirectionalStreamJs>(), ended)
            }

    override val incomingUniStreams: Flow<ByteSource>
        get() =
            readableStreamFlow(wt.incomingUnidirectionalStreams) {
                BrowserReceiveStream(it.unsafeCast<ReadableStreamJs>().getReader(), ended)
            }

    override suspend fun sendDatagram(payload: ReadBuffer) {
        val n = payload.remaining()
        val chunk = payload.asUint8Array(payload.position(), n)
        datagramWriter.write(chunk).await()
        payload.position(payload.position() + n)
    }

    override val datagrams: Flow<ReadBuffer>
        get() = readableStreamFlow(wt.datagrams.readable) { it.unsafeCast<Uint8Array>().asReadBuffer() }

    override suspend fun close(
        code: UInt,
        reason: String,
    ) {
        if (isClosed) return
        val info: dynamic = js("({})")
        // WebIDL coerces closeCode to `unsigned long` via ToUint32, so the signed Int bit pattern of a
        // 32-bit-unsigned code (negative for the top bit) round-trips to the correct unsigned value.
        info.closeCode = code.toInt()
        info.reason = reason
        try {
            wt.close(info)
        } catch (_: Throwable) {
            // Already gone — fall through to local teardown.
        }
        finish(WebTransportCloseInfo(code, reason), End.WeClosed(RawCode(code.toLong())))
    }

    private fun finish(
        info: WebTransportCloseInfo,
        end: End,
    ) {
        if (_closeInfo != null) return
        _closeInfo = info
        ended.complete(end)
        closedSignal.complete(info)
        scope.cancel()
    }
}

/**
 * Drive a WHATWG `ReadableStream` as a cold [Flow]: acquire a reader on collection, loop `read()` until
 * `done`, and map each chunk. On early collector cancellation the reader is cancelled (fire-and-forget,
 * since we may already be in a cancelled context).
 */
private fun <T> readableStreamFlow(
    stream: ReadableStreamJs,
    map: (dynamic) -> T,
): Flow<T> =
    flow {
        val reader = stream.getReader()
        try {
            while (true) {
                val chunk = reader.read().await()
                if (chunk.done) break
                emit(map(chunk.value))
            }
        } finally {
            runCatching { reader.cancel() } // fire-and-forget; do not await in a (possibly) cancelled finally
        }
    }
