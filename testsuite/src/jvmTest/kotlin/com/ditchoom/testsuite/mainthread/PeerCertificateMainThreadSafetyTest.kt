package com.ditchoom.testsuite.mainthread

import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.testsuite.mainthread.QuicFixtures.echoRoundTrip
import com.ditchoom.testsuite.mainthread.QuicFixtures.serveEcho
import com.ditchoom.testsuite.quic.failure
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.LocalPort

/**
 * The WebTransport peer role from the main-like thread: bind a QUIC server that presents a generated
 * certificate, through the PEM files [com.ditchoom.quic.trust.PeerCertificate.withPemFiles] writes for the TLS stack.
 *
 * The certificate is minted on the main-like thread too: [PeerCertificateSupport.Available.mint] moves
 * its key generation (which reads the OS entropy device) to an IO dispatcher itself.
 */
class PeerCertificateMainThreadSafetyTest {
    @Test
    fun mintAndBindWithACertificate() =
        runOnMainLike {
            val support = assertIs<PeerCertificateSupport.Available>(Quiche.peerCertificates)
            support.mint().use { certificate ->
                assertOnMainLike("PeerCertificateSupport.Available.mint")
                certificate.withPemFiles { tls ->
                    assertOnMainLike("PeerCertificate.withPemFiles")
                    val served =
                        bindQuic(Quiche, BindTo.Ephemeral, QuicFixtures.alpn, tls, QuicFixtures.options) {
                            val listener = this
                            assertOnMainLike("QuicListener.bind(Quiche, certificate's PEM files)")
                            coroutineScope {
                                val echo = launch { listener.serveEcho() }
                                try {
                                    withContext(Dispatchers.IO) {
                                        val connect =
                                            connectQuic(
                                                Quiche,
                                                Dial("localhost", listener.port),
                                                QuicFixtures.alpn,
                                                QuicFixtures.options,
                                                TransportConfig.Default.withConnectTimeout(10.seconds),
                                            ) {
                                                val it = this
                                                it.echoRoundTrip(checkThread = false)
                                            }
                                        assertNull(connect.failure())
                                    }
                                } finally {
                                    echo.cancel()
                                }
                            }
                        }
                    assertNull(served.failure())
                }
            }
        }
}
