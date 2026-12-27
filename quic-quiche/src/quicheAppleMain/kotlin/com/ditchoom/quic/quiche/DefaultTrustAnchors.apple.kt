package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.quic.QuicOptions

/**
 * The bundled Mozilla roots, on every Apple system. The system's own trust hands out no list: it is asked with the chain
 * ([appleSystemChainTrust]), and this is what BoringSSL checks against where it is not asked ([usesSecTrust]).
 */
internal actual fun loadDefaultTrustAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    quicOptions: QuicOptions,
    bufferFactory: BufferFactory,
) {
    loadPemBundle(api, config, MOZILLA_CA_ROOTS_PEM, bufferFactory)
}
