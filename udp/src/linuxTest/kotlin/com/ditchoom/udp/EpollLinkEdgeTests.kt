@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalForeignApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.receive
import com.ditchoom.sansio.Put
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.closedir
import platform.posix.opendir
import platform.posix.readdir
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What the epoll link does at the edges of the kernel's answers, each case forced by the socket's own state. */
internal class EpollLinkEdgeTests {
    private val rigs = ArrayList<LinkRig>()
    private val engine = PosixDatagramEngine(BufferFactory.deterministic())

    @AfterTest
    fun closeAll() = rigs.forEach { it.close() }

    private fun rig(
        local: PeerKey = loopback4(),
        batching: UdpBatching = UdpBatching.OneDatagramPerCall,
    ): LinkRig = LinkRig(openOn(engine, specOf(local, batching = batching))).also { rigs += it }

    private fun openDescriptors(): Int {
        val dir = opendir("/proc/self/fd") ?: error("no /proc/self/fd")
        var count = 0
        while (readdir(dir) != null) count++
        closedir(dir)
        return count
    }

    @Test
    fun aSocketOfNoFamilyReportsTheIpv4AddressAnIpv4DatagramWasSentTo() {
        val any = rig(PeerKey.Unknown)
        val four = rig()
        four.queue(PeerKey.v4(any.local.port, 0x7F000001L), bytesOf(4))
        four.flush()
        val inbox = any.inbox
        while (true) {
            val got = any.link.receive(inbox)
            if (got is ReceiveResult.Got) break
            any.awaitReadable()
        }
        assertEquals(PeerKey.v4(any.local.port, 0x7F000001L), inbox.arrivedOn(0))
        inbox.release()
    }

    @Test
    fun aSourceOnARecordOfASocketBoundToItsAddressIsLeftOutWhateverTheBatching() {
        for (batching in listOf(UdpBatching.OneDatagramPerCall, UdpBatching.WithoutSegments, UdpBatching.Newest)) {
            val a = rig(batching = batching)
            val b = rig(batching = batching)
            val notOurs = PeerKey.v4(0, 0xC0000201L) // 192.0.2.1, which no interface here has
            val buffer = a.outbox.buffer(notOurs)
            buffer.writeByte(9)
            assertEquals(Put.Taken, a.outbox.cut(b.local))
            val result = a.link.send(a.outbox)
            assertEquals(1, assertIs<SendResult.Took>(result).count, "$batching")
            assertSame(RecordOutcome.Sent, a.outbox.outcome(0), "$batching")
            a.outbox.consume(1)
            assertEquals(a.local, b.receive(1)[0].first, "$batching")
        }
    }

    @Test
    fun everyDescriptorAnEngineOpenedIsClosedOnceWhetherTheLinkWasUsedRefusedReopenedOrClosedTwice() {
        val before = openDescriptors()
        repeat(5) {
            // Ports no system hands out by itself: a reopen closes the socket and binds its port again, and on an ephemeral port
            // any process of the host may be given it in between (the link is then closed, as it is meant to be).
            val a = LinkRig(openToBindAgain(engine))
            val taken = engine.open(specOf(a.local)) // the port is held: a failed bind
            assertIs<Opened.Refused>(taken)
            val connected = LinkRig(openToBindAgain(engine, Peering.OnePeer(a.local)))
            assertEquals(Reopened.SameEndpoint, a.reopen())
            assertEquals(Reopened.SameEndpoint, connected.reopen())
            a.queue(connected.local, bytesOf(1))
            a.flush()
            a.close()
            connected.link.close()
            connected.close()
        }
        assertEquals(before, openDescriptors())
    }

    @Test
    fun aLinkClosedBeforeItsReopenIsRefusedAsClosedAndHoldsNoDescriptor() {
        val before = openDescriptors()
        val a = LinkRig(openOn(engine, specOf(loopback4())))
        a.link.close()
        assertEquals(Reopened.LinkClosed, a.opened.paths.reopen())
        a.close()
        assertEquals(before, openDescriptors())
    }

    @Test
    fun aReopenThatLosesItsPortClosesTheLinkAndTheNextPassIsRefusedAsClosed() {
        val before = openDescriptors()
        val lost = kotlin.concurrent.AtomicInt(0)
        val calls =
            object : QnetSocketCalls by LinkedSocketCalls {
                override fun openSocket(spec: Long): Int =
                    if (lost.value ==
                        1
                    ) {
                        -platform.posix.EADDRINUSE
                    } else {
                        LinkedSocketCalls.openSocket(spec)
                    }
            }
        val factory = BufferFactory.deterministic()
        val opened =
            openQnetLink(
                calls,
                factory,
                specOf(loopback4(), batching = UdpBatching.Newest),
                InterfaceLimits {
                    LinkedSocketCalls.readInterfaceMtus(factory)
                },
            )
        val a = LinkRig(assertIs<Opened.Link>(opened))
        lost.value = 1 // another process took the port in the gap between the old socket's close and the new one's bind
        assertIs<Reopened.Refused>(a.opened.paths.reopen())
        a.queue(a.local, bytesOf(1))
        val sent = a.link.send(a.outbox)
        assertIs<SendResult.Refused>(sent)
        a.close()
        assertEquals(before, openDescriptors())
    }
}
