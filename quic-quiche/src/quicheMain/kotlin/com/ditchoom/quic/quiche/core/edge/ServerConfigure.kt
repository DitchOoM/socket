package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.applySessionTicketKeys
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.loadNamedAnchors
import com.ditchoom.quic.quiche.namedAnchors

/** Applies the certificate, ALPN, options, the authorities a client's certificate is checked against, handshake rule and session ticket keys to [quicheConfig]; an unusable identity is refused. */
internal fun configureServer(
    api: QuicheApi,
    quicheConfig: QuicheConfig,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    handshake: HandshakeRule,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
) {
    useIdentity(api, quicheConfig, tls.identity, factory).orRefuse()
    clientAuthVerdict(tls.clientAuth).orRefuse()
    encodeAlpnList(
        options.applicationProtocols,
        factory,
    ).use { api.configSetApplicationProtos(quicheConfig, addressOf(it), it.remaining()) }
    val calls = ApiQuicConfigCalls(api, quicheConfig)
    applyQuicOptions(options.forQuiche(), calls, ceiling)
    // Only a server that names authorities asks: without them nothing could vouch for a certificate.
    val authorities = namedAnchors(tls.clientAuth)
    if (authorities.isNotEmpty()) {
        calls.verifyPeer(true)
        loadNamedAnchors(api, quicheConfig, authorities, factory)
    }
    handshake.applyTo(api, quicheConfig)
    api.applySessionTicketKeys(quicheConfig, tls.sessionTicketKeys, factory)
}
