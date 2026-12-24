package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

private val realClock = RealClock(RealTime.LoopbackSocket)

/** The run-to-completion client against the run-to-completion server over a real loopback socket, on every platform. */
class CoreEchoTests {
    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    /** A clock nothing moves, shared by every connect of a test: their deadlines never pass by how long the machine takes to set up sockets. */
    private val still = HandClock().clocks()

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aKibAndAMibEchoByteExact() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                try {
                    for (size in listOf(1_024, 1 shl 20)) {
                        val payload = Random(size).nextBytes(size)
                        assertContentEquals(payload, echoOver(client.connection.openStream(), payload), "echo of $size bytes")
                    }
                } finally {
                    client.connection.close(QuicError.NoError)
                }
                assertEquals(1L, server.counts.accepted)
            }
        }

    @Test
    fun aThousandStreamsPerRequestEachEchoTheirOwnBytes() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                try {
                    repeat(1_000) { n ->
                        val payload = Random(n).nextBytes(1 + n % 700)
                        val stream = client.connection.openStream()
                        assertContentEquals(payload, echoOver(stream, payload), "request $n")
                        stream.close()
                    }
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    @Test
    fun sixtyFourConcurrentConnectionsEchoOnOneServerLoop() =
        recordedBlocking {
            withCoreEchoServer(
                realClock,
                ServerConfig(admission = AdmissionBounds(perPass = 256, inProgress = 2_048), clocks = realClock.clocks),
            ) { server ->
                val echoed =
                    (0 until CONNECTIONS)
                        .map { n ->
                            async(Dispatchers.IO + CoroutineName("connection-$n")) {
                                val client = connectCore(realClock, server.port, loops = loops, clocks = still)
                                try {
                                    val payload = Random(n).nextBytes(1_024)
                                    payload to echoOver(client.connection.openStream(), payload)
                                } finally {
                                    client.connection.close(QuicError.NoError)
                                }
                            }
                        }.awaitAll()
                echoed.forEachIndexed { n, (sent, back) -> assertContentEquals(sent, back, "connection $n") }
                assertEquals(CONNECTIONS.toLong(), server.counts.accepted)
            }
        }

    private companion object {
        const val CONNECTIONS = 64
    }
}
