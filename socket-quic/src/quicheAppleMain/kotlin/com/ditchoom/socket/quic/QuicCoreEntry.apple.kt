package com.ditchoom.socket.quic

internal actual val corePeerCertificates: PeerCertificateSupport = PeerCertificateSupport.Available(SecurityFrameworkPeerCertificateBackend)
