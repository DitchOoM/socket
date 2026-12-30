@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.edge.nullTerminated
import com.ditchoom.quic.quiche.core.edge.refuse
import com.ditchoom.quic.trust.ServerRoots

/**
 * Write the supplied CA PEM blocks to a single temp bundle file and return its path.
 *
 * quiche/BoringSSL only loads verification anchors from a file path, so the in-memory PEM
 * must land on disk; the caller deletes it once `load_verify_locations` has read it. The
 * byte encoding happens inside `java.io` at this file boundary — no `ByteArray` in our code.
 */
private fun writeCaBundleToTempFile(pems: List<String>): String {
    val file = java.io.File.createTempFile("ditchoom-quic-ca", ".pem")
    file.deleteOnExit()
    file.writeText(pems.joinToString("\n"))
    return file.absolutePath
}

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
                is ServerRoots.Anchors -> loadNamedAnchors(api, config, roots.certificates, bufferFactory)
                ServerRoots.System ->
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
    if (pems.isEmpty() || loadPems(api, config, pems, bufferFactory) != 0) refuse(QuicRefusal.Option.Trust.NoCertificate)
}

/** A quiche config starts with no anchors and loads them only from a file, so [pems] go through a temporary one; quiche's return code. */
private fun loadPems(
    api: QuicheApi,
    config: QuicheConfig,
    pems: List<String>,
    bufferFactory: BufferFactory,
): Int {
    val caBundlePath = writeCaBundleToTempFile(pems)
    return try {
        nullTerminated(caBundlePath, bufferFactory).use {
            api.configLoadVerifyLocationsFromFile(config, it.nativeMemoryAccess!!.nativeAddress.toLong())
        }
    } finally {
        val _ = runCatching { java.io.File(caBundlePath).delete() }
    }
}
