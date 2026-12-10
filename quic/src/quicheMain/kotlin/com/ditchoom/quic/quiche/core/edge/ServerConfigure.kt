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
import com.ditchoom.quic.quiche.core.conn.HandshakeRule

/** Applies the certificate, ALPN, options, handshake rule and session ticket keys to [quicheConfig]. */
internal fun configureServer(
    api: QuicheApi,
    quicheConfig: QuicheConfig,
    tls: QuicTlsConfig,
    options: QuicOptions,
    factory: BufferFactory,
    handshake: HandshakeRule,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
) {
    nullTerminated(tls.certChainPath, factory).use { api.configLoadCertChainFromPemFile(quicheConfig, addressOf(it)) }
    nullTerminated(tls.privKeyPath, factory).use { api.configLoadPrivKeyFromPemFile(quicheConfig, addressOf(it)) }
    encodeAlpnList(
        options.applicationProtocols,
        factory,
    ).use { api.configSetApplicationProtos(quicheConfig, addressOf(it), it.remaining()) }
    applyQuicOptions(options.forQuiche(QuicRole.Server), ApiQuicConfigCalls(api, quicheConfig), QuicRole.Server, ceiling)
    handshake.applyTo(api, quicheConfig)
    api.applySessionTicketKeys(quicheConfig, tls.sessionTicketKeys, factory)
}
