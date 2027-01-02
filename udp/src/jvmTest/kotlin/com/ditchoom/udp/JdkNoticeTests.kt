@file:OptIn(
    InternalIoApi::class,
    InternalDatagramLoopApi::class,
    InternalSocketApi::class,
    ExperimentalDatagramApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal.LinkRefusal.Broken
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal
import com.ditchoom.io.datagram.DatagramRefusal.PeerRefusal.Unreachable
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReadPause
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketOption
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * As [QnetNoticeTests] for a JDK channel, whose errors are exception types and the C library's words: a read's come out of `receive`
 * (`Net.c`'s types), a connected send's out of `write` (a bare [IOException] with the words alone).
 */
class JdkNoticeTests {
    /** One thing the system says: its [words], the exception a read gives them in, and what it is about; null is the socket itself, unless it is [readOn]. */
    private class Row(
        val words: String,
        val onARead: PeerRefusal?,
        val onASend: PeerRefusal? = onARead,
        val read: () -> IOException = { SocketException(words) },
        val send: () -> IOException = { IOException(words) },
        /** On a send of a link of any peer, where every answer is one datagram's; null is the link's end. */
        val toAnyPeer: PeerRefusal? = onASend,
        /** A read that failed for no reason that has a name: the socket is read again later. */
        val readOn: Boolean = onARead != null,
    )

    private val table =
        listOf(
            Row(
                "ECONNREFUSED has a type and no words",
                Unreachable.Port,
                read = { PortUnreachableException() },
                send = { PortUnreachableException() },
            ),
            Row("Message too long", PeerRefusal.TooLarge.LimitUnknown),
            Row("Protocol not available", Unreachable.Protocol),
            Row("Protocol error", Unreachable.HeaderRefused, read = { ProtocolException("Protocol error") }),
            Row("Network is unreachable", Unreachable.Network),
            Row("Network is down", Unreachable.Network),
            Row("No route to host", Unreachable.Host, read = { NoRouteToHostException("No route to host") }),
            Row("Host is down", Unreachable.Host),
            Row("Machine is not on the network", Unreachable.Host),
            Row("Permission denied", PeerRefusal.NotPermitted),
            Row("Network dropped connection on reset", Unreachable.Network),
            // On a send: a filter's word on one datagram, and a local address that is gone (Linux, then Darwin).
            Row("Operation not permitted", onARead = null, onASend = PeerRefusal.NotPermitted, readOn = true),
            Row(
                "Invalid argument",
                onARead = null,
                onASend = Unreachable.Interface,
                toAnyPeer = PeerRefusal.SendFailed(Broken.Invalid),
                readOn = true,
            ),
            Row("A word no table has", onARead = null, onASend = PeerRefusal.SendFailed(Broken.Unnamed), readOn = true),
            Row("Can't assign requested address", Unreachable.Interface),
            Row("Software caused connection abort", null),
            Row("Bad file descriptor", null),
            // The system took the socket back (iOS to a suspended app: Darwin's words, then Linux's): no later read undoes it.
            Row("Socket is not connected", null),
            Row("Transport endpoint is not connected", null),
            Row("Cannot send after transport endpoint shutdown", null),
            Row("Broken pipe", null),
        )

    @Test
    fun aLinksReadIsToldOfThePathAndEndsOnlyWithTheSocket() {
        for (row in table) {
            val channel = Scripted()
            val link = linkOver(channel)
            channel.nextRead = row.read
            link.turn()
            assertEquals(listOfNotNull(row.onARead), link.refused, "${row.words} on a read")
            assertEquals(row.readOn, link.carried, "${row.words} on a read: ${link.lost}")
            if (link.carried) {
                channel.waiting = 3
                link.turn(at = ReadPause.SHORTEST)
                assertEquals(listOf(3), link.heard, "${row.words}: the datagram after it")
            }
            link.close()
        }
    }

    @Test
    fun aLinksSendIsToldOfThePathAndEndsOnlyWithTheSocket() {
        for (row in table) {
            val channel = Scripted()
            val link = linkOver(channel)
            channel.nextSend = row.send
            link.send()
            assertEquals(listOfNotNull(row.onASend), link.refused, "${row.words} on a send")
            assertEquals(row.onASend != null, link.carried, "${row.words} on a send: ${link.lost}")
            if (link.carried) {
                link.send()
                assertEquals(1, channel.written, "${row.words}: the datagram after it")
            }
            link.close()
        }
    }

    /** The target is the datagram's there: what the system holds against it is told by its own name, and never as an unreachable host that it did not name. */
    @Test
    fun aSendToOneOfManyPeersIsToldByItsNameAndEndsTheLinkOnlyWithTheSocket() {
        for (row in table) {
            val channel = Scripted(Peers.Many)
            val link = LinkUnderHost(JdkDatagramEngine(linkTestFactory).adopt(channel), to = PEER.toPeerKey())
            channel.nextSend = row.send
            link.send()
            assertEquals(listOfNotNull(row.toAnyPeer), link.refused, "${row.words} on a send of any peer")
            assertEquals(row.toAnyPeer != null, link.carried, "${row.words} on a send of any peer: ${link.lost}")
            if (link.carried) {
                link.send()
                assertEquals(1, channel.written, "${row.words}: the datagram after it")
            }
            link.close()
        }
    }

    private enum class Peers { One, Many }

    @Test
    fun aChannelsReceiveGoesOnAfterWordOfThePath() {
        for (row in table) {
            val stub = Scripted()
            val channel =
                OnePeerNioDatagramChannel(stub, SocketAddress(IpAddress("127.0.0.1"), Port(PEER.port)), LocalAddress.Unknown)
            stub.nextRead = row.read
            stub.waiting = 3
            // A send after the word and before the next datagram: the read that brings the datagram has not been made yet.
            val between = mutableListOf<DatagramSend>()
            stub.beforeTheDatagram = { repeat(2) { between += channel.send(oneByte()) } }
            runBlocking {
                if (!row.readOn) {
                    assertFailsWith<IOException>(row.words) { channel.receiveCopied() }
                } else {
                    val got = assertIs<CopiedReceive.Received>(channel.receiveCopied(), row.words)
                    assertEquals(3, got.datagram.payload.remaining())
                    // What the read swallowed is told once, by the next send, where it says that the peer cannot be reached.
                    val gone = row.onARead is Unreachable
                    assertEquals(
                        listOf(if (gone) DatagramSend.Dropped.Unreachable else DatagramSend.Sent, DatagramSend.Sent),
                        between,
                        row.words,
                    )
                    stub.beforeTheDatagram = {}
                    // A datagram that came after the word takes it back: the peer is there.
                    stub.nextRead = row.read
                    stub.waiting = 3
                    assertIs<CopiedReceive.Received>(channel.receiveCopied(), row.words)
                    assertSame(DatagramSend.Sent, channel.send(oneByte()), row.words)
                }
            }
            channel.close()
        }
    }

    @Test
    fun aChannelsSendDropsADatagramForWordOfThePathAndThrowsNothing() {
        for (row in table.filter { it.onARead is Unreachable && it.onASend != Unreachable.Interface }) {
            val stub = Scripted()
            val channel =
                OnePeerNioDatagramChannel(stub, SocketAddress(IpAddress("127.0.0.1"), Port(PEER.port)), LocalAddress.Unknown)
            stub.nextSend = row.send
            assertSame(DatagramSend.Dropped.Unreachable, channel.send(oneByte()), row.words)
            assertSame(DatagramSend.Sent, channel.send(oneByte()), row.words)
            channel.close()
        }
    }

    private fun oneByte() =
        BufferFactory.Default.allocate(1.bytes).also {
            it.writeByte(1)
            it.resetForRead()
        }

    private fun linkOver(channel: Scripted) = LinkUnderHost(JdkDatagramEngine(linkTestFactory).adopt(channel))

    /** A connected channel whose next read and next send throw what a test sets, and whose one waiting datagram has [waiting] bytes. */
    private class Scripted(
        private val peers: Peers = Peers.One,
    ) : StubDatagramChannel() {
        var nextRead: (() -> IOException)? = null
        var nextSend: (() -> IOException)? = null
        var waiting = 0
        var beforeTheDatagram: () -> Unit = {}
        var written = 0

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> getOption(name: SocketOption<T>): T = 65_536 as T

        override fun isConnected() = peers == Peers.One

        override fun getRemoteAddress() = if (peers == Peers.One) PEER else null

        override fun send(
            src: ByteBuffer,
            target: java.net.SocketAddress,
        ): Int = write(src)

        override fun receive(dst: ByteBuffer): java.net.SocketAddress? {
            nextRead?.let {
                nextRead = null
                throw it()
            }
            if (waiting == 0) return null
            beforeTheDatagram()
            repeat(waiting) { dst.put(1) }
            waiting = 0
            return PEER
        }

        override fun write(src: ByteBuffer): Int {
            nextSend?.let {
                nextSend = null
                throw it()
            }
            written++
            val length = src.remaining()
            src.position(src.limit())
            return length
        }

        override fun implCloseSelectableChannel() = Unit
    }

    private companion object {
        val PEER = InetSocketAddress("127.0.0.1", 9)
    }
}
