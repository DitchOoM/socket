@file:OptIn(InternalDatagramLoopApi::class, InternalIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.demux.loopbackV4
import com.ditchoom.quic.quiche.core.loop.platformLinks
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.toPathKey
import com.ditchoom.quic.quiche.servedOrWhyNot
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** An owner exists from the moment a socket is open: a serve that fails after binding leaves neither the port nor a buffer held. */
class FailedServeClosesItsSocketTests {
    @Test
    fun aServeWhoseReceiveSlabCannotBeMadeClosesItsSocket() = failsAndCloses(testNetStack)

    /** The stack Windows runs on, held on every host. */
    @Test
    fun aServeOnTheJdksStackWhoseReceiveSlabCannotBeMadeClosesItsSocket() = failsAndCloses(jdkStackOfThisRuntime())

    /** The factory refuses once the socket is bound, which is when the receive slab is made. */
    private fun failsAndCloses(stack: NetStack): Unit =
        recordedBlocking {
            val factory = RefusingFactory(IllegalStateException("planted"))
            var port = 0
            val real = stack.platformLinks()
            val engine =
                object : DatagramEngine by real.engine {
                    override fun open(spec: LinkSpec): Opened =
                        real.engine.open(spec).also {
                            port = (it as Opened.Link).local.toPathKey().port
                            factory.armed = true
                        }
                }
            val served =
                servedOrWhyNot {
                    QuicServe.Serving(
                        CoreListener(
                            coreServe(
                                mismatch = MismatchResponse.Fail,
                                bind = loopbackV4(),
                                tls = platformTlsConfig(),
                                options = coreTestOptions,
                                factory = factory,
                                api = platformQuicheApi(),
                                readPolicy = Deadline.Within(10.seconds),
                                writePolicy = Deadline.Within(10.seconds),
                                stack = stack,
                                config = ServerConfig(clocks = realClock.clocks),
                                clock = realClock,
                                links = { NativeLinks(engine, real.probe, real.watch, real.clients) },
                            ),
                        ),
                    )
                }
            assertIs<QuicServe.Failed>(served)
            assertNotEquals(0, port, "the server's socket was opened")
            // A socket the failed serve still held would refuse this bind with a BindException.
            DatagramSocket(port, InetAddress.getByName("127.0.0.1")).close()
            assertEquals(0, factory.unfreed(), "no buffer is left held")
        }
}
