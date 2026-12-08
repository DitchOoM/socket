package com.ditchoom.socket.quic.core.edge

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [FirstFlightGate] carries the clients of several races to one server at once: a server's datagram reaches the client
 * whose connection id it names. Each step waits for the datagram before the next, so the order is forced.
 */
class FirstFlightGateTests {
    private val loopback = InetAddress.getLoopbackAddress()

    private fun socket() = DatagramSocket(InetSocketAddress(loopback, 0)).apply { soTimeout = WAIT_MS }

    private fun DatagramSocket.receiveOrNull(timeoutMs: Int = WAIT_MS): ByteArray? {
        soTimeout = timeoutMs
        val packet = DatagramPacket(ByteArray(MAX), MAX)
        return try {
            receive(packet)
            packet.data.copyOf(packet.length)
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    private fun DatagramSocket.sendTo(
        bytes: ByteArray,
        port: Int,
    ) = send(DatagramPacket(bytes, bytes.size, InetSocketAddress(loopback, port)))

    @Test
    fun aServerDatagramReachesTheClientItsIdNamesNotTheClientHeardLast() {
        socket().use { server ->
            FirstFlightGate(listOf(server.localPort)).use { gate ->
                val gatePort = gate.ports.single()
                socket().use { closing ->
                    socket().use { next ->
                        closing.sendTo(initial(scid = ID_A), gatePort)
                        val relayed = server.receiveOrNull() ?: error("the first client's Initial never reached the server")
                        next.sendTo(initial(scid = ID_B), gatePort)
                        val relayAddress = DatagramPacket(ByteArray(MAX), MAX).also { server.receive(it) }.socketAddress
                        assertContentEquals(initial(scid = ID_A), relayed)
                        // The server answers the first client after the second spoke last.
                        val toA = short(ID_A)
                        server.send(DatagramPacket(toA, toA.size, relayAddress))
                        assertContentEquals(toA, closing.receiveOrNull(), "the client the id names gets it")
                        assertEquals(null, next.receiveOrNull(SILENCE_MS), "no other client gets it")
                        val toB = handshake(dcid = ID_B)
                        server.send(DatagramPacket(toB, toB.size, relayAddress))
                        assertContentEquals(toB, next.receiveOrNull(), "a long header's destination id routes it too")
                        assertEquals(null, closing.receiveOrNull(SILENCE_MS))
                    }
                }
            }
        }
    }

    @Test
    fun aDatagramNamingNoClientIsDroppedAndOnlyAnInitialOpensTheGate() {
        socket().use { server ->
            FirstFlightGate(listOf(server.localPort)).use { gate ->
                val gatePort = gate.ports.single()
                socket().use { closing ->
                    closing.sendTo(initial(scid = ID_A), gatePort)
                    val relayAddress = DatagramPacket(ByteArray(MAX), MAX).also { server.receive(it) }.socketAddress
                    gate.arm()
                    // A client of the race before, still closing, repeats its close: it passes and opens nothing.
                    closing.sendTo(short(SERVER_ID), gatePort)
                    assertContentEquals(short(SERVER_ID), server.receiveOrNull(), "a closing client's datagram passes through")
                    assertFalse(gate.opened, "only an Initial is a candidate's first flight")
                    // A stateless reset's id is unpredictable bits: it names no client here.
                    val reset = short(ID_UNKNOWN)
                    server.send(DatagramPacket(reset, reset.size, relayAddress))
                    assertEquals(null, closing.receiveOrNull(SILENCE_MS), "a datagram naming no client is dropped")
                    socket().use { candidate ->
                        candidate.sendTo(initial(scid = ID_B), gatePort)
                        assertContentEquals(initial(scid = ID_B), server.receiveOrNull(), "the Initial is released")
                        assertTrue(gate.opened)
                    }
                }
            }
        }
    }

    private companion object {
        const val WAIT_MS = 5_000
        const val SILENCE_MS = 300
        const val MAX = 2_048
        val ID_A = ByteArray(16) { 0x0a }
        val ID_B = ByteArray(16) { 0x0b }
        val ID_UNKNOWN = ByteArray(16) { 0x5e }
        val SERVER_ID = ByteArray(16) { 0x55 }

        /** A long header of [type] from [scid] to [dcid], version 1, then a few payload bytes. */
        fun long(
            type: Int,
            dcid: ByteArray,
            scid: ByteArray,
        ): ByteArray =
            byteArrayOf((0xc0 or (type shl 4)).toByte(), 0, 0, 0, 1, dcid.size.toByte()) + dcid +
                byteArrayOf(scid.size.toByte()) + scid + ByteArray(8) { 0x11 }

        fun initial(scid: ByteArray) = long(0, SERVER_ID, scid)

        fun handshake(dcid: ByteArray) = long(2, dcid, SERVER_ID)

        fun short(dcid: ByteArray) = byteArrayOf(0x40) + dcid + ByteArray(21) { 0x22 }
    }
}
