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
        val caBundlePath = writeCaBundleToTempFile(caPems)
        try {
            nullTerminated(caBundlePath, bufferFactory).use { caBuf ->
                val rc = api.configLoadVerifyLocationsFromFile(config, caBuf.nativeMemoryAccess!!.nativeAddress.toLong())
                if (rc != 0 && quicOptions.trustedCaCertificatesPem.isNotEmpty()) refuse(QuicRefusal.Option.Trust.NoCertificate)
                check(rc == 0) { "Failed to load trusted CA certificates: $rc" }
            }
        } finally {
            val _ = runCatching { java.io.File(caBundlePath).delete() }
        }
    }
}
