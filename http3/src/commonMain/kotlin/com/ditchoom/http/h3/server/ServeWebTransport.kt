@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.http.HttpVersion
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.webtransport.WebTransportLimits
import com.ditchoom.http.h3.webtransport.WebTransportTransport
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportOffer

/**
 * These options with what WebTransport needs of a server's QUIC connections (datagrams, a client's request and control streams, HTTP/3's
 * reset codes), for the listener [serveWebTransport] is called on. What the caller chose itself is kept.
 */
@ExperimentalIoApi
public fun QuicServerOptions.forWebTransportServer(): QuicServerOptions = forHttp3Server(WebTransportTransport.On)

/**
 * Serves WebTransport on every connection of this listener: each session a client, a browser's page included, asks for comes to [onOffer], which
 * accepts or refuses it. Any other HTTP/3 request is answered 404; a server that answers those too is `bindHttp3` with its `onWebTransport`.
 * Returns once the listener closed and every session is over.
 *
 * It takes a listener and no port, because a listener may have none of its own: one a relay hands out is served the same. Whoever makes the
 * listener offers [Http3Alpn] and gives it [forWebTransportServer]:
 *
 * ```
 * bindQuic(Quiche, BindTo.anyAddress(Port(4433)), Alpn(Http3Alpn), tls, QuicServerOptions.Default.forWebTransportServer()) {
 *     serveWebTransport { offer -> offer.accept { acceptEach { … } } }
 * }
 * ```
 *
 * [limits] is what one connection carries: one session by default. [config] is the sessions': its buffers, its observers, its waits.
 */
@ExperimentalIoApi
public suspend fun QuicListener<QuicConnection>.serveWebTransport(
    limits: WebTransportLimits = WebTransportLimits.Default,
    config: TransportConfig = TransportConfig.Default,
    onOffer: suspend (WebTransportOffer) -> Unit,
) {
    val http3 = H3ServerSettings.Default.withWebTransport(WebTransportUse.On(limits))
    serve {
        val _ =
            serveHttp3(
                config,
                http3 = http3,
                onWebTransport = onOffer,
            ) { respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty)) }
    }
}
