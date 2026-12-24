package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.writeFully
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicUnreadAtClose
import com.ditchoom.quic.quiche.ScopedReadResult
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core connection's `unreadAtClose` tracks the connection: open while it is,
 * and settled once it ends, so `runUntilEnded` cancels a block on a connection the peer closed promptly instead of
 * waiting out its linger.
 */
class CoreUnreadAtCloseTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aPeerCloseEndsTheBlockWellUnderTheLinger() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { connection -> connection.close(QuicError.NoError) }) { server ->
                val client = connectCore(realClock, server.port, loops = loops)
                val connection = client.connection
                // The close may land before the connect returns: then the connection is handed over ended, all read.
                val unread = connection.unreadAtClose.value
                assertTrue(
                    unread is QuicUnreadAtClose.ConnectionOpen || connection.end() is EdgeEnd.Ended,
                    "nothing is unread at a close that has not happened: $unread",
                )
                // The linger is far past the hang guard: a block that ended only when it ran out would trip the guard.
                val closed =
                    assertFailsWith<QuicCloseException> {
                        withTimeout(
                            HANG_GUARD,
                        ) { connection.runUntilEnded(LINGER) { awaitCancellation() } }
                    }
                assertIs<QuicConnectionEnd.ByASide>(
                    closed.end,
                ).also { assertTrue(it !is QuicConnectionEnd.ByASide.ByLocal, "the peer closed: $it") }
                assertEquals<QuicUnreadAtClose>(QuicUnreadAtClose.AllRead, connection.unreadAtClose.value)
            }
        }

    @Test
    fun aReplyInTheFlightOfThePeersCloseIsReadAndTheBlockStillEndsPromptly() =
        recordedBlocking {
            withCoreServer(realClock, onConnection = { connection ->
                val stream = connection.openStream()
                stream.writeFully(
                    BufferFactory
                        .deterministic()
                        .allocate(1.bytes)
                        .apply { writeByte(REPLY) }
                        .also { it.resetForRead() },
                    10.seconds,
                )
                connection.close(QuicError.NoError)
            }) { server ->
                val client = connectCore(realClock, server.port, loops = loops, options = acceptingClientOptions)
                val connection = client.connection
                var replied = -1
                assertFailsWith<QuicCloseException> {
                    withTimeout(HANG_GUARD) {
                        connection.runUntilEnded(LINGER) {
                            val stream = acceptStream()
                            stream.read(10.seconds) { replied = it.readByte().toInt() }.also { assertIs<ScopedReadResult.Data<*>>(it) }
                            awaitCancellation()
                        }
                    }
                }
                assertEquals(REPLY.toInt(), replied, "the reply sent with the close was read")
                assertEquals<QuicUnreadAtClose>(QuicUnreadAtClose.AllRead, connection.unreadAtClose.value)
            }
        }

    private companion object {
        val LINGER = 1.hours
        val HANG_GUARD = 30.seconds
        const val REPLY: Byte = 7
    }
}
