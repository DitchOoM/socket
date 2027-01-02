@file:OptIn(
    ExperimentalAtomicApi::class,
    InternalSocketApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.receive
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The owner adds nothing per datagram: queueing a datagram on an owned link and flushing it allocates 0 bytes once the link exists
 * (the lane is a counter, the handle holds the queue). Measured with the shared allocation windows: a one-off charge (class loading, a
 * JIT compile) lands in one window and is not counted.
 */
class LinkOwnerAllocationTest {
    @Test
    fun queueingAndFlushingOnAnOwnedLinkAllocatesNothingPerDatagram() {
        val clock = LinkTestClock()
        val config = clock.config()
        val net = VirtualDatagramNet(BufferFactory.Default)
        val engine = VirtualEngine(net)
        val sender = PeerKey.v4(5001, 0x7F000001L)
        val receiver = PeerKey.v4(5002, 0x7F000001L)
        runBlocking {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a =
                owner
                    .openDatagramLinkOn(
                        engine,
                        BindTo.loopback(Port(5001)),
                        LinkPeer.Any,
                        config,
                        OnThrow.Cut,
                    ).fold({ it }, { error("$it") })
            val b =
                owner
                    .openDatagramLinkOn(
                        engine,
                        BindTo.loopback(Port(5002)),
                        LinkPeer.Any,
                        config,
                        OnThrow.Cut,
                    ).fold({ it }, { error("$it") })
            val payload = BufferFactory.Default.wrap(ByteArray(64))
            val round = {
                for (i in 0 until 10) {
                    check(a.queue(receiver, payload) == Queued.Taken)
                }
                check(a.flush() is com.ditchoom.io.datagram.SendResult.Took)
                check(b.receive() is com.ditchoom.io.datagram.ReceiveResult.Got)
                b.inbox.release()
            }
            repeat(200) { round() }
            val least = AllocationWindows.smallestOf { repeat(100) { round() } }
            assertEquals(0L, least, "1000 datagrams queued, sent and received on an owned link allocated $least bytes")
            assertTrue(
                owner.shutdown(Shutdown.Immediate) is com.ditchoom.transport.ShutdownReport.Clean.HandedOver,
                "datagrams were sent: handed over",
            )
        }
    }
}
