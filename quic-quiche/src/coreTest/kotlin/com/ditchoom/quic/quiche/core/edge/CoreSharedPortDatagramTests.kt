@file:OptIn(ExperimentalDatagramApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.ConnectedDatagramChannel
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.demultiplex
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** RFC 9221 datagrams on a lent channel: a client on a demultiplexed port echoes them byte-exact with a core server. */
class CoreSharedPortDatagramTests {
    @Test
    fun datagramsEchoOverALentChannel() =
        recordedBlocking {
            val on = coreTestOptions.copy(datagrams = DatagramSupport.Enabled(), sessionStore = QuicSessionStore.NotKept)
            withCoreServer(options = on, onConnection = { echoAll(it.datagramChannel()) }) { server ->
                val shared =
                    UdpSocket
                        .bind(
                            BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                            bufferFactory = leakedMemory(),
                        ).demultiplex(this)
                try {
                    val client =
                        coreConnect(
                            host = LOOPBACK,
                            port = server.port,
                            identity = Host("localhost"),
                            options = on,
                            factory = leakedMemory(),
                            api = platformQuicheApi(),
                            deadline = ConnectDeadline.after(WAIT),
                            readPolicy = Deadline.Within(WAIT),
                            writePolicy = Deadline.Within(WAIT),
                            flight = TEST_FLIGHT,
                            ride = ClientRide.Lent(lentChannelOf(shared.quic)),
                        )
                    val channel = client.connection.datagramChannel()
                    for (n in 0 until ECHOES) {
                        val sent = ByteArray(1 + n * 37 % 1_000) { (it + n).toByte() }
                        channel.send(
                            BufferFactory.Default.allocate(sent.size.bytes).apply {
                                writeBytes(sent)
                                resetForRead()
                            },
                        )
                        val got =
                            when (val result = withTimeout(WAIT) { channel.receiveCopied() }) {
                                is CopiedReceive.Received -> result.datagram.payload
                                is CopiedReceive.Closed -> fail("echo $n ended: ${result.reason}")
                            }
                        assertContentEquals(sent, got.readByteArray(got.remaining()), "echo $n")
                        got.freeIfNeeded()
                    }
                    client.connection.close(QuicError.NoError)
                } finally {
                    shared.close()
                }
            }
        }

    private suspend fun echoAll(channel: ConnectedDatagramChannel) {
        while (true) {
            when (val result = channel.receiveCopied()) {
                is CopiedReceive.Received -> {
                    channel.send(result.datagram.payload)
                    result.datagram.payload.freeIfNeeded()
                }
                is CopiedReceive.Closed -> return
            }
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val ECHOES = 50
        val WAIT = 5.seconds
    }
}
