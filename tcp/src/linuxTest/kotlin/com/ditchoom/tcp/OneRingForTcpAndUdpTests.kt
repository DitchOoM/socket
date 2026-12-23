@file:OptIn(ExperimentalDatagramApi::class, InternalSocketApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.uring.IoUringManager
import com.ditchoom.io.read
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * TCP and UDP in one process run on ONE io_uring ring and one poller thread. Both transports submit through
 * the engine in :io-loop; before, each module compiled its own copy of the engine, so a process that used both
 * owned two rings, two worker threads and two socket counts.
 *
 * Starts from a released ring ([IoUringManager.cleanup]); then a TCP round trip and a UDP round trip are
 * both in progress through the same sockets-open window. The ledger of the engine reads one ring created for
 * the two, one worker thread, and a socket count that holds the TCP sockets and the UDP channels together
 * (two engines would each have counted their own).
 */
class OneRingForTcpAndUdpTests {
    @Test
    fun tcpAndUdpOfOneProcessShareOneRingAndOnePoller() =
        runTestNoTimeSkipping(timeout = 60.seconds) {
            IoUringManager.cleanup()
            val socketsBefore = IoUringManager.activeSockets
            val ringsBefore = IoUringManager.ringsCreated.value
            val workersBefore = IoUringManager.pollerDispatchersCreated.value
            withServers { servers ->
                val udpServer = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
                val udpClient =
                    UdpSocket.connect(
                        Dial("127.0.0.1", udpServer.localAddress.port.number),
                        BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                    )
                val loopback = BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)
                val tcpServer = TcpListener.bind(loopback).orReturn { error("not bound: $it") }
                var client: TcpConnection? = null
                val request = BufferFactory.Default.allocate(64.bytes)
                try {
                    servers.launch {
                        tcpServer.serve {
                            val peer = this
                            try {
                                while (true) {
                                    peer
                                        .read(Deadline.Within(30.seconds)) {
                                            peer.writeFully(unguarded(), 30.seconds)
                                        }.fold({ }, { break })
                                }
                            } finally {
                                peer.close()
                            }
                        }
                    }
                    servers.launch {
                        while (true) {
                            val got = udpServer.receiveCopied() as? CopiedReceive.Received ?: break
                            udpServer.send(got.datagram.peer, got.datagram.payload)
                            got.datagram.payload.freeIfNeeded()
                        }
                    }
                    val tcpClient = TcpConnection.connect(Dial("127.0.0.1", tcpServer.port)).orReturn { error("no connection: $it") }
                    client = tcpClient
                    repeat(64) { request.writeByte(1) }
                    request.resetForRead()

                    // One round trip each, interleaved, so both transports have operations on the ring together.
                    repeat(3) {
                        request.position(0)
                        udpClient.send(request)
                        request.position(0)
                        tcpClient.writeFully(request, 10.seconds)
                        var tcpRead = 0
                        while (tcpRead < 64) {
                            tcpRead +=
                                tcpClient
                                    .read(Deadline.Within(10.seconds)) {
                                        val n = remaining
                                        skip()
                                        n
                                    }.fold({ it }, { error("tcp read: $it") })
                        }
                        (udpClient.receiveCopied() as CopiedReceive.Received).datagram.payload.freeIfNeeded()
                    }

                    assertEquals(1, IoUringManager.liveRings, "TCP and UDP of one process are on one ring")
                    assertEquals(
                        ringsBefore + 1,
                        IoUringManager.ringsCreated.value,
                        "one ring was created for the TCP and the UDP operations together",
                    )
                    assertTrue(
                        IoUringManager.pollerDispatchersCreated.value - workersBefore <= 1,
                        "at most one poller thread was started for the two transports",
                    )
                    // Two UDP channels, the TCP server, its accepted socket and the TCP client: one count, in one engine.
                    assertTrue(
                        IoUringManager.activeSockets - socketsBefore >= 5,
                        "the engine counts the UDP channels and the TCP sockets together " +
                            "(counted ${IoUringManager.activeSockets - socketsBefore})",
                    )
                } finally {
                    client?.close()
                    tcpServer.stopAccepting()
                    udpClient.close()
                    udpServer.close()
                    request.freeIfNeeded()
                }
            }
        }
}
