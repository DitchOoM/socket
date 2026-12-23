@file:OptIn(
    com.ditchoom.buffer.InternalBufferApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.sansio.InternalSansIoApi::class,
)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkMoves
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Want
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A link is written in portions of at most [Portion.MOST_BYTES], whatever is to go out, and the pump tells what each one moved. */
class PortionsTest {
    private fun counted(
        from: Int,
        size: Int,
    ): PlatformBuffer {
        val b = BufferFactory.managed().allocate(size.bytes)
        for (i in 0 until size) b.writeByte((from + i).toByte())
        b.resetForRead()
        return b
    }

    /** The sizes of the portions [segments] are cut into, every byte checked to be the next one of [counted]. */
    private fun cut(
        segments: List<ReadBuffer>,
        consumes: Boolean,
    ): List<Int> {
        val portions = Portions()
        portions.of(segments)
        val sizes = ArrayList<Int>()
        var next = 0
        while (portions.hasNext()) {
            val portion = portions.next()
            assertEquals(portion.size, portion.segments.sumOf { it.remaining() }, "the size is that of the segments")
            for (s in portion.segments) {
                for (i in s.position() until s.limit()) assertEquals((next++).toByte(), s.get(i), "byte ${next - 1}")
                if (consumes) s.position(s.limit())
            }
            sizes.add(portion.size)
        }
        return sizes
    }

    @Test
    fun aBodyInOneBufferIsCutAndKeepsItsOrder() {
        val most = Portion.MOST_BYTES
        for (consumes in listOf(true, false)) {
            assertEquals(listOf(most, most, 5), cut(listOf(counted(0, 2 * most + 5)), consumes))
            assertEquals(listOf(most), cut(listOf(counted(0, most)), consumes))
            assertEquals(emptyList(), cut(listOf(counted(0, 0)), consumes))
            assertEquals(emptyList(), cut(emptyList(), consumes))
        }
    }

    @Test
    fun smallBuffersGoTogetherAndOneThatStraddlesTheBoundGoesInTwo() {
        val most = Portion.MOST_BYTES
        val segments = listOf(counted(0, 10), counted(0, 0), counted(10, most), counted(10 + most, 7))
        assertEquals(listOf(most, 17), cut(segments, consumes = true))
        assertEquals(most, segments[2].limit(), "the buffer is whole again")
    }

    private class OneBody(
        private val body: PlatformBuffer,
    ) : MachineFactory,
        Machine {
        private var isSent = false

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = this

        override fun verdict(end: Failure): Failure = end

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want = Want.More

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (!isSent) {
                isSent = true
                assertEquals(Put.Taken, out.link(byteSegmentsOfChunk(body), Mark.None))
            }
            return Next.Idle
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    @Test
    fun everyPortionALinkTakesIsToldAsItIsTakenAndABodyLargerThanTheQueueGoes() =
        runTest {
            val size = 20 * 1024 * 1024 + 1
            val session =
                Session(
                    OneBody(
                        BufferFactory
                            .managed()
                            .allocate(size.bytes)
                            .also {
                                it.position(size)
                            }.also { it.resetForRead() },
                    ),
                    Limits.Default,
                    Reconnect.Never,
                )
            val told = ArrayList<Long>()
            session.watchMoves(
                object : LinkMoves {
                    override fun arrived() = Unit

                    override fun left(
                        written: Long,
                        taken: Long,
                    ) {
                        assertEquals(size.toLong(), written)
                        told.add(taken)
                    }
                },
            )
            val aSecondEach =
                object : ByteLink {
                    override val info: LinkInfo get() = LinkInfo.ByteStream

                    override suspend fun read(
                        into: WriteBuffer,
                        to: LinkReads,
                    ) = awaitCancellation()

                    override suspend fun write(
                        portion: Portion,
                        to: LinkWrites,
                    ) {
                        assertTrue(portion.size in 1..Portion.MOST_BYTES)
                        delay(1.seconds)
                        to.written()
                    }

                    override suspend fun finish(to: LinkWrites) = to.written()

                    override fun stop(code: EndCode) = Unit

                    override suspend fun abort(code: EndCode) = Unit

                    override suspend fun close() = Unit
                }
            val run = launch { drive(aSecondEach, session.driven, MonotonicClock, Limits.Default, 4096.bytes, BufferFactory.managed()) }
            val portions = (size + Portion.MOST_BYTES - 1) / Portion.MOST_BYTES
            delay((portions + 1).seconds)
            assertEquals(List(portions + 1) { minOf(it * Portion.MOST_BYTES.toLong(), size.toLong()) }, told)
            run.cancel()
        }
}
