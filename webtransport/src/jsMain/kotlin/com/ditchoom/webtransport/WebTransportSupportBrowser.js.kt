package com.ditchoom.webtransport

import com.ditchoom.buffer.asUint8Array
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.awaitCancellation
import kotlin.js.Promise

/** The browser WebTransport session, over the platform's own `WebTransport` object: see [BrowserWebTransportSession]. */
internal actual suspend fun openBrowserSession(
    url: String,
    options: WebTransportOptions,
    pooling: BrowserPooling,
    config: TransportConfig,
): Outcome<BrowserWebTransportSession, Failure> {
    val init: dynamic = js("({})")
    init.allowPooling = pooling == BrowserPooling.Shared
    if (options.protocols.isNotEmpty()) init.protocols = options.protocols.toTypedArray()
    if (options.serverCertificateHashes.isNotEmpty()) {
        // W3C WebTransport: { serverCertificateHashes: [{ algorithm, value: BufferSource }] }. The
        // browser treats these as the sole trust check (no chain validation). The value is the one
        // sanctioned Uint8Array boundary view; asUint8Array does not advance the source buffer.
        init.serverCertificateHashes =
            options.serverCertificateHashes
                .map { hash ->
                    val entry: dynamic = js("({})")
                    entry.algorithm = "sha-256"
                    entry.value = hash.value.asUint8Array()
                    entry
                }.toTypedArray()
    }
    return try {
        // The constructor throws too: for options it does not take, and in a browser that has none.
        val wt = WebTransport(url, init)
        try {
            wt.ready.await()
        } catch (left: CancellationException) {
            // Nobody waits for it any more: the browser ends the connect.
            wt.close()
            throw left
        }
        Outcome.ok(BrowserWebTransportSession(wt, url, config))
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        val said = PlatformDetail.Text("connect to $url failed: ${t.message}")
        Outcome.failed(WebTransportRejected(WebTransportFailure.PlatformFailed(said)))
    }
}

internal fun BrowserWebTransportSession(
    wt: WebTransport,
    url: String,
    config: TransportConfig = TransportConfig.Default,
) = BrowserWebTransportSession(JsPage(wt), BrowserDatagrams(wt, urlPort(url)), config)

/** The page's own `WebTransport` object. */
private class JsPage(
    private val wt: WebTransport,
) : BrowserPage {
    override val bidi = incoming({ wt.incomingBidirectionalStreams }) { it.unsafeCast<WebTransportBidirectionalStreamJs>().asBidi() }

    override val uni = incoming({ wt.incomingUnidirectionalStreams }) { JsReader(it.unsafeCast<ReadableStreamJs>().getReader()) }

    override val protocol: WebTransportProtocol
        get() {
            val chosen = wt.asDynamic().protocol as? String
            return if (chosen.isNullOrEmpty()) WebTransportProtocol.None else WebTransportProtocol.Chosen(chosen)
        }

    override suspend fun closed(): BrowserClosed {
        val closed = wt.closed.await()
        return BrowserClosed(closed.closeCode.toUInt(), closed.reason)
    }

    override suspend fun draining() {
        val draining = wt.asDynamic().draining ?: awaitCancellation()
        draining.unsafeCast<Promise<Unit>>().await()
    }

    override suspend fun openBidi(): BrowserBidi = wt.createBidirectionalStream().await().asBidi()

    override suspend fun openUni(): BrowserWriter = JsWriter(wt.createUnidirectionalStream().await().getWriter())

    override fun close(
        code: UInt,
        reason: String,
    ) {
        val info: dynamic = js("({})")
        // WebIDL coerces closeCode to `unsigned long` via ToUint32, so the signed Int bit pattern of a
        // 32-bit-unsigned code (negative for the top bit) round-trips to the correct unsigned value.
        info.closeCode = code.toInt()
        info.reason = reason
        wt.close(info)
    }

    /** The streams [from] brings, each as [made] makes it. Its reader is made by the first accept, as it locks the stream for good. */
    private fun <S> incoming(
        from: () -> ReadableStreamJs,
        made: (dynamic) -> S,
    ) = object : BrowserIncoming<S> {
        private val reader by lazy { from().getReader() }
        private val pending = PendingRead { reader.read() }

        override suspend fun next(): BrowserArrival<S> {
            val chunk = pending.taken { it.await() }
            return if (chunk.done) BrowserArrival.NoMore else BrowserArrival.Stream(made(chunk.value))
        }
    }
}
