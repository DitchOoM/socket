package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.PlatformChainTrust
import com.ditchoom.quic.quiche.QuicConfigCalls
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.certificatesNamed
import com.ditchoom.quic.quiche.core.conn.ChainSource
import com.ditchoom.quic.quiche.core.life.ServerCheckedBy
import com.ditchoom.quic.quiche.platformChainTrust
import com.ditchoom.quic.quiche.verifiersOf
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.tls.CertificateCheck

/**
 * The calls a client config is built with from [options]: the shared option calls, with quiche's own chain check
 * off where the platform's store checks the chain after the handshake instead.
 */
internal fun applyClientOptions(
    options: QuicClientOptions,
    calls: QuicConfigCalls,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
) {
    applyQuicOptions(options, calls, ceiling)
    when (platformChainTrust(options)) {
        is PlatformChainTrust.InHandshake -> Unit
        is PlatformChainTrust.AfterHandshake -> calls.verifyPeer(false)
    }
}

/** Pins, app verifiers and some system stores require the chain after TLS. */
internal fun QuicClientOptions.checksServerAfterHandshake(): Boolean =
    certificatesNamed(this).isNotEmpty() ||
        verifiersOf(this).isNotEmpty() ||
        platformChainTrust(this) is PlatformChainTrust.AfterHandshake

/** Copied at completion only when [ServerCheck] will read it. */
internal fun chainSourceOf(
    options: QuicClientOptions,
    factory: BufferFactory,
): ChainSource = if (options.checksServerAfterHandshake()) ChainSource.Copied(factory) else ChainSource.NotAsked

/** Who checks the server [options] ask for: the connect where it reads the [chain] the handshake copied, TLS where nothing is left to read. */
@OptIn(InsecureTlsApi::class)
internal fun serverCheckedBy(
    options: QuicClientOptions,
    chain: ChainSource,
): ServerCheckedBy =
    when (options.certificateCheck) {
        CertificateCheck.Skipped -> if (options.sessionHashes.isEmpty()) ServerCheckedBy.Nobody else ServerCheckedBy.TheConnect
        is CertificateCheck.PinnedKey,
        is CertificateCheck.ShortLivedCertificate,
        is CertificateCheck.VerifiersOnly,
        -> ServerCheckedBy.TheConnect
        is CertificateCheck.Required ->
            when (chain) {
                is ChainSource.Copied -> ServerCheckedBy.TheConnect
                is ChainSource.NotAsked -> ServerCheckedBy.Tls
            }
    }
