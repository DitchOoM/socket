package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.ClientCertificate
import com.ditchoom.quic.quiche.ClientChainTrust
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.SystemTrust
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.applySessionTicketKeys
import com.ditchoom.quic.quiche.clientChainTrust
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.giveRoots
import com.ditchoom.quic.quiche.systemTrust
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.TrustedRoots

/** Applies the certificate, ALPN, options, the authorities a client's certificate is checked against, handshake rule and session ticket keys to [quicheConfig]; an unusable identity is refused. */
internal fun configureServer(
    api: QuicheApi,
    quicheConfig: QuicheConfig,
    tls: QuicTlsConfig,
    options: QuicServerOptions,
    factory: BufferFactory,
    handshake: HandshakeRule,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
    system: SystemTrust = systemTrust,
) {
    useIdentity(api, quicheConfig, tls.identity, factory).orRefuse()
    clientAuthVerdict(tls, options, system).orRefuse()
    encodeAlpnList(
        options.applicationProtocols,
        factory,
    ).use { api.configSetApplicationProtos(quicheConfig, addressOf(it), it.remaining()) }
    val calls = ApiQuicConfigCalls(api, quicheConfig)
    applyQuicOptions(options.forQuiche(), calls, ceiling)
    // Only a server that names authorities asks: without them nothing could vouch for a certificate.
    val judging = clientChainTrust(tls.clientAuth, system)
    when (val auth = tls.clientAuth) {
        ClientAuth.None -> Unit
        is ClientAuth.Optional -> askClients(api, quicheConfig, auth.trust, judging, factory)
        is ClientAuth.Required -> askClients(api, quicheConfig, auth.trust, judging, factory)
    }
    handshake.applyTo(api, quicheConfig)
    when (judging) {
        // Tickets are off in the config of a server that collects chains: nothing resumes with an identity that was not judged.
        is ClientChainTrust.AfterHandshake -> Unit
        is ClientChainTrust.InHandshake ->
            if (tls.clientAuth is ClientAuth.Required) {
                // Set this last. The ordinary verify_peer switch requests a certificate but accepts anonymous clients.
                if (!api.configRequireClientCert(quicheConfig)) refuse(QuicRefusal.Option.ClientAuth.RequiredNotEnforced)
            } else {
                api.applySessionTicketKeys(quicheConfig, tls.sessionTicketKeys, factory)
            }
    }
}

private fun askClients(
    api: QuicheApi,
    config: QuicheConfig,
    trust: TrustedRoots,
    judging: ClientChainTrust,
    factory: BufferFactory,
) {
    when (judging) {
        is ClientChainTrust.InHandshake -> {
            api.configVerifyPeer(config, true)
            giveRoots(api, config, trust, factory)
        }
        // The judge has the authorities: BoringSSL is given none, and judges no chain.
        is ClientChainTrust.AfterHandshake ->
            if (!api.configCollectClientChainUnjudged(config, judging.certificate == ClientCertificate.Required)) {
                refuse(QuicRefusal.Option.ClientAuth.RequiredNotEnforced)
            }
    }
}
