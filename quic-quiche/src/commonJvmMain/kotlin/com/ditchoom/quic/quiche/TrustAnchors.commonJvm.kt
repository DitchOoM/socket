@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.use
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.core.edge.nullTerminated
import com.ditchoom.quic.quiche.core.edge.refuse

/**
 * The CA trust anchors a peer is checked against: the caller's pinned PEM bundle if it gave one, else, when the peer is verified,
 * the roots of the system's trust, where that is a list of them ([systemTrust]). A quiche config starts
 * with no anchors and loads them only from a file, so the bundle goes through a temporary file.
 */
internal actual fun loadTrustAnchors(
    api: QuicheApi,
    config: QuicheConfig,
    quicOptions: QuicOptions,
    bufferFactory: com.ditchoom.buffer.BufferFactory,
) {
    val caPems =
        when {
            quicOptions.trustedCaCertificatesPem.isNotEmpty() -> quicOptions.trustedCaCertificatesPem
            !resolveVerifyPeer(quicOptions) -> emptyList()
            else ->
                when (val trust = systemTrust) {
                    is SystemTrust.Roots -> trust.pem()
                    is SystemTrust.Judge -> emptyList()
                }
        }
    if (caPems.isNotEmpty()) {
        val bundle = java.io.File.createTempFile("ditchoom-quic-ca", ".pem")
        try {
            bundle.writeText(caPems.joinToString("\n"))
            nullTerminated(bundle.absolutePath, bufferFactory).use { caBuf ->
                val rc = api.configLoadVerifyLocationsFromFile(config, caBuf.nativeMemoryAccess!!.nativeAddress.toLong())
                if (rc != 0 && quicOptions.trustedCaCertificatesPem.isNotEmpty()) refuse(QuicRefusal.Option.Trust.NoCertificate)
                check(rc == 0) { "Failed to load trusted CA certificates: $rc" }
            }
        } finally {
            // The JVM keeps every path registered with deleteOnExit until it exits, even one already deleted.
            val _ = runCatching { if (!bundle.delete()) bundle.deleteOnExit() }
        }
    }
}
