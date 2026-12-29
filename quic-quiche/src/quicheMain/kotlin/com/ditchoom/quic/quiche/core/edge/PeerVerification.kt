package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.PlatformChainTrust
import com.ditchoom.quic.quiche.QuicConfigCalls
import com.ditchoom.quic.quiche.QuicRole
import com.ditchoom.quic.quiche.ReceiveCeiling
import com.ditchoom.quic.quiche.applyQuicOptions
import com.ditchoom.quic.quiche.core.conn.ChainSource
import com.ditchoom.quic.quiche.platformChainTrust

/**
 * The calls a client config is built with from [options]: the shared option calls, with quiche's own chain check
 * off where the platform's store checks the chain after the handshake instead.
 */
internal fun applyClientOptions(
    options: QuicOptions,
    calls: QuicConfigCalls,
    ceiling: ReceiveCeiling = ReceiveCeiling.OfOptions,
) {
    applyQuicOptions(options, calls, QuicRole.Client, ceiling)
    when (platformChainTrust(options)) {
        is PlatformChainTrust.InHandshake -> Unit
        is PlatformChainTrust.AfterHandshake -> calls.verifyPeer(false)
    }
}

/** A client with a certificate must finish verifying the server before it presents its own identity. */
internal fun QuicOptions.checksServerAfterHandshake(): Boolean =
    serverCertificateHashes.isNotEmpty() ||
        serverCertVerifiers.isNotEmpty() ||
        platformChainTrust(this) is PlatformChainTrust.AfterHandshake

/** Copied at completion only when [ServerCheck] will read it. */
internal fun chainSourceOf(
    options: QuicOptions,
    factory: BufferFactory,
): ChainSource = if (options.checksServerAfterHandshake()) ChainSource.Copied(factory) else ChainSource.NotAsked
