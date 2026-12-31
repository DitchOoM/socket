@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.edge.nullTerminated
import com.ditchoom.quic.quiche.core.edge.refuse
import com.ditchoom.transport.tls.TrustedRoots

/**
 * The CA trust anchors a server is checked against: the caller's pinned PEM bundle if it gave one, else, when the chain is checked,
 * the roots of the system's trust, where that is a list of them ([systemTrust]).
 */
internal actual fun loadTrustAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    quicOptions: QuicClientOptions,
    bufferFactory: BufferFactory,
) {
    when (val asked = rootsAsked(quicOptions)) {
        RootsAsked.NoChain -> Unit
        is RootsAsked.Checked ->
            when (val roots = asked.roots) {
                is TrustedRoots.Only -> loadNamedAnchors(api, config, roots.certificates, bufferFactory)
                is TrustedRoots.SystemAnd -> refuse(QuicRefusal.Option.Trust.NotBuiltYet)
                TrustedRoots.System ->
                    when (val trust = systemTrust) {
                        is SystemTrust.Roots -> {
                            val rc = loadPems(api, config, trust.pem(), bufferFactory)
                            check(rc == 0) { "Failed to load the system's CA certificates: $rc" }
                        }
                        is SystemTrust.Judge -> Unit
                    }
            }
    }
}

internal actual fun loadNamedAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    pems: List<String>,
    bufferFactory: BufferFactory,
) {
    if (loadPems(api, config, pems, bufferFactory) != 0) refuse(QuicRefusal.Option.Trust.RootsNotRead)
}

/** A quiche config starts with no anchors and loads them only from a file, so [pems] go through a temporary one; quiche's return code. */
private fun loadPems(
    api: QuicheApi,
    config: QuicheConfig,
    pems: List<String>,
    bufferFactory: BufferFactory,
): Int {
    val bundle = java.io.File.createTempFile("ditchoom-quic-ca", ".pem")
    return try {
        bundle.writeText(pems.joinToString("\n"))
        nullTerminated(bundle.absolutePath, bufferFactory).use {
            api.configLoadVerifyLocationsFromFile(config, it.nativeMemoryAccess!!.nativeAddress.toLong())
        }
    } finally {
        // The JVM keeps every path registered with deleteOnExit until it exits, even one already deleted.
        val _ = runCatching { if (!bundle.delete()) bundle.deleteOnExit() }
    }
}
