@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A goodbye that failed (here: the close_notify written to a connection the peer reset) is not repeated and not a success the
 * second time: the FIN must not follow a close_notify that did not go out whole, so a second `closeWrite` fails too. Red before on the
 * JVM, where the second call found the TLS engine's outbound done, skipped the record, and the shutdown the JDK answers ok to on
 * ENOTCONN made it a success.
 */
class CloseWriteTwiceUnderTlsTests {
    @Test
    fun aSecondCloseWriteAfterAFailedOneIsNotSuccess() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            withTlsServer(CloseWriteTwiceUnderTlsTests::class, handler = { abort() }) { port ->
                val client =
                    connectTcp(
                        Dial("127.0.0.1", port),
                        TcpConfig.client(
                            TransportConfig.Default.leaked().withConnectTimeout(10.seconds),
                            tls = TlsConfig.Insecure,
                        ),
                    ) {
                        awaitResetLanded(this, localPort())
                        val first = closeWrite()
                        val second = closeWrite()
                        assertTrue(first.fold({ false }, { true }).not(), "the first goodbye went to a reset connection: $first")
                        assertTrue(second.fold({ false }, { true }).not(), "a second closeWrite after a failed one is not success: $second")
                    }
                client.orReturn { error("no connection: $it") }
            }
        }
}
