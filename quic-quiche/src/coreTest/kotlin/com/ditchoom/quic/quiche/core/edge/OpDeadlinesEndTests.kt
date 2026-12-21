package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Clocks
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.trace.TraceCapture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A connection's deadline slots are lent and taken back inside only. The end of a connection also answers operations on
 * the thread that submitted them, at the same time as inside answers the rest (the alpha09 dry run's leaked
 * ArrayIndexOutOfBounds in `OpDeadlines.disarm`), so an end must never put a slot back on the shelf of spares.
 */
class OpDeadlinesEndTests {
    @Test
    fun aReadAnsweredAsGoneOnACallerLeavesTheShelfOfSparesAlone() =
        withFailureRig(listOf(SendRule.ByLoop)) { rig ->
            val connection = rig.connection
            val stream = connection.openStream()
            val own =
                EdgeState(
                    BufferFactory.deterministic().allocate(ALPN_BYTES.bytes),
                    TraceCapture.Off,
                    TicketHome.NotKept,
                    ChainHome.NotKept,
                    watch = EdgeWatch(Clocks.System.marks),
                )
            try {
                val op =
                    ReadOp(stream.streamId, connection.deadlines, rig.conn, own, StreamReads(), Reuse.Once)
                        .arm(10.minutes, BufferPool.io)
                // The work queued behind the read runs after it parked: the read holds a slot, and the shelf holds one other.
                rig.conn.submit(op)
                val shelved = ShelveOne(connection.deadlines)
                rig.conn.submit(shelved)
                val onTheShelf = withTimeout(10.seconds) { shelved.slot.await() }

                // The thread that is not inside answers the read as the connection's end does.
                op.gone(ConnEnd.Released)

                val lent = LendOne(connection.deadlines)
                rig.conn.submit(lent)
                assertSame(onTheShelf, withTimeout(10.seconds) { lent.slot.await() }, "the slot the end abandoned was lent again")
                runCatching { op.answer() }
            } finally {
                own.reads.close()
            }
        }

    /** Inside: lends a slot and gives it back at once, so the shelf holds it, and says which. */
    private class ShelveOne(
        private val deadlines: OpDeadlines,
    ) : ConnWork() {
        val slot = CompletableDeferred<Lease>()

        override fun run(inside: Inside) {
            val lease = deadlines.arm(Bounded.NoOperation, 10.minutes, inside)
            deadlines.disarm(lease)
            slot.complete(lease)
        }

        override fun gone(end: ConnEnd) {
            slot.completeExceptionally(IllegalStateException("the connection ended"))
        }
    }

    /** Inside: lends the slot the shelf offers next and gives it back, saying which. */
    private class LendOne(
        private val deadlines: OpDeadlines,
    ) : ConnWork() {
        val slot = CompletableDeferred<Lease>()

        override fun run(inside: Inside) {
            val lease = deadlines.arm(Bounded.NoOperation, 10.minutes, inside)
            deadlines.disarm(lease)
            slot.complete(lease)
        }

        override fun gone(end: ConnEnd) {
            slot.completeExceptionally(IllegalStateException("the connection ended"))
        }
    }

    private companion object {
        const val ALPN_BYTES = 32
    }
}
