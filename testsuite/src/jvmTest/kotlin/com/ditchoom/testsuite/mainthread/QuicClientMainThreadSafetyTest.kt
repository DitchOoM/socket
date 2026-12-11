package com.ditchoom.testsuite.mainthread

import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.bind
import com.ditchoom.quic.connect
import com.ditchoom.testsuite.mainthread.QuicFixtures.echoRoundTrip
import com.ditchoom.testsuite.mainthread.QuicFixtures.serveEcho
import com.ditchoom.testsuite.quic.failure
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.Unreachable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * The QUIC client from the main-like thread, in a JVM that has never used QUIC: its fresh JVM (the task forks one per
 * class) makes this connect the one that extracts and loads the native library.
 */
class QuicClientMainThreadSafetyTest {
    @Test
    fun firstConnectThenStreamRoundTrip() {
        // A UDP port that never answers, so the first-ever connect needs no QUIC server — a server bound first would
        // load the native library itself and hide the client's load.
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { silent ->
            runOnMainLike {
                assertIs<Unreachable>(
                    QuicConnection
                        .connect(
                            Quiche,
                            "localhost",
                            silent.localPort,
                            QuicFixtures.alpn,
                            QuicFixtures.options,
                            TransportConfig.Default.withConnectTimeout(1.seconds),
                        ) {
                        }.failure(),
                )
                assertOnMainLike("a first connect that timed out")

                // Then a full stream round trip: the server runs off the main-like thread, the client on it.
                val mainLike = coroutineContext[ContinuationInterceptor]!!
                withContext(Dispatchers.IO) {
                    val served =
                        QuicListener.bind(Quiche, 0, QuicFixtures.alpn, QuicFixtures.tlsConfig(), QuicFixtures.options) {
                            val listener = this
                            coroutineScope {
                                val echo = launch { listener.serveEcho() }
                                try {
                                    withContext(mainLike) {
                                        val connect =
                                            QuicConnection.connect(
                                                Quiche,
                                                "localhost",
                                                listener.port,
                                                QuicFixtures.alpn,
                                                QuicFixtures.options,
                                                TransportConfig.Default.withConnectTimeout(10.seconds),
                                            ) {
                                                val it = this
                                                assertOnMainLike("QuicConnection.connect")
                                                it.echoRoundTrip()
                                            }
                                        assertNull(connect.failure())
                                        assertOnMainLike("connection close")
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
}
