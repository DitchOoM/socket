package com.ditchoom.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.asUint8Array
import com.ditchoom.io.Arrival
import com.ditchoom.io.Deadline
import com.ditchoom.io.Lent
import com.ditchoom.io.StreamOpen
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.RawCode
import com.ditchoom.transport.PlatformDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.khronos.webgl.Uint8Array

/**
 * The browser WebTransport session (js): the platform's own `WebTransport` object, which does HTTP/3 itself, so this source set pulls
 * neither http3 nor quic. Within-session multiplexing (many streams and datagrams over one session) is fully present, through the
 * neutral [WebTransportSession]; the browser pools connections transparently ([WebTransportOptions.allowPooling]) and exposes none to hold.
 */
internal actual suspend fun openBrowserSession(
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
        throw WebTransportException(WebTransportFailure.PlatformFailed(PlatformDetail.Text("connect to $url failed: ${t.message}")), t)
    }
    return BrowserWebTransportSession(wt)
}

/**
 * A [WebTransportSession] backed by the browser `WebTransport` object. Streams/datagrams bridge the
 * WHATWG streams onto the WebTransport stream types (see [BrowserBidiStream]/[BrowserSendStream]/[BrowserReceiveStream]);
 * the unavoidable `Uint8Array` ↔ native-buffer copy is localized at the JS boundary (§9).
 */
@OptIn(com.ditchoom.io.ExperimentalIoApi::class)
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

    override suspend fun open(wait: Deadline): StreamOpen<WebTransportStream> =
        opened(wait) { BrowserBidiStream(wt.createBidirectionalStream().await(), ended) }

    override suspend fun openUni(wait: Deadline): StreamOpen<WebTransportSendStream> =
        opened(wait) { BrowserSendStream(wt.createUnidirectionalStream().await().getWriter(), ended) }

    // The browser creates a stream once the peer's stream limit has room; a session that ended answers the open with its end.
    private suspend fun <S> opened(
        wait: Deadline,
        create: suspend () -> S,
    ): StreamOpen<S> =
        try {
            StreamOpen.Opened(withTimeout(wait.toDuration()) { create() })
        } catch (_: TimeoutCancellationException) {
            StreamOpen.NotOpened.DeadlinePassed
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            try {
                StreamOpen.NotOpened.ConnectionEnded(withTimeout(wait.toDuration()) { ended.await() })
            } catch (_: TimeoutCancellationException) {
                StreamOpen.NotOpened.DeadlinePassed
            }
        }

    // One reader per kind of peer-opened stream (getReader locks the stream): a session has one accept loop of each kind.
    private val incomingBidi by lazy { wt.incomingBidirectionalStreams.getReader() }
    private val incomingUni by lazy { wt.incomingUnidirectionalStreams.getReader() }

    override suspend fun acceptEach(each: suspend (Arrival<WebTransportStream>) -> Unit): End =
        accepting(incomingBidi, each) { BrowserBidiStream(it.unsafeCast<WebTransportBidirectionalStreamJs>(), ended) }

    override suspend fun acceptUniEach(each: suspend (Arrival<WebTransportReceiveStream>) -> Unit): End =
        accepting(incomingUni, each) { BrowserReceiveStream(it.unsafeCast<ReadableStreamJs>().getReader(), ended) }

    /**
     * Hands every stream the peer opens to [each], each in a child coroutine, in the order they arrive; the stream ends when its
     * block returns. Answers the session's end once the browser has no more streams and every block returned.
     */
    private suspend fun <S : Any> accepting(
        reader: ReadableStreamDefaultReaderJs,
        each: suspend (Arrival<S>) -> Unit,
        make: (dynamic) -> S,
    ): End {
        coroutineScope {
            try {
                while (true) {
                    val chunk = reader.read().await()
                    if (chunk.done) break
                    val stream = make(chunk.value)
                    launch {
                        try {
                            each(Arrival.Confirmed(stream))
                        } finally {
                            release(stream)
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // The session ended under the reader: the end below says how.
            }
        }
        return ended.await()
    }

    // The stream's block returned: a sending direction still open is finished, a receiving one not read to its end is stopped.
    private suspend fun release(stream: Any) {
        when (stream) {
            is BrowserBidiStream -> {
                stream.send.closeWrite().fold({ }, { })
                stream.receive.stop(WebTransportAppErrorCode(0u))
            }
            is BrowserReceiveStream -> stream.stop(WebTransportAppErrorCode(0u))
        }
    }

    override suspend fun sendDatagram(payload: ReadBuffer) {
        val n = payload.remaining()
        val chunk = payload.asUint8Array(payload.position(), n)
        datagramWriter.write(chunk).await()
        payload.position(payload.position() + n)
    }

    // One reader for the session's inbound datagrams (getReader locks the stream, so reuse it).
    private val datagramReader by lazy { wt.datagrams.readable.getReader() }

    override suspend fun <R> receiveDatagram(block: Lent.() -> R): Outcome<R> {
        val chunk =
            try {
                datagramReader.read().await()
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                return Outcome.failed(End.Lost(LossKind.Other))
            }
        if (chunk.done) return Outcome.failed(End.PeerFinished)
        return Outcome.ok(
            chunk.value
                .unsafeCast<Uint8Array>()
                .asReadBuffer()
                .lentTo(block),
        )
    }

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
