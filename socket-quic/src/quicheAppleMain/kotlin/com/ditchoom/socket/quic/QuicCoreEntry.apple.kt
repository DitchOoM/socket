package com.ditchoom.socket.quic

actual val corePeerCertificates: PeerCertificateSupport = PeerCertificateSupport.Available(SecurityFrameworkPeerCertificateBackend)
