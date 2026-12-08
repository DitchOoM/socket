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
import kotlin.test.Test
import kotlin.test.assertIs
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
                serveQuic(QuicFixtures.tlsConfig(), QuicFixtures.options) { listener ->
                    assertOnMainLike("serveQuic bind")
                    coroutineScope {
                        val echo = launch { listener.serveEcho() }
                        try {
                            withContext(Dispatchers.IO) {
                                val connect =
                                    connectQuic(
                                        "localhost",
                                        listener.port,
                                        QuicFixtures.options,
                                        timeout = 10.seconds,
                                    ) { it.echoRoundTrip(checkThread = false) }
                                assertIs<QuicConnect.Connected<Unit>>(connect)
                            }
                        } finally {
                            echo.cancel()
                        }
                    }
                }
            assertIs<QuicServe.Serving<Unit>>(served)
            assertOnMainLike("server close")
        }
}
