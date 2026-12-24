@file:OptIn(ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.transport.PlatformDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

/** The browser WebTransport session, over the platform's own `WebTransport` object: see [BrowserWebTransportSession]. */
internal actual suspend fun openBrowserSession(
    url: String,
    options: WebTransportOptions,
): WebTransportSession {
    // W3C WebTransport serverCertificateHashes: [{ algorithm, value: BufferSource }]. The browser
    // treats these as the sole trust check (no chain validation). Each value is copied to a fresh
    // Uint8Array at the wasm/JS boundary; toJsUint8Array does not advance the source buffer.
    val certHashes = jsNewArray()
    for (hash in options.serverCertificateHashes) {
        jsPushCertHash(certHashes, hash.algorithm, hash.value.toJsUint8Array(hash.value.remaining()))
    }
    val wt = createWebTransport(url, makeWtInit(options.allowPooling, certHashes))
    try {
        wt.ready.await()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        throw WebTransportException(WebTransportFailure.PlatformFailed(PlatformDetail.Text("connect to $url failed: ${t.message}")), t)
    }
    return BrowserWebTransportSession(wt, url)
}

internal fun BrowserWebTransportSession(
    wt: WebTransportJs,
    url: String,
) = BrowserWebTransportSession(WasmPage(wt), BrowserDatagrams(wt, urlPort(url)))

/** The page's own `WebTransport` object. */
private class WasmPage(
    private val wt: WebTransportJs,
) : BrowserPage {
    override val bidi = incoming({ wt.incomingBidirectionalStreams }) { it.unsafeCast<WebTransportBidirectionalStreamJs>().asBidi() }

    override val uni = incoming({ wt.incomingUnidirectionalStreams }) { WasmReader(it.unsafeCast<ReadableStreamJs>().getReader()) }

    override suspend fun closed(): WebTransportCloseInfo {
        val closed = wt.closed.await<WebTransportCloseInfoJs>()
        return WebTransportCloseInfo(closed.closeCode.toUInt(), closed.reason)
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
