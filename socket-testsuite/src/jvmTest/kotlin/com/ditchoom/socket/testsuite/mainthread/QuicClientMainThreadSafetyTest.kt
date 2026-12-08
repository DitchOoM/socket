package com.ditchoom.socket.testsuite.mainthread

import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.connectQuic
import com.ditchoom.socket.quic.serveQuic
import com.ditchoom.socket.testsuite.mainthread.QuicFixtures.echoRoundTrip
import com.ditchoom.socket.testsuite.mainthread.QuicFixtures.serveEcho
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertIs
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
                assertIs<QuicConnect.Failed>(connectQuic("localhost", silent.localPort, QuicFixtures.options, timeout = 1.seconds) { })
                assertOnMainLike("a first connect that timed out")

                // Then a full stream round trip: the server runs off the main-like thread, the client on it.
                val mainLike = coroutineContext[ContinuationInterceptor]!!
                withContext(Dispatchers.IO) {
                    val served =
                        serveQuic(QuicFixtures.tlsConfig(), QuicFixtures.options) { listener ->
                            coroutineScope {
                                val echo = launch { listener.serveEcho() }
                                try {
                                    withContext(mainLike) {
                                        val connect =
                                            connectQuic("localhost", listener.port, QuicFixtures.options, timeout = 10.seconds) {
                                                assertOnMainLike("connectQuic")
                                                it.echoRoundTrip()
                                            }
                                        assertIs<QuicConnect.Connected<Unit>>(connect)
                                        assertOnMainLike("connection close")
                                    }
                                } finally {
                                    echo.cancel()
                                }
                            }
                        }
                    assertIs<QuicServe.Serving<Unit>>(served)
                }
            }
        }
    }
}
