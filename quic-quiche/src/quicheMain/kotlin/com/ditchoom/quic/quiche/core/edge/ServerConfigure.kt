package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicRefusal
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
import com.ditchoom.transport.tls.ClientAuth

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
    clientAuthVerdict(tls, options).orRefuse()
    encodeAlpnList(
        options.applicationProtocols,
        factory,
    ).use { api.configSetApplicationProtos(quicheConfig, addressOf(it), it.remaining()) }
    val calls = ApiQuicConfigCalls(api, quicheConfig)
    applyQuicOptions(options.forQuiche(), calls, ceiling)
    // Only a server that names authorities asks: without them nothing could vouch for a certificate.
    if (tls.clientAuth != ClientAuth.None) {
        calls.verifyPeer(true)
        loadNamedAnchors(api, quicheConfig, namedAnchors(tls.clientAuth), factory)
    }
    handshake.applyTo(api, quicheConfig)
    if (tls.clientAuth is ClientAuth.Required) {
        // Set this last. The ordinary verify_peer switch requests a certificate but accepts anonymous clients.
        if (!api.configRequireClientCert(quicheConfig)) refuse(QuicRefusal.Option.ClientAuth.RequiredNotEnforced)
    } else {
        api.applySessionTicketKeys(quicheConfig, tls.sessionTicketKeys, factory)
    }
}
