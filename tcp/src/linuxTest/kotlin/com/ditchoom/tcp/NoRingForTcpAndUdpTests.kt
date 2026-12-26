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
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.Tls
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * TCP, TCP with TLS and UDP open no io_uring: a process that a container or a sysctl refuses one runs all three. A dial, a listener, an
 * accepted connection, a bound and a connected datagram socket each move bytes, and the engine's ledger reads no ring made.
 */
class NoRingForTcpAndUdpTests {
    @Test
    fun tcpAndUdpMakeNoRing() = nothingMakesARing(PlatformTcpListener.allocate(), TcpConfig.Default, Tls.None::class)

    @Test
    fun tlsAndUdpMakeNoRing() =
        nothingMakesARing(
            PlatformTcpListener.allocate(TcpConfig.server(TransportConfig.Default.leaked(), testServerTls())),
            TcpConfig.client(TransportConfig.Default.leaked(), tls = TlsConfig.Insecure),
            Tls.Negotiated::class,
        )

    private fun nothingMakesARing(
        tcpServer: PlatformTcpListener,
        dialling: TcpConfig,
        carried: KClass<out Tls>,
    ) = runTestNoTimeSkipping(timeout = 60.seconds) {
        IoUringManager.cleanup()
        val ringsBefore = IoUringManager.ringsCreated.value
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val udpServer = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
        val udpClient =
            UdpSocket.connect(
                Dial("127.0.0.1", udpServer.localAddress.port.number),
                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
            )
        val connections = tcpServer.bindLoopback()
        var client: TcpConnection? = null
        val request = BufferFactory.Default.allocate(64.bytes)
        try {
            serverScope.launch {
                connections.collect { peer ->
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
            serverScope.launch {
                while (true) {
                    val got = udpServer.receiveCopied() as? CopiedReceive.Received ?: break
                    udpServer.send(got.datagram.peer, got.datagram.payload)
                    got.datagram.payload.freeIfNeeded()
                }
            }
            val tcpClient =
                TcpConnection
                    .connect(
                        Dial("127.0.0.1", tcpServer.port()),
                        dialling,
                    ).orReturn { error("no connection: $it") }
            assertTrue(carried.isInstance(tcpClient.tls), "the connection carries ${tcpClient.tls}")
            client = tcpClient
            repeat(64) { request.writeByte(1) }
            request.resetForRead()

            // One round trip each, interleaved, so both transports wait at once.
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

            assertEquals(0, IoUringManager.liveRings)
            assertEquals(ringsBefore, IoUringManager.ringsCreated.value)
        } finally {
            client?.close()
            tcpServer.close()
            udpClient.close()
            udpServer.close()
            serverScope.cancel()
            request.freeIfNeeded()
        }
    }
}
