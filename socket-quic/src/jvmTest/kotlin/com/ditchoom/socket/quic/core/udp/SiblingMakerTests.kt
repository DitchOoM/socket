package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.core.pool.FixedPool
import com.ditchoom.socket.quic.core.testing.nativeBytes
import com.ditchoom.socket.quic.core.testing.nativeShim
import com.ditchoom.socket.quic.tuning.UdpBatching
import com.ditchoom.socket.testkit.skip.SkipGate
import com.ditchoom.socket.testkit.skip.SkipReason
import com.ditchoom.socket.testkit.skip.recordSkip
import org.junit.AssumptionViolatedException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [SiblingMaker] over real `qnet` sockets, where the kernel offers siblings (Darwin): a member opens watched, read dry
 * and only then published, takes its address's datagrams from the wildcard listener, and a member retired while a
 * sender is inside its call is closed by that sender as it leaves, never under it.
 */
class SiblingMakerTests {
    private val shim by lazy { nativeShim(SiblingMakerTests::class) }
    private val limits = BatchLimits(maxDatagrams = 8, maxDatagramSize = 1500)
    private val listener = openWildcard()
    private val closed = ArrayList<Int>()
    private val table = listener.listenerTable(4)
    private val maker = SiblingMaker(listener, SocketSlots(table) { fd -> closed.add(fd).also { shim.close(fd) } })
    private val home = RecordingHome()
    private val loopback = PathKey(6, listener.local.port, 0L, 1L)

    @AfterTest
    fun closeListener() {
        listener.cell.close { fd -> shim.close(fd) }
    }

    @Test
    fun aMemberIsWatchedAndReadDryBeforeASenderCanFindIt() {
        assumeSiblingsByAddress()
        val opened = assertIs<PlannerAnswer.Opened>(maker.open(SocketScope.Local(loopback), SocketTicket.FIRST, home))
        assertEquals(listOf("watch"), home.events)
        assertIs<SocketSlot.Empty>(home.published.single(), "watched and read dry before a sender can find it")
        val held = assertIs<SocketSlot.Held>(table.at(opened.ticket))
        assertEquals(loopback, assertIs<SocketScope.Local>(held.scope).address)
        assertEquals(SendSource.Bound, SendSource.of(held.scope))
    }

    @Test
    fun theKernelHandsTheMemberItsAddresssDatagramsAndEachArrivesAtThatAddress() {
        assumeSiblingsByAddress()
        maker.open(SocketScope.Local(loopback), SocketTicket.FIRST, home)
        val sibling = home.watched.single()
        DatagramChannel.open().use { client ->
            client.send(ByteBuffer.wrap(byteArrayOf(1, 2, 3)), InetSocketAddress("::1", listener.local.port))
            val batch = receiveBatch()
            val io =
                NativeIo(
                    shim,
                    listener,
                    listOf(nativeBytes(NativeIo.SEND_RECORD)),
                    nativeBytes(
                        NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE,
                    ),
                )
            var got: ReceiveBatchResult = ReceiveBatchResult.Nothing
            repeat(200) {
                if (got !is ReceiveBatchResult.Nothing) return@repeat
                got = io.receiveOn(sibling, batch)
                if (got is ReceiveBatchResult.Nothing) Thread.sleep(5)
            }
            assertTrue(got is ReceiveBatchResult.Got || got is ReceiveBatchResult.GotLast, "$got")
            assertEquals(1, batch.count)
            assertEquals(loopback, assertIs<ArrivedOn.At>(batch.toAt(0)).local)
            assertIs<ReceiveBatchResult.Nothing>(io.receive(batch), "the wildcard listener saw none of it")
        }
    }

    @Test
    fun aMemberRetiredWhileASenderIsInsideClosesAsThatSenderLeaves() {
        assumeSiblingsByAddress()
        val opened = assertIs<PlannerAnswer.Opened>(maker.open(SocketScope.Local(loopback), SocketTicket.FIRST, home))
        val held = assertIs<SocketSlot.Held>(table.at(opened.ticket))
        val fd = held.cell.descriptor()
        held.cell.use(
            call = { inside ->
                maker.retire(opened.ticket, home)
                assertTrue(closed.isEmpty(), "the loop closed $inside under a sender")
                assertIs<SocketSlot.Empty>(table.at(opened.ticket), "a sender looking now finds the listener")
                0L
            },
            replacing = { 0L },
            closed = { 0L },
        )
        assertEquals(listOf(fd), closed, "the sender leaving last closed it, once")
        assertEquals(listOf("watch", "unwatch"), home.events)
    }

    @Test
    fun aSocketOfAnotherScopeIsNotAMembersMakers() {
        val answer = assertIs<PlannerAnswer.Refused>(maker.open(SocketScope.Wildcard, SocketTicket.FIRST, home))
        assertEquals(OpenRefused.NoSiblings, answer.why)
    }

    /** Skips, with the inventory's marker, where qnet reports no address siblings for the listener (every host but Darwin). */
    private fun assumeSiblingsByAddress() {
        if (listener.siblings is KernelSiblings.ByAddress) return
        val why = "qnet plans address siblings (KernelSiblings.ByAddress) for a Darwin wildcard listener only"
        recordSkip(SiblingMakerTests::class, SkipReason.HostBehaviourDiffers(why), SkipGate.HostCannotProvideIt("address siblings"))
        throw AssumptionViolatedException(why)
    }

    private fun receiveBatch(): ReceiveBatch {
        val buffers = List(limits.maxDatagrams) { ReceiveBuffer(it, nativeBytes(limits.maxDatagramSize)) }
        return ReceiveBatch(FixedPool(limits.maxDatagrams) { buffers[it] }, limits)
    }

    private fun openWildcard(): NativeSocket =
        when (
            val opened =
                NativeSocket.open(
                    shim,
                    nativeBytes(NativeSocket.SPEC_BYTES),
                    PathKey(6, 0, 0L, 0L),
                    SocketPeer.Unconnected,
                    1 shl 16,
                    1 shl 16,
                    UdpBatching.Newest,
                    limits.maxDatagrams,
                )
        ) {
            is NativeOpened.Opened -> opened.socket
            is NativeOpened.Refused -> throw AssertionError("qnet refused the listener: ${opened.refusal}")
            is NativeOpened.LayoutMismatch -> throw AssertionError("spec layout ${opened.mismatch.reported}")
        }

    private inner class RecordingHome : SiblingHome {
        val events = ArrayList<String>()
        val watched = ArrayList<Sibling>()
        val published = ArrayList<SocketSlot>()

        /** Records what the table held as each step ran, so the order of publish against watch is pinned. */
        override fun watch(sibling: Sibling): Watch {
            events.add("watch")
            watched.add(sibling)
            published.add(table.at(sibling.ticket))
            return Watch.Watched
        }

        override fun unwatch(sibling: Sibling) {
            events.add("unwatch")
            published.add(table.at(sibling.ticket))
        }
    }
}
