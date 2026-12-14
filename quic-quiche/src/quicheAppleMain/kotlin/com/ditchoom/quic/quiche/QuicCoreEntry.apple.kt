package com.ditchoom.quic.quiche

import com.ditchoom.io.Clocks
import com.ditchoom.quic.trust.PeerCertificateSupport

internal actual val corePeerCertificates: PeerCertificateSupport =
    PeerCertificateSupport.Available(
        SecurityFrameworkPeerCertificateBackend,
        clocks = Clocks.System,
    )
