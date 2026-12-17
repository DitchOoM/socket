package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.SendTarget
import com.ditchoom.quic.quiche.core.testing.assumeNativeStack
import com.ditchoom.quic.quiche.core.testing.nativeShim
import com.ditchoom.quic.tuning.UdpBatching
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A client io's second socket on the real kernel, on both stacks: opening one while one is open closes the earlier one,
 * a close closes both, and a promotion never sends a datagram tagged for the old socket out of the new one.
 */
class SecondSocketIoTests {
    private val shim by lazy { nativeShim(SecondSocketIoTests::class) }
    private val owned = ArrayList<NativeBytes>()
    private val channels = ArrayList<DatagramChannel>()

    @AfterTest
    fun freeAll() {
        channels.forEach { it.close() }
        owned.forEach { it.free() }
    }

    @Test
    fun aSecondChannelOpenedWhileOneIsOpenClosesTheEarlierOne() {
        val io = jdkClient(server().localAddress as InetSocketAddress)
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
        val earlier = io.secondChannel
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), SocketPin.Default))
        assertTrue(!earlier.isOpen, "the earlier second channel was closed")
        assertTrue(io.secondChannel !== earlier && io.secondChannel.isOpen)
        io.close()
    }

    /** A JDK channel is pinned before it binds; one the platform refuses to pin is closed and the move refused. */
    @Test
    fun aJdkSecondChannelIsPinnedBeforeItBindsAndARefusedPinLeavesNoChannel() {
        val io = jdkClient(server().localAddress as InetSocketAddress)
        val pinned = ArrayList<DatagramChannel>()
        val pin = SocketPin.Network(CELLULAR, PinHandle.Channel { channel -> Pinning.Pinned.also { pinned += channel } })
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), pin))
        assertTrue(pinned.single() === io.secondChannel, "the second channel was not the one pinned")
        val refusing =
            SocketPin.Network(
                CELLULAR,
                PinHandle.Channel { channel ->
                    Pinning.Refused(Thrown(java.io.IOException("refused"))).also {
                        pinned +=
                            channel
                    }
                },
            )
        assertIs<Beside.Refused>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), refusing))
        assertTrue(!pinned.last().isOpen, "the channel whose pin was refused was left open")
        io.close()
    }

    /** A JDK channel takes a channel pin only: a network handle, `qnet`'s form, is refused typed and leaves no channel. */
    @Test
    fun aJdkSecondChannelPinnedByANetworkHandleIsUnpinnableAndLeavesNoChannel() {
        val io = jdkClient(server().localAddress as InetSocketAddress)
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
        val carrying = io.secondChannel
        val pin = SocketPin.Network(CELLULAR, PinHandle.NetworkHandle(NETWORK_HANDLE))
        assertIs<Beside.Unpinnable>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), pin))
        assertTrue(!carrying.isOpen, "the earlier second channel was closed before the refused one was made")
        io.close()
    }

    /** `qnet` pins a network handle only: a JDK channel pin is refused typed before any descriptor is opened. */
    @Test
    fun aNativeSecondSocketPinnedByAChannelPinIsUnpinnable() {
        val io = nativeClient(server().localAddress as InetSocketAddress)
        val pin = SocketPin.Network(CELLULAR, PinHandle.Channel { throw AssertionError("a native socket was handed to a JDK pin") })
        assertIs<Beside.Unpinnable>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), pin))
        assertEquals(io.descriptor(), io.secondDescriptor(), "a descriptor was opened for a pin that cannot be made")
        io.close()
    }

    /**
     * Desktop `qnet` pins no socket to a network: the spec's network handle is refused typed by the library itself, no
     * descriptor is left open, and the carrying socket's own network (the default route) is what it reopens on.
     */
    @Test
    fun aDesktopNativeSocketPinnedByANetworkHandleIsUnpinnableAndTheCarryingSocketReopensUnpinned() {
        val io = nativeClient(server().localAddress as InetSocketAddress)
        val pin = SocketPin.Network(CELLULAR, PinHandle.NetworkHandle(NETWORK_HANDLE))
        assertIs<Beside.Unpinnable>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), pin))
        assertEquals(io.descriptor(), io.secondDescriptor(), "a descriptor was opened for a pin that cannot be made")
        assertIs<Reopened.SameEndpoint>(io.reopen(), "the carrying socket reopened on the refused pin's network")
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), SocketPin.Default))
        io.close()
    }

    /**
     * A reopen binds the new socket to the old one's address and port while the old one is still open, so a refused bind
     * would leave the old one carrying; once it holds the address the old one is closed, and the new one shares nothing:
     * no other socket can bind the port beside it.
     */
    @Test
    fun aJdkReopenHoldsTheSameAddressAndPortCloseTheOldChannelAndSharesNothing() {
        val server = server()
        val io = jdkClient(server.localAddress as InetSocketAddress)
        val old = io.channel
        val local = old.localAddress
        assertIs<Reopened.SameEndpoint>(io.reopen())
        assertTrue(!old.isOpen, "the old channel stayed open")
        assertTrue(io.channel !== old && io.channel.isOpen)
        assertEquals(local, io.channel.localAddress, "the new channel holds another address")
        assertEquals(server.localAddress, io.channel.remoteAddress, "the new channel is connected elsewhere")
        assertEquals(false, io.channel.getOption(java.net.StandardSocketOptions.SO_REUSEADDR), "the new channel still shares its port")
        assertTrue(
            runCatching { DatagramChannel.open().use { probe -> probe.bind(local) } }.isFailure,
            "another socket bound the port beside the reopened one",
        )
        io.close()
    }

    /** A channel already closed cannot be reopened: it says so as a refusal, and opens nothing. */
    @Test
    fun aJdkReopenOfAClosedChannelIsRefused() {
        val io = jdkClient(server().localAddress as InetSocketAddress)
        io.channel.close()
        assertIs<Reopened.Refused>(io.reopen())
    }

    @Test
    fun aNativeReopenHoldsTheSameAddressAndPortAndTheOldDescriptorCloses() {
        val server = server()
        val io = nativeClient(server.localAddress as InetSocketAddress)
        val local = io.local()
        assertIs<Reopened.SameEndpoint>(io.reopen())
        assertEquals(local, io.local(), "the new socket holds another address")
        assertTrue(
            runCatching { DatagramChannel.open().use { probe -> probe.bind(InetSocketAddress("127.0.0.1", local.port)) } }.isFailure,
            "another socket bound the port beside the reopened one",
        )
        io.close()
    }

    @Test
    fun aJdkCloseClosesTheSecondChannelToo() {
        val io = jdkClient(server().localAddress as InetSocketAddress)
        assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
        val second = io.secondChannel
        io.close()
        assertTrue(!second.isOpen, "the second channel was closed with the io")
    }

    @Test
    fun aSecondDescriptorOpenedWhileOneIsOpenClosesTheEarlierOne() {
        val io = nativeClient(server().localAddress as InetSocketAddress)
        val earlier = assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default)).local
        val later = assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(2), SocketPin.Default)).local
        // The earlier socket's port says whether it was closed: a descriptor number can be reused by any thread in the
        // process at once, a port held by an open socket refuses another bind. The later socket may itself get the port.
        if (later.port != earlier.port) {
            DatagramChannel.open().use { probe -> probe.bind(InetSocketAddress("127.0.0.1", earlier.port)) }
        }
        io.close()
    }

    @Test
    fun aNativeCloseClosesTheSecondDescriptorToo() {
        val io = nativeClient(server().localAddress as InetSocketAddress)
        val second = assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default)).local
        io.close()
        // The port says the socket was closed with the io; its descriptor number may already be another socket's.
        DatagramChannel.open().use { probe -> probe.bind(InetSocketAddress("127.0.0.1", second.port)) }
    }

    /**
     * A lane sends datagrams tagged for the carrying socket while the loop promotes the second, round after round: none
     * of them leaves the promoted socket, whose address and connection id they do not carry.
     */
    @Test
    fun aPromotionSendsNothingTaggedForTheOldSocketOutOfTheNewOne() {
        val server = server()
        val peer = server.localAddress as InetSocketAddress
        var misrouted = 0
        repeat(ROUNDS) { round ->
            val io = nativeClient(peer)
            val opened = assertIs<Beside.Opened>(io.openBeside(LOOPBACK_ANY, SocketTicket(1), SocketPin.Default))
            val sending = AtomicBoolean(true)
            val sent = AtomicInteger(0)
            val batch = SendBatch(native(DATAGRAM), BatchLimits(1, DATAGRAM))
            val lane =
                thread {
                    while (sending.get()) {
                        batch.storage.putInt(0, round)
                        batch.commit(DATAGRAM, 0L, SendTarget.ConnectedPeer, SocketTicket.FIRST)
                        io.send(batch)
                        batch.took(batch.pending)
                        sent.incrementAndGet()
                    }
                }
            while (sent.get() < WARM_SENDS) Thread.onSpinWait()
            io.promote()
            sending.set(false)
            lane.join()
            misrouted += drain(server, round, opened.local.port)
            io.close()
        }
        assertEquals(0, misrouted, "datagrams tagged for the old socket left the promoted one")
    }

    /** Reads what [server] holds; counts this [round]'s datagrams that came from [port]. */
    private fun drain(
        server: DatagramChannel,
        round: Int,
        port: Int,
    ): Int {
        val into = ByteBuffer.allocate(DATAGRAM)
        var counted = 0
        while (true) {
            into.clear()
            val from = server.receive(into) as? InetSocketAddress ?: return counted
            if (into.position() >= 4 && into.getInt(0) == round && from.port == port) counted++
        }
    }

    private fun server(): DatagramChannel =
        DatagramChannel.open().apply {
            bind(InetSocketAddress("127.0.0.1", 0))
            configureBlocking(false)
            channels.add(this)
        }

    private fun jdkClient(peer: InetSocketAddress): NioOneByOne {
        val channel =
            DatagramChannel.open().apply {
                bind(InetSocketAddress("127.0.0.1", 0))
                connect(peer)
                configureBlocking(false)
            }
        return NioOneByOne(channel, emptyList(), emptyList())
    }

    private fun nativeClient(peer: InetSocketAddress): NativeIo {
        assumeNativeStack()
        val socket =
            assertIs<NativeOpened.Opened>(
                NativeSocket.open(
                    shim,
                    native(NativeSocket.SPEC_BYTES),
                    InetSocketAddress("127.0.0.1", 0).toPathKey(),
                    SocketPeer.Connected(peer.toPathKey()),
                    1 shl 20,
                    1 shl 20,
                    UdpBatching.Newest,
                    1,
                ),
            ).socket
        return NativeIo(shim, socket, listOf(native(NativeIo.SEND_RECORD)), native(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE))
    }

    private fun native(size: Int): NativeBytes =
        assertIs<Addressed.Native>(NativeBytes.of(BufferPool.io.allocate(size.bytes))).bytes.also { owned.add(it) }

    private companion object {
        const val DATAGRAM = 64
        const val ROUNDS = 400
        const val WARM_SENDS = 20
        val LOOPBACK_ANY = PathKey(family = 4, port = 0, hi = 0L, lo = 0x7F000001L)

        /** Any nonzero handle: desktop `qnet` refuses every one. */
        const val NETWORK_HANDLE = 0x1_0000_0064L
    }
}

private val CELLULAR =
    com.ditchoom.network.NetworkId
        .Link(com.ditchoom.network.NetworkKind.Cellular, 2L)
