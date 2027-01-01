package com.ditchoom.transport

import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.TlsVersion

/**
 * What the engine of an open TLS link knows of its peer; [evidenceFrom] weighs an alert by it. An engine starts with [atHandshakeEnd] and goes on with
 * [opened]; a side that accepted the connection dials nobody, and stays at [None].
 */
@InternalSocketApi
sealed interface PeerProof {
    /** What is known once application data of the peer was opened. */
    fun opened(): PeerProof

    /** Nothing: the handshake is not done, no check of the peer or none of its name was asked for, or this side accepted the connection. */
    data object None : PeerProof {
        override fun opened(): PeerProof = None
    }

    /**
     * The check passed, and the engine may have called the handshake done before the server's Finished came (RFC 7918, TLS 1.2). The first
     * application data that opens shows that it came.
     */
    data object WithFirstData : PeerProof {
        override fun opened(): PeerProof = Made
    }

    /** The server passed the check, and its side of the handshake was finished. */
    data object Made : PeerProof {
        override fun opened(): PeerProof = Made
    }

    companion object {
        /** What a dial knows when its handshake settled on [version] and [check] was what it asked of the server's certificate. */
        @OptIn(InsecureTlsApi::class)
        fun atHandshakeEnd(
            version: TlsVersion,
            check: CertificateCheck,
        ): PeerProof =
            when (check) {
                // What the app's own code looked at, nobody here knows.
                CertificateCheck.Skipped, is CertificateCheck.VerifiersOnly -> None
                // The server proved that it holds the key the app named.
                is CertificateCheck.PinnedKey, is CertificateCheck.ShortLivedCertificate -> finishedIn(version)
                is CertificateCheck.Required ->
                    when (check.hostname) {
                        // Without a check of the name the certificate does not say which server answered.
                        HostnameCheck.Skipped -> None
                        HostnameCheck.Required -> finishedIn(version)
                    }
            }

        private fun finishedIn(version: TlsVersion): PeerProof =
            when (version) {
                // A 1.3 client is done only after the server's Finished (RFC 8446 section 4.4.4).
                TlsVersion.Tls13 -> Made
                TlsVersion.Tls10, TlsVersion.Tls11, TlsVersion.Tls12 -> WithFirstData
            }
    }
}
