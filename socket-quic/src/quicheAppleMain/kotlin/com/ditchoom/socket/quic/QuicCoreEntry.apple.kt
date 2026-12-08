package com.ditchoom.socket.quic

import com.ditchoom.socket.quic.trust.PeerCertificateSupport

internal actual val corePeerCertificates: PeerCertificateSupport = PeerCertificateSupport.Available(SecurityFrameworkPeerCertificateBackend)
