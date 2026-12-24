package com.ditchoom.webtransport

import com.ditchoom.buffer.asUint8Array
import com.ditchoom.transport.PlatformDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await

/** The browser WebTransport session, over the platform's own `WebTransport` object: see [BrowserWebTransportSession]. */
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
    return BrowserWebTransportSession(wt, url)
}

internal fun BrowserWebTransportSession(
    wt: WebTransport,
    url: String,
) = BrowserWebTransportSession(JsPage(wt), BrowserDatagrams(wt, urlPort(url)))

/** The page's own `WebTransport` object. */
private class JsPage(
    private val wt: WebTransport,
) : BrowserPage {
    override val bidi = incoming({ wt.incomingBidirectionalStreams }) { it.unsafeCast<WebTransportBidirectionalStreamJs>().asBidi() }

    override val uni = incoming({ wt.incomingUnidirectionalStreams }) { JsReader(it.unsafeCast<ReadableStreamJs>().getReader()) }

    override suspend fun closed(): WebTransportCloseInfo {
        val closed = wt.closed.await()
        return WebTransportCloseInfo(closed.closeCode.toUInt(), closed.reason)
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
