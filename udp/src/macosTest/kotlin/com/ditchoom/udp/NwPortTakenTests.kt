@file:OptIn(ExperimentalForeignApi::class, ExperimentalDatagramApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.nw.nw_udp_create
import com.ditchoom.udp.nw.nw_udp_send
import com.ditchoom.udp.nw.nw_udp_start
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSData
import platform.posix.EADDRINUSE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The port of a connection that is replaced is held on another address of the host by the time the replacement asks for it, as when the system
 * gave it to another process in between. Network.framework takes that port again even for a connection that asks for none, and leaves it waiting
 * for as long as the port is held.
 */
class NwPortTakenTests {
    @Test
    fun aReplacementWhosePortIsTakenCarriesFromAnother() =
        runBlocking {
            withTimeout(BOUND) {
                val peer = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral, IpFamily.V6))
                val states = Channel<Int>(Channel.UNLIMITED)
                val heard = Channel<Int>(Channel.UNLIMITED)
                val completed = Channel<Unit>(Channel.UNLIMITED)

                fun NwUdpConnection.sendOne() =
                    byteArrayOf(1).usePinned { nw_udp_send(this.connection, it.addressOf(0), 1) { _, _ -> completed.trySend(Unit) } }
                val sink =
                    object : NwReceiveSink {
                        override fun datagram(content: NSData) {
                            heard.trySend(content.length.toInt())
                        }

                        override fun ended(
                            domain: Int,
                            code: Int,
                        ) {
                            heard.close()
                        }
                    }
                val first =
                    nw_udp_create(
                        "::1",
                        peer.localAddress.port.number
                            .toString(),
                    )
                val connection =
                    NwUdpConnection(
                        NwUdpWire.Connection(first),
                        { code, _, errorCode, _, _ -> states.trySend(if (errorCode == EADDRINUSE) LEFT_WAITING else code) },
                    ) {}
                try {
                    nw_udp_start(first)
                    states.awaitReady()
                    connection.sendOne()
                    val asked = peer.nextDatagram().peer
                    val other = holdOnAnotherAddress(asked.port)
                    try {
                        connection.receive(sink)
                        peer.answer(asked, datagramWith())
                        assertEquals(0, heard.receive())
                        // Given while the port is asked for: it is lost or not, and its place among the sends in flight is free again.
                        connection.sendOne()
                        states.awaitReady()
                        repeat(2) { completed.receive() }
                        connection.sendOne()
                        val from = peer.nextDatagram().peer
                        assertNotEquals(asked.port, from.port)
                        connection.receive(sink)
                        peer.answer(from, datagramWith(7, 8))
                        assertEquals(2, heard.receive())
                    } finally {
                        other.close()
                    }
                } finally {
                    connection.cancel()
                    peer.close()
                }
            }
        }

    /** Darwin's loopback has `fe80::1` beside `::1`, and gives one port on both of them to two sockets. */
    private suspend fun holdOnAnotherAddress(port: Port) = UdpSocket.bind(BindTo.at(IpAddress("fe80::1%lo0"), LocalPort.At(port)))

    private suspend fun Channel<Int>.awaitReady() {
        do {
            val state = receive()
            assertNotEquals(LEFT_WAITING, state, "the connection waits for its port, and nobody has it try again")
        } while (state != READY)
    }

    private companion object {
        /** `nw_connection_state_ready`. */
        const val READY = 3
        const val LEFT_WAITING = -1
        val BOUND = 10.seconds
    }
}
