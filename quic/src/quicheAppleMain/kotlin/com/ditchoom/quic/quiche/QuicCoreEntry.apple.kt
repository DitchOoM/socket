package com.ditchoom.quic.quiche

import com.ditchoom.quic.trust.PeerCertificateSupport

internal actual val corePeerCertificates: PeerCertificateSupport = PeerCertificateSupport.Available(SecurityFrameworkPeerCertificateBackend)
