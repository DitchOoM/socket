package com.ditchoom.socket.testsuite.mainthread

import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnection
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.bind
import com.ditchoom.socket.quic.connect
import com.ditchoom.socket.testsuite.mainthread.QuicFixtures.echoRoundTrip
import com.ditchoom.socket.testsuite.mainthread.QuicFixtures.serveEcho
import com.ditchoom.socket.testsuite.quic.failure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * The QUIC server from the main-like thread, in a JVM that has never used QUIC (so its bind loads the native library):
 * bind, accept, serve one stream, close. The client runs off the main-like thread.
 */
class QuicServerMainThreadSafetyTest {
    @Test
    fun firstBindAcceptServeClose() =
        runOnMainLike {
            val served =
                QuicListener.bind(0, QuicFixtures.alpn, QuicFixtures.tlsConfig(), QuicFixtures.options) {
                    val listener = this
                    assertOnMainLike("QuicListener.bind bind")
                    coroutineScope {
                        val echo = launch { listener.serveEcho() }
                        try {
                            withContext(Dispatchers.IO) {
                                val connect =
                                    QuicConnection.connect(
                                        "localhost",
                                        listener.port,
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
            assertOnMainLike("server close")
        }
}
