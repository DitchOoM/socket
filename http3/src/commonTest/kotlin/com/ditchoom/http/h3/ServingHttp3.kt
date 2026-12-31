package com.ditchoom.http.h3

import com.ditchoom.address.BindTo
import com.ditchoom.http.Responded
import com.ditchoom.http.h3.server.Http3Listener
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.bindHttp3
import com.ditchoom.http.h3.webtransport.WebTransportUse
import com.ditchoom.outcome.Outcome
import com.ditchoom.quic.QuicEngine
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportConfig
import com.ditchoom.webtransport.WebTransportOffer
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A bound HTTP/3 server that serves [onRequest] (and [onWebTransport], when [options] turn WebTransport on) while [block] plays its clients. */
internal suspend fun <R> servingHttp3(
    engine: QuicEngine,
    tls: QuicTlsConfig,
    at: BindTo = BindTo.Ephemeral,
    quicOptions: QuicServerOptions = QuicServerOptions.Default,
    options: Http3ServerOptions = Http3ServerOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onWebTransport: suspend (WebTransportOffer) -> Unit = {},
    onRequest: suspend Http3ServerExchange.() -> Responded,
    block: suspend Http3Listener.() -> R,
): Outcome<R, NotBound> =
    bindHttp3(engine, at, tls, options, quicOptions, config) {
        val server = this
        coroutineScope {
            val serving =
                launch {
                    when (options.webTransport) {
                        WebTransportUse.Off -> server.serve(handler = onRequest)
                        is WebTransportUse.On -> server.serve(onWebTransport, handler = onRequest)
                    }
                }
            try {
                server.block()
            } finally {
                server.stopAccepting()
                serving.cancel()
            }
        }
    }
