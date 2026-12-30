package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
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

/**
 * The WebTransport peer role from the main-like thread: bind a QUIC server that presents a generated
 * certificate ([com.ditchoom.quic.trust.PeerCertificate.withIdentity]).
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
                certificate.withIdentity { identity ->
                    assertOnMainLike("PeerCertificate.withIdentity")
                    val served =
                        bindQuic(
                            Quiche,
                            BindTo.Ephemeral,
                            QuicFixtures.alpn,
                            QuicTlsConfig.of(identity),
                            QuicFixtures.options.forServer(),
                        ) {
                            val listener = this
                            assertOnMainLike("QuicListener.bind(Quiche, certificate's identity)")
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
