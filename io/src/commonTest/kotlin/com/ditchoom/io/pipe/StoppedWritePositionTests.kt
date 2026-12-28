@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class, InternalIoApi::class, InternalBufferApi::class)

package com.ditchoom.io.pipe

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOf
import com.ditchoom.buffer.pool.forEachRunInPlace
import com.ditchoom.buffer.writeText
import com.ditchoom.io.ByteOut
import com.ditchoom.io.Deadline
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.ScopedSends
import com.ditchoom.io.write
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a buffer says after a write into a pipe that stopped before the connection looked at it: nothing of it went and the stream goes on, so
 * position and limit are where they were, and a caller that sends the rest sends all of it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoppedWritePositionTests {
    private class Rig(
        test: TestScope,
    ) : ByteOut {
        val pipe =
            TunnelPipe(
                BufferFactory.managed(),
                object : Clock {
                    override fun now(): Nanos = Nanos(test.currentTime * NANOS_PER_MILLI)

                    override suspend fun sleepUntil(time: Nanos) =
                        if (time.raw == Long.MAX_VALUE) awaitCancellation() else delay((time.raw - now().raw).nanoseconds)
                },
                PIECE,
            )
        override val writePolicy: Deadline get() = Deadline.UntilClosed
        override val scopedSends: ScopedSends get() = pipe.sends

        /** What the connection takes of a write, piece by piece, until it has [count] bytes. */
        suspend fun taken(count: Int): String {
            val got = StringBuilder()
            while (got.length < count) {
                val lent = pipe.takeOutbound()
                if (lent == TunnelPipe.NONE) {
                    delay(1.milliseconds)
                    continue
                }
                val piece = byteSegmentsOf(lent)
                piece.forEachRunInPlace { run -> for (at in run.position() until run.limit()) got.append(run[at].toInt().toChar()) }
                piece.close()
            }
            return got.toString()
        }
    }

    private fun lent(): PlatformBuffer =
        BufferFactory.managed().allocate(TEXT.length.bytes).also {
            it.writeText(TEXT)
            it.resetForRead()
        }

    @Test
    fun aWriteWhoseBoundPassedBeforeAnyByteWentIsWhereItWas() =
        runTest {
            val rig = Rig(this)
            val bytes = lent()
            val why = rig.write(bytes, Deadline.Within(1.seconds)).fold({ error("it went") }, { it })
            assertIs<DeadlinePassed>(why)
            assertEquals(0 to TEXT.length, bytes.position() to bytes.limit())
            goesOn(rig, bytes)
        }

    @Test
    fun aWriteCancelledBeforeAnyByteWentIsWhereItWas() =
        runTest {
            for (policy in listOf(Deadline.UntilClosed, Deadline.Within(1.seconds))) {
                val rig = Rig(this)
                val bytes = lent()
                launch(start = CoroutineStart.UNDISPATCHED) { rig.write(bytes, policy).fold({ }, { }) }.cancelAndJoin()
                assertEquals(0 to TEXT.length, bytes.position() to bytes.limit(), "$policy")
                goesOn(rig, bytes)
            }
        }

    /** The connection holds the first piece when the write is cancelled: the position is behind it, and the limit is the caller's again. */
    @Test
    fun aWriteCancelledPartWayIsBehindWhatTheConnectionTook() =
        runTest {
            for (policy in listOf(Deadline.UntilClosed, Deadline.Within(1.seconds))) {
                val rig = Rig(this)
                val bytes = lent()
                val writing = launch(start = CoroutineStart.UNDISPATCHED) { rig.write(bytes, policy).fold({ }, { }) }
                val held = byteSegmentsOf(rig.pipe.takeOutbound())
                // The reset that follows makes a connection let go of what it holds.
                rig.pipe.endWith(LettingGo { held.close() })
                writing.cancelAndJoin()
                assertEquals(PIECE to TEXT.length, bytes.position() to bytes.limit(), "$policy")
                assertFalse(rig.pipe.isLentOut(), "$policy: nothing is lent once the write is over")
            }
        }

    /** The connection looked at it and had no room, as when the peer gives no window: nothing of it went. */
    @Test
    fun aWriteWhoseBoundPassedWithNoRoomForItIsWhereItWas() =
        runTest {
            val rig = Rig(this)
            val bytes = lent()
            val writing = async(start = CoroutineStart.UNDISPATCHED) { rig.write(bytes, Deadline.Within(1.seconds)) }
            repeat(2) { rig.pipe.noRoom(rig.pipe.takeOutbound()) }
            assertIs<DeadlinePassed>(writing.await().fold({ error("it went") }, { it }))
            assertEquals(0 to TEXT.length, bytes.position() to bytes.limit())
            assertEquals(TunnelPipe.NONE, rig.pipe.takeOutbound(), "the writer has it back")
            goesOn(rig, bytes)
        }

    /** The bound passes while the connection has the piece in hand: the stream is reset, and what it then has no room for is let go of. */
    @Test
    fun aPieceGivenBackAfterItsWriterGaveUpIsLetGoOf() =
        runTest {
            val rig = Rig(this)
            val bytes = lent()
            val writing = async(start = CoroutineStart.UNDISPATCHED) { rig.write(bytes, Deadline.Within(1.seconds)) }
            val inHand = rig.pipe.takeOutbound()
            rig.pipe.endWith(
                LettingGo {
                    rig.pipe.endWrites(End.WeReset(EndCode.None))
                    rig.pipe.noRoom(inHand)
                },
            )
            assertIs<DeadlinePassed>(writing.await().fold({ error("it went") }, { it }))
            assertEquals(1_000, currentTime, "the write waits for no more than the piece")
            assertFalse(rig.pipe.isLentOut())
            assertIs<End.WeReset>(rig.write(bytes).fold({ error("it went") }, { it }))
        }

    private class LettingGo(
        private val go: () -> Unit,
    ) : StreamEnder {
        override fun closed() = Unit

        override fun aborted() = go()
    }

    /** The stream takes the rest of [bytes], which is all of it. */
    private suspend fun TestScope.goesOn(
        rig: Rig,
        bytes: PlatformBuffer,
    ) {
        assertFalse(rig.pipe.isLentOut(), "nothing is lent once the write is over")
        val again = async(start = CoroutineStart.UNDISPATCHED) { rig.write(bytes) }
        assertEquals(TEXT, rig.taken(TEXT.length))
        assertEquals(Outcome.Ok, again.await())
    }

    private companion object {
        const val PIECE = 4
        const val TEXT = "0123456789"
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
