@file:OptIn(ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.awaitCancellation
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

/** The browser WebTransport session, over the platform's own `WebTransport` object: see [BrowserWebTransportSession]. */
internal actual suspend fun openBrowserSession(
    url: String,
    options: WebTransportOptions,
    pooling: BrowserPooling,
    config: TransportConfig,
): Outcome<BrowserWebTransportSession, Failure> {
    // W3C WebTransport serverCertificateHashes: [{ algorithm, value: BufferSource }]. The browser
    // treats these as the sole trust check (no chain validation). Each value is copied to a fresh
    // Uint8Array at the wasm/JS boundary; toJsUint8Array does not advance the source buffer.
    val certHashes = jsNewArray()
    for (hash in options.serverCertificateHashes) {
        jsPushCertHash(certHashes, "sha-256", hash.value.toJsUint8Array(hash.value.remaining()))
    }
    val protocols = jsNewArray()
    for (name in options.protocols) jsPushString(protocols, name)
    return try {
        // The constructor throws too: for options it does not take, and in a browser that has none.
        val wt = createWebTransport(url, makeWtInit(pooling == BrowserPooling.Shared, certHashes, protocols))
        try {
            wt.ready.await<JsAny?>()
        } catch (left: CancellationException) {
            // Nobody waits for it any more: the browser ends the connect.
            wt.close(makeCloseInfo(0, ""))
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
    wt: WebTransportJs,
    url: String,
    config: TransportConfig = TransportConfig.Default,
) = BrowserWebTransportSession(WasmPage(wt), BrowserDatagrams(wt, urlPort(url)), config)

/** The page's own `WebTransport` object. */
private class WasmPage(
    private val wt: WebTransportJs,
) : BrowserPage {
    override val bidi = incoming({ wt.incomingBidirectionalStreams }) { it.unsafeCast<WebTransportBidirectionalStreamJs>().asBidi() }

    override val uni = incoming({ wt.incomingUnidirectionalStreams }) { WasmReader(it.unsafeCast<ReadableStreamJs>().getReader()) }

    override val protocol: WebTransportProtocol
        get() {
            val chosen = wt.protocol
            return if (chosen.isNullOrEmpty()) WebTransportProtocol.None else WebTransportProtocol.Chosen(chosen)
        }

    override suspend fun closed(): BrowserClosed {
        val closed = wt.closed.await<WebTransportCloseInfoJs>()
        return BrowserClosed(closed.closeCode.toUInt(), closed.reason)
    }

    override suspend fun draining() {
        val draining = wt.draining ?: awaitCancellation()
        draining.await<JsAny?>()
    }

    override suspend fun openBidi(): BrowserBidi = wt.createBidirectionalStream().await<WebTransportBidirectionalStreamJs>().asBidi()

    override suspend fun openUni(): BrowserWriter = WasmWriter(wt.createUnidirectionalStream().await<WritableStreamJs>().getWriter())

    override fun close(
        code: UInt,
        reason: String,
    ) {
        // WebIDL coerces closeCode to `unsigned long` (ToUint32), so the signed Int bit pattern of a
        // 32-bit-unsigned code round-trips to the correct unsigned value.
        wt.close(makeCloseInfo(code.toInt(), reason))
    }

    /** The streams [from] brings, each as [made] makes it. Its reader is made by the first accept, as it locks the stream for good. */
    private fun <S> incoming(
        from: () -> ReadableStreamJs,
        made: (JsAny) -> S,
    ) = object : BrowserIncoming<S> {
        private val reader by lazy { from().getReader() }
        private val pending = PendingRead { reader.read() }

        override suspend fun next(): BrowserArrival<S> {
            val chunk = pending.taken { it.await<ReadChunkJs>() }
            return if (chunk.done) BrowserArrival.NoMore else BrowserArrival.Stream(made(chunk.value!!))
        }
    }
}
