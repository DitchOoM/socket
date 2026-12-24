package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.writeBytes
import com.ditchoom.io.Clocks
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicFullHandshakeReason
import com.ditchoom.quic.QuicResumptionOutcome
import com.ditchoom.quic.quiche.OwnedHalfCloseable
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.edge.EdgeEnd
import com.ditchoom.quic.quiche.core.edge.ReceivedBytes
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.edge.writeFullyFreeing
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.quic.session.QuicSessionMemory
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.quic.session.QuicSessionTicketState
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core client against a core server over a real socket, on every platform: a 1 MiB stream written as fast as flow
 * control allows and finished, the same bytes echoed back to the end, and the connection closed by the client and seen
 * closed by it; a stream opened after the close fails instead of waiting.
 */
class CoreClientServerTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aCoreClientEchoesOneMebibyteThroughACoreServerAndClosesItsConnection() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val payload = Random(7).nextBytes(PAYLOAD)
                val stream = client.connection.openStream()
                val received = ReceivedBytes(PAYLOAD)
                coroutineScope {
                    val reader =
                        async { while (stream.read(10.seconds) { received.add(it) } is ScopedReadResult.Data<*>) Unit }
                    stream.writeFullyFreeing(
                        BufferPool.io.allocate(PAYLOAD.bytes).apply {
                            writeBytes(payload)
                            resetForRead()
                        },
                        10.seconds,
                    )
                    (stream as OwnedHalfCloseable).finishWriting()
                    reader.await()
                }
                assertContentEquals(payload, received.toByteArray(), "the echo, read to the server's finish")
                client.connection.close(QuicError.NoError)
                assertIs<ConnEnd.ByLocal>((client.connection.end() as EdgeEnd.Ended).end, "the connection ended by our close")
                assertFailsWith<QuicCloseException> { withTimeout(5.seconds) { client.connection.openStream() } }
            }
        }

    @Test
    fun aSecondConnectToTheSameServerResumesWithNoTicketFromTheCaller() =
        recordedBlocking {
            withCoreEchoServer(realClock) { server ->
                val options = coreTestOptions.withSessionStore(QuicSessionStore.InMemory(QuicSessionMemory(Clocks.System)))
                val first = connectCore(realClock, server.port, loops = loops, options = options)
                assertEquals(QuicResumptionOutcome.FullHandshake(QuicFullHandshakeReason.NoTicketOffered), first.connection.resumption)
                withTimeout(10.seconds) { first.connection.sessionTicket.first { it is QuicSessionTicketState.Issued } }
                first.connection.close(QuicError.NoError)
                val second = connectCore(realClock, server.port, loops = loops, options = options)
                assertIs<QuicResumptionOutcome.Resumed>(second.connection.resumption, "the reconnect resumed the first session")
                second.connection.close(QuicError.NoError)
            }
        }

    private companion object {
        const val PAYLOAD = 1 shl 20
    }
}
