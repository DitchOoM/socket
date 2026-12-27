package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.AppleTestCerts
import com.ditchoom.quic.quiche.SecurityFrameworkPeerCertificateBackend
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.appleSockAddrLayout

/** The committed test identity, materialized into `TMPDIR` where the simulator's working directory has no `testcerts/`. */
internal actual fun nativeCoreTls(): QuicTlsConfig = AppleTestCerts.tlsConfig

internal actual fun nativeCertPath(name: String): String = AppleTestCerts.path(name)

internal actual fun platformPeerCertificates(): PeerCertificateSupport =
    PeerCertificateSupport.Available(SecurityFrameworkPeerCertificateBackend, clocks = Clocks.System)

internal actual fun nativeSockAddrCodec(): SocketAddressCodec = SocketAddressCodec(appleSockAddrLayout)
