package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.CertificateHashVerification
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.X509PinFields
import com.ditchoom.quic.trust.AppleTrustSource
import com.ditchoom.transport.tls.CertificateCheck

/** SecTrust after the handshake where the system's trust decides ([usesSecTrust]); BoringSSL in the handshake otherwise. */
internal actual fun platformChainTrust(options: QuicOptions): PlatformChainTrust =
    if (usesSecTrust(options)) appleSystemChainTrust else PlatformChainTrust.InHandshake

/** Apple has no native X.509 reader usable on every supported OS version; the shared DER walk reads the fields. */
internal actual fun parsePinnedLeafFieldsHere(der: ReadBuffer): X509PinFields? = parsePinnedLeafFieldsDer(der)

/**
 * Effective peer-verification decision, mirroring [applyQuicOptions]'s policy (and the Linux
 * connect path's local copy): pinned hashes verify the chain only under RequireBoth; otherwise
 * verify unless explicitly disabled, and always when CA anchors are pinned.
 */
internal fun effectiveVerifyPeer(o: QuicOptions): Boolean =
    if (o.serverCertificateHashes.isNotEmpty()) {
        o.certificateHashVerification == CertificateHashVerification.RequireBoth
    } else {
        o.certificateCheck != CertificateCheck.Skipped || o.trustedCaCertificatesPem.isNotEmpty()
    }

/**
 * Whether SecTrust ([appleSystemChainTrust]) rather than BoringSSL validates the server chain, on
 * every Apple system alike: peer verification on, no pinned anchors or leaf hashes, and [AppleTrustSource.SystemTrustStore].
 */
internal fun usesSecTrust(o: QuicOptions): Boolean =
    o.appleTrustSource == AppleTrustSource.SystemTrustStore &&
        o.trustedCaCertificatesPem.isEmpty() &&
        o.serverCertificateHashes.isEmpty() &&
        effectiveVerifyPeer(o)

internal actual val rootsHere: RootsHere get() = RootsHere.SystemOrBundled
