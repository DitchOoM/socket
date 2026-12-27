@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.quic.quiche.core.testing

import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.BoringSslPeerCertificateBackend
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.testkit.fixtures.pemIdentity
import com.ditchoom.testshared.pathOf
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.linuxSockAddrLayout
import platform.posix.F_OK
import platform.posix.access

/** The committed test identity, found from the module's or the repository's directory. */
internal actual fun nativeCoreTls(): QuicTlsConfig =
    QuicTlsConfig.of(pemIdentity(pathOf(nativeCertPath("cert.crt")), pathOf(nativeCertPath("cert.key"))))

internal actual fun nativeCertPath(name: String): String {
    val candidates = listOf("testcerts/$name", "quic-quiche/testcerts/$name")
    return candidates.firstOrNull { access(it, F_OK) == 0 } ?: throw AssertionError("test cert not found: $name (tried $candidates)")
}

internal actual fun platformPeerCertificates(): PeerCertificateSupport =
    PeerCertificateSupport.Available(BoringSslPeerCertificateBackend, clocks = Clocks.System)

internal actual fun nativeSockAddrCodec(): SocketAddressCodec = SocketAddressCodec(linuxSockAddrLayout)
