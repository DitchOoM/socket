package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.AppleTestCerts
import com.ditchoom.quic.quiche.SecurityFrameworkPeerCertificateBackend
import com.ditchoom.quic.trust.PeerCertificateSupport

/** The committed test identity, materialized into `TMPDIR` where the simulator's working directory has no `testcerts/`. */
internal actual fun nativeCoreTls(): QuicTlsConfig = AppleTestCerts.tlsConfig

internal actual fun platformPeerCertificates(): PeerCertificateSupport =
    PeerCertificateSupport.Available(SecurityFrameworkPeerCertificateBackend)
