package com.ditchoom.testsuite.mainthread

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.testsuite.mainthread.QuicFixtures.echoRoundTrip
import com.ditchoom.testsuite.mainthread.QuicFixtures.serveEcho
import com.ditchoom.testsuite.quic.failure
import com.ditchoom.transport.TransportConfig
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
    /** Read from its files here, on the test's own thread: only what the app does is under watch. */
    private val tls = QuicFixtures.tlsConfig()

    @Test
    fun firstBindAcceptServeClose() =
        runOnMainLike {
            val served =
                bindQuic(Quiche, BindTo.Ephemeral, QuicFixtures.alpn, tls, QuicFixtures.options.forServer()) {
                    val listener = this
                    assertOnMainLike("QuicListener.bind bind")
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
            assertOnMainLike("server close")
        }
}
