package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.applySessionTicketKeys
import com.ditchoom.quic.quiche.asksForClientCertificate
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.loadTrustAnchors
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust

/** Applies the certificate, ALPN, options, the authorities a client's certificate is checked against, handshake rule and session ticket keys to [quicheConfig]; an unusable identity is refused. */
internal fun configureServer(
    api: QuicheApi,
    quicheConfig: QuicheConfig,
    tls: QuicTlsConfig,
    options: QuicOptions,
    factory: BufferFactory,
    handshake: HandshakeRule,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
) {
    useIdentity(api, quicheConfig, tls.identity, factory).orRefuse()
    clientAuthVerdict(tls.clientAuth).orRefuse()
    val asked = options.askingClients(tls.clientAuth)
    encodeAlpnList(
        options.applicationProtocols,
        factory,
    ).use { api.configSetApplicationProtos(quicheConfig, addressOf(it), it.remaining()) }
    applyQuicOptions(asked.forQuiche(QuicRole.Server), ApiQuicConfigCalls(api, quicheConfig), QuicRole.Server, ceiling)
    if (asksForClientCertificate(asked)) loadTrustAnchors(api, quicheConfig, asked, factory)
    handshake.applyTo(api, quicheConfig)
    api.applySessionTicketKeys(quicheConfig, tls.sessionTicketKeys, factory)
}

/** These options of a server with the anchors of [auth] as the ones its clients' certificates are checked against. */
private fun QuicOptions.askingClients(auth: ClientAuth): QuicOptions =
    when (auth) {
        ClientAuth.None -> withTrust(ClientTrust.System)
        is ClientAuth.Optional -> withTrust(auth.trust)
        is ClientAuth.Required -> withTrust(auth.trust)
    }
