package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * `connectTimeout` bounds the whole connect, TLS handshake included. Network.framework's own
 * connection timeout covers only the TCP handshake, so a server that accepts TCP and then says nothing
 * used to hold `open()` for as long as it stayed silent: 8 s against a 2 s `connectTimeout`, measured.
 */
class AppleConnectTimeoutTests {
    @Test
    fun aTlsConnectToASilentServerTimesOutAtTheConnectTimeout() =
        runTestNoTimeSkipping {
            val server = PlatformTcpListener.allocate()
            val accepted = server.bindLoopback()
            val release = CompletableDeferred<Unit>()
            val serverJob =
                launch(Dispatchers.Default) {
                    accepted.collect { peer ->
                        // Accept the TCP connection, then never answer the ClientHello.
                        try {
                            release.await()
                        } finally {
                            peer.close()
                        }
                    }
                }
            try {
                val connectTimeout = 1.seconds
                val error =
                    try {
                        val socket =
                            openOrThrow(
                                "127.0.0.1",
                                server.port().number,
                                TransportConfig.Default.leaked().withConnectTimeout(connectTimeout),
                                tls = TlsConfig.Default,
                            )
                        socket.close()
                        fail("a TLS connect to a server that never answers must not succeed")
                    } catch (e: TransportException) {
                        if (e.failure !is TransportFailure.Timeout) throw e
                        e
                    }
                val context = assertIs<TransportFailure.Timeout.Connect>(error.failure)
                assertEquals(connectTimeout, context.deadline)
                assertEquals(Dialed.Target(Dial("127.0.0.1", server.port().number)), context.dialed)
                // The server stays silent until the test ends, so only the connect's own bound can end it: the typed timeout above
                // names that bound, and a connect that outlived it would not return before the test's own timeout.
            } finally {
                release.complete(Unit)
                server.close()
                serverJob.cancel()
            }
        }
}
