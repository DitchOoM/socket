@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.foreignByteSegments
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** A write of several buffers to a sink that takes one at a time has one bound: each buffer has what the ones before it left. */
class OneBoundPerCallTests {
    private class HandClock : Clock {
        var at = 0L

        override fun now(): Nanos = Nanos(at)

        override suspend fun sleepUntil(deadline: Nanos) = error("nothing here waits")
    }

    private class Sink(
        private val each: Duration,
    ) {
        val clock = HandClock()
        val bounds = ArrayList<Duration>()
        var cuts = 0

        val out =
            object : ByteOut {
                override val writePolicy: Deadline = Deadline.UntilClosed
                override val scopedSends: ScopedSends =
                    ScopedSends({ BufferFactory.managed() }, clock, { cuts++ }) { bytes, bound ->
                        bounds += bound
                        clock.at += each.inWholeNanoseconds
                        bytes.position(bytes.limit())
                        Outcome.Ok
                    }
            }
    }

    private fun three() =
        foreignByteSegments(
            List<ReadBuffer>(3) {
                BufferFactory.managed().allocate(1.bytes).also {
                    it.writeByte(1)
                    it.resetForRead()
                }
            },
        ) { }

    @Test
    fun everyBufferHasWhatIsLeft() =
        runTest {
            val sink = Sink(each = 40.milliseconds)
            assertEquals(Unit, sink.out.write(three(), Deadline.Within(100.milliseconds)).fold({ it }, { it }))
            assertEquals(listOf(100.milliseconds, 60.milliseconds, 20.milliseconds), sink.bounds)
            assertEquals(0, sink.cuts)
        }

    @Test
    fun aBoundThatPassedBetweenTwoBuffersEndsTheCall() =
        runTest {
            val sink = Sink(each = 60.milliseconds)
            val why = sink.out.write(three(), Deadline.Within(100.milliseconds)).fold({ error("written") }, { it })
            assertEquals(2L, assertIs<DeadlinePassed>(assertIs<Failure>(why)).bytesTaken, "two of the three went")
            assertEquals(listOf(100.milliseconds, 40.milliseconds), sink.bounds)
            assertEquals(1, sink.cuts, "a part is out: the direction is cut")
        }
}
