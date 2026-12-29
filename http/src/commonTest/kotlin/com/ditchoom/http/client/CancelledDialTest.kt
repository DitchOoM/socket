@file:OptIn(com.ditchoom.transport.InternalSocketApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.address.Dial
import com.ditchoom.tcp.PlatformTcpListener
import com.ditchoom.tcp.Reach
import com.ditchoom.tcp.SocketNetwork
import com.ditchoom.tcp.TcpClientConnection
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.DialRoute
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A call that is cancelled ends the dial it started: its socket is closed, and its place in the pool is the next call's. */
class CancelledDialTest {
    /** Sockets whose connect is never answered. */
    private class NeverAnswers(
        private val inner: SocketNetwork,
    ) : SocketNetwork by inner {
        var opened = 0
        var closed = 0

        override fun allocateClient(
            config: TcpConfig,
            route: DialRoute,
        ): TcpClientConnection {
            val socket = inner.allocateClient(config, route)
            return object : TcpClientConnection by socket {
                override suspend fun open(to: Dial) {
                    opened++
                    awaitCancellation()
                }

                override suspend fun close() {
                    closed++
                    socket.close()
                }
            }
        }

        override fun allocateServer(config: TcpConfig): PlatformTcpListener = inner.allocateServer(config)
    }

    @Test
    fun itsSocketIsClosedAndTheOnlyPlaceIsFree() =
        runTest {
            val fake = FakeNetwork(this)
            val net = NeverAnswers(fake)
            connectionScope(fake.config()) {
                val http = httpClientOn(HttpSettings.Default.withPool(PoolLimits.Default.withMaxConnections(1)), Reach.Through(net))
                repeat(3) { round ->
                    val call = async { http.get("http://plain.test/x", Bodies.Text) }
                    runCurrent()
                    assertEquals(round + 1 to round, net.opened to net.closed, "the one place is free, and this call dials")
                    call.cancelAndJoin()
                    runCurrent()
                    assertEquals(round + 1 to round + 1, net.opened to net.closed, "the socket of the cancelled dial is closed")
                }
            }
            assertEquals(0L, testScheduler.currentTime, "nothing waited for a time")
        }
}
