@file:OptIn(InternalBufferApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.http.client.whole.CompressedAnswerSuite
import com.ditchoom.io.Deadline
import com.ditchoom.io.read
import com.ditchoom.io.readEach
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.testkit.VirtualClock
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A server that sends valid packed bytes that say nothing, faster than they are read: the next piece is there before the last is done, so a
 * read never has to wait for one.
 */
class PackedNothingTest {
    private class Server(
        /** A piece like all the others. */
        private val piece: ByteArray = NOTHING,
        private val head: ByteArray = CompressedAnswerSuite.GZIP_HEAD,
        private val onPiece: (VirtualClock) -> Unit = {},
    ) {
        private val clock = VirtualClock()
        val content = LentContent(BufferFactory.managed(), clock)

        /** How many pieces were read. The server stops at [ENOUGH], for a reader that never would. */
        var pieces = 0
            private set
        private var isOver = false

        fun begins() {
            content.begins(Packing.Gzip)
            send(head)
        }

        fun ends() {
            isOver = true
            content.leave()
        }

        private fun send(bytes: ByteArray): Unit =
            content.deliver(
                foreignByteSegments(listOf(BufferFactory.managed().wrap(bytes))) {
                    pieces++
                    onPiece(clock)
                    if (isOver) return@foreignByteSegments
                    if (pieces < ENOUGH) send(piece) else content.ended(End.PeerFinished)
                },
            )
    }

    private fun cancels(
        piece: ByteArray,
        head: ByteArray = CompressedAnswerSuite.GZIP_HEAD,
        read: suspend (LentContent) -> Unit,
    ): TestResult =
        runTest {
            val server = Server(piece, head)
            server.begins()
            val reader = async { read(server.content) }
            var turn = 0
            launch {
                turn = server.pieces
                reader.cancel()
            }
            reader.join()
            server.ends()
            assertTrue(reader.isCancelled, "it read on, for ${server.pieces} pieces")
            assertTrue(turn <= SOON, "nobody else had a turn before piece $turn")
            assertTrue(server.pieces <= turn + SOON, "it read on, from piece $turn to ${server.pieces}")
        }

    @Test
    fun aReadOfPackedNothingCanBeCancelled() = cancels(NOTHING) { content -> content.read { skip() }.let { } }

    /**
     * A bomb is packed bytes that become a great deal: each piece is a whole gzip member of 1 MiB of zeros, a kilobyte on the wire. The packed
     * bytes it takes are paid for by what came out, so only the bytes OUT can count towards the turn: after 4 MiB of output others have one.
     */
    @Test
    fun aReadOfABombCanBeCancelled() = cancels(BOMB, BOMB) { content -> content.read(atLeast = 1 shl 30) { skip() }.let { } }

    @Test
    fun aReadOfABombByEveryChunkCanBeCancelled() = cancels(BOMB, BOMB) { content -> content.readEach { skip() }.let { } }

    @Test
    fun theDeadlineOfAReadHoldsWhileABombArrives() =
        runTest {
            val server = Server(BOMB, BOMB, onPiece = { it.advance(1.seconds.inWholeNanoseconds) })
            server.begins()
            val read = server.content.read(Deadline.Within(5.seconds), atLeast = 1 shl 30) { skip() }
            val pieces = server.pieces
            server.ends()
            assertIs<DeadlinePassed>(read.fold({ "bytes" }, { it }))
            assertTrue(pieces <= 2 * BOMBS_SOON, "$pieces pieces")
        }

    /** One byte in every 10,000 pays for no more than itself: a read that wants many of them still gives others a turn. */
    @Test
    fun aReadThatIsFedByTheByteCanBeCancelled() =
        cancels(byteArrayOf(0, 1, 0, -2, -1, 'x'.code.toByte()) + NOTHING) { content -> content.read(atLeast = ENOUGH) { skip() }.let { } }

    @Test
    fun theDeadlineOfAReadHoldsWhilePackedNothingArrives() =
        runTest {
            val server = Server(onPiece = { it.advance(1.seconds.inWholeNanoseconds) })
            server.begins()
            val read = server.content.read(Deadline.Within(5.seconds)) { skip() }
            val pieces = server.pieces
            server.ends()
            assertIs<DeadlinePassed>(read.fold({ "bytes" }, { it }))
            // The time of a read runs from its first wait, which is at the first turn; the deadline is looked at in the second.
            assertTrue(pieces <= 2 * SOON, "$pieces pieces")
        }

    @Test
    fun packedNothingWithoutEndIsNoContent() =
        runTest {
            val server = Server()
            server.begins()
            val end = server.content.readEach { skip() }
            val pieces = server.pieces
            server.ends()
            assertEquals(Limit.HeldBytes, assertIs<End.Overrun>(end).which)
            assertTrue(pieces in 100..110, "$pieces pieces of 10,000 bytes")
        }

    private companion object {
        val NOTHING = CompressedAnswerSuite.nothing(10_000)

        /** 1 MiB of zeros. */
        val BOMB = CompressedAnswerSuite.zeros(1 shl 20)

        /** 4 MiB of output in pieces of 1 MiB, with the one before it and the one that is being read. */
        const val BOMBS_SOON = 6

        /** 100 MB. */
        const val ENOUGH = 10_000

        /** 64 KiB of packed nothing in pieces, and the first, which is the gzip head. */
        const val SOON = 9
    }
}
