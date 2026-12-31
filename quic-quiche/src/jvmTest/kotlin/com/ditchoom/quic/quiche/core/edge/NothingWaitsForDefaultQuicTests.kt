@file:OptIn(InternalSocketApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testshared.HeldDefault
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * QUIC goes on while `Dispatchers.Default` runs nothing ([HeldDefault]): the listener hands its connections to their handlers, and a client
 * over a socket the caller lent sends and receives.
 */
class NothingWaitsForDefaultQuicTests {
    private val options = coreTestOptions

    /**
     * A listener whose handler says that it ran and waits for its connection's end. [dial] has its port, and waits for the handler before it
     * closes: a connection that ended before a serve took it, with nothing in it to read, is never handed to one.
     */
    private fun served(dial: suspend (port: Int, handled: Deferred<Unit>) -> Unit) =
        HeldDefault.during {
            recordedBlocking {
                withTimeout(20.seconds) {
                    connectionScope {
                        val listener =
                            bindQuic(
                                Quiche,
                                BindTo.Ephemeral,
                                ALPN,
                                platformTlsConfig(),
                                options.forServer(),
                            ).orReturn { fail("not bound: $it") }
                        val handled = CompletableDeferred<Unit>()
                        val serving =
                            launch {
                                listener.serve {
                                    handled.complete(Unit)
                                    awaitEnd().let { }
                                }
                            }
                        try {
                            dial(listener.port.number, handled)
                        } finally {
                            listener.closeAll()
                            serving.join()
                        }
                    }
                }
            }
        }

    @Test
    fun aListenersConnectionIsHandled() =
        served { port, handled ->
            connectionScope {
                val connection = connectQuic(Quiche, Dial("127.0.0.1", Port(port)), ALPN, options).orReturn { fail("no connection: $it") }
                handled.await()
                connection.close().let { }
            }
        }

    @Test
    fun aConnectionOverALentSocketIsMadeAndClosed() =
        served { port, handled ->
            val socket = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            try {
                val connection =
                    Quiche
                        .connectOver(
                            socket,
                            SocketAddress(IpAddress("127.0.0.1"), Port(port)),
                            Host("localhost"),
                            options,
                            TransportConfig.Default,
                            10.seconds,
                        ).getOrElse { fail("no connection: $it") }
                handled.await()
                connection.close().let { }
            } finally {
                socket.close()
            }
        }

    private companion object {
        val ALPN = Alpn("test")
    }
}
