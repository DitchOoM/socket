@file:OptIn(
    ExperimentalAtomicApi::class,
    InternalSocketApi::class,
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.sun.management.ThreadMXBean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The owner adds nothing per datagram: queueing a datagram on an owned link and flushing it allocates 0 bytes once the link exists
 * (the lane is a counter, the handle holds the queue). Read on the calling thread with HotSpot's allocated-bytes counter, the least
 * over several rounds, so a one-off (class loading, a JIT compile) is not counted.
 */
class LinkOwnerAllocationTest {
    private val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean

    private fun allocated(block: () -> Unit): Long {
        val tid = Thread.currentThread().threadId()
        val before = bean.getThreadAllocatedBytes(tid)
        block()
        return bean.getThreadAllocatedBytes(tid) - before
    }

    @Test
    fun queueingAndFlushingOnAnOwnedLinkAllocatesNothingPerDatagram() {
        if (!bean.isThreadAllocatedMemorySupported) return
        bean.isThreadAllocatedMemoryEnabled = true
        val clock = LinkTestClock()
        val config = clock.config()
        val net = VirtualDatagramNet(BufferFactory.Default)
        val engine = VirtualEngine(net)
        val sender = PeerKey.v4(5001, 0x7F000001L)
        val receiver = PeerKey.v4(5002, 0x7F000001L)
        runBlocking {
            val owner = ConnectionScope(CoroutineScope(Job()), config)
            val a = owner.openDatagramLinkOn(engine, sender, LinkPeer.Any, config, OnThrow.Cut).fold({ it }, { error("$it") })
            val b = owner.openDatagramLinkOn(engine, receiver, LinkPeer.Any, config, OnThrow.Cut).fold({ it }, { error("$it") })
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
            var least = Long.MAX_VALUE
            repeat(20) { least = minOf(least, allocated { repeat(100) { round() } }) }
            assertEquals(0L, least, "1000 datagrams queued, sent and received on an owned link allocated $least bytes")
            assertTrue(owner.shutdown(Shutdown.Immediate) === com.ditchoom.transport.ShutdownReport.Clean)
        }
    }
}
