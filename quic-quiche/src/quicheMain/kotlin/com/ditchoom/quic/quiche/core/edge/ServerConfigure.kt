package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.use
import com.ditchoom.quic.IdentityFile
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.encodeAlpnList
import com.ditchoom.quic.quiche.ApiQuicConfigCalls
import com.ditchoom.quic.quiche.PemFile
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConfig
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.applySessionTicketKeys
import com.ditchoom.quic.quiche.asksForClientCertificate
import com.ditchoom.quic.quiche.core.conn.HandshakeRule
import com.ditchoom.quic.quiche.loadTrustAnchors
import com.ditchoom.quic.quiche.pemFileAt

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
    loadIdentity(api, quicheConfig, tls, factory).orRefuse()
    encodeAlpnList(
        options.applicationProtocols,
        factory,
    ).use { api.configSetApplicationProtos(quicheConfig, addressOf(it), it.remaining()) }
    applyQuicOptions(options.forQuiche(QuicRole.Server), ApiQuicConfigCalls(api, quicheConfig), QuicRole.Server, ceiling)
    if (asksForClientCertificate(options)) loadTrustAnchors(api, quicheConfig, options, factory)
    handshake.applyTo(api, quicheConfig)
    api.applySessionTicketKeys(quicheConfig, tls.sessionTicketKeys, factory)
}

/**
 * Loads the chain and key named by [tls] into [config], or answers the refusal with the file and the reason ([QuicRefusal.Identity]):
 * quiche answers only a code, so a failed load asks the file what it is, and a key that fails with the chain loaded but parses
 * alone is the key that does not match the chain. A serve never goes on without an identity: its handshakes would all close with an
 * internal error.
 */
private fun loadIdentity(
    api: QuicheApi,
    config: QuicheConfig,
    tls: QuicTlsConfig,
    factory: BufferFactory,
): OptionVerdict {
    val chain = nullTerminated(tls.certChainPath, factory).use { api.configLoadCertChainFromPemFile(config, addressOf(it)) }
    if (chain != 0) return OptionVerdict.Refused(unusable(IdentityFile.CertificateChain, tls.certChainPath))
    val key = nullTerminated(tls.privKeyPath, factory).use { api.configLoadPrivKeyFromPemFile(config, addressOf(it)) }
    if (key == 0) return OptionVerdict.Honoured
    val refusal = unusable(IdentityFile.PrivateKey, tls.privKeyPath)
    val mismatch = refusal is QuicRefusal.Identity.NotPem && parsesAlone(api, tls.privKeyPath, factory)
    return OptionVerdict.Refused(if (mismatch) QuicRefusal.Identity.KeyDoesNotMatch(tls.certChainPath, tls.privKeyPath) else refusal)
}

/** What the file at [path] is when quiche refused it: absent, unreadable, or (a readable file) not a PEM it parses. */
private fun unusable(
    file: IdentityFile,
    path: String,
): QuicRefusal.Identity =
    when (pemFileAt(path)) {
        is PemFile.NotFound -> QuicRefusal.Identity.NotFound(file, path)
        is PemFile.Unreadable -> QuicRefusal.Identity.Unreadable(file, path)
        is PemFile.Armoured, is PemFile.Plain -> QuicRefusal.Identity.NotPem(file, path)
    }

/** Whether quiche parses the key at [path] into a config that has no certificate, where nothing can mismatch. */
private fun parsesAlone(
    api: QuicheApi,
    path: String,
    factory: BufferFactory,
): Boolean {
    val scratch = api.configNew(QUIC_V1)
    try {
        return nullTerminated(path, factory).use { api.configLoadPrivKeyFromPemFile(scratch, addressOf(it)) } == 0
    } finally {
        api.configFree(scratch)
    }
}

private const val QUIC_V1 = 1
