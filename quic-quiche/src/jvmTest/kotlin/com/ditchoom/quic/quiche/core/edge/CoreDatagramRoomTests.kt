@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.PathDelayRelay
import com.ditchoom.quic.quiche.QuicDatagramTooLarge
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import kotlinx.coroutines.delay
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.ToConvert)

/**
 * The datagram room a client reads the moment its connection is established is the room quiche sends with. With path
 * MTU discovery, quiche sizes the packets it sends during the handshake to the current MTU and those after it to its
 * probe size, and the datagram room follows. A server flight that arrives one datagram per turn has the client answer
 * between them, so the turn that completes the handshake starts with the handshake's size; the relay spaces datagrams
 * [SPACING] apart for that, and its [ONE_WAY] delay keeps the client's next turn behind the caller's first read.
 */
class CoreDatagramRoomTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)
    private val on = coreTestOptions.withDatagrams(DatagramSupport.Enabled())

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun theRoomReadWhenEstablishedIsTheRoomQuicheSendsWith() =
        recordedBlocking {
            withCoreServer(
                realClock,
                options = on.forServer(),
                tls = coreTlsConfig(TestCertificate.Rsa2048),
                onConnection = { delay(HOLD) },
            ) { server ->
                PathDelayRelay(InetSocketAddress("127.0.0.1", server.port), ONE_WAY, SPACING).use { relay ->
                    val client = connectCore(realClock, relay.port, loops = loops, options = on)
                    try {
                        val channel = client.connection.datagramChannel()
                        val max = channel.maxPayload.toIntOrThrow()
                        val tooBig = BufferPool.io.allocate((max + 1).bytes)
                        repeat(max + 1) { tooBig.writeByte(0) }
                        tooBig.resetForRead()
                        val refusal =
                            try {
                                assertFailsWith<QuicDatagramTooLarge>("$max bytes were said to fit") { channel.sendRaising(tooBig) }
                            } finally {
                                tooBig.freeIfNeeded()
                            }
                        assertEquals(max, refusal.maxBytes, "the refusal names the room the caller read")
                    } finally {
                        client.connection.close(QuicError.NoError)
                    }
                }
            }
        }

    private companion object {
        val ONE_WAY = 100.milliseconds
        val SPACING = 30.milliseconds
        val HOLD = 10.seconds
    }
}
