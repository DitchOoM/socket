package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import kotlin.test.Test
import kotlin.test.assertEquals

/** A replay recording numbers each credit of a connection once; a connection with many streams pays the same for each. */
@OptIn(RecordsRealBytes::class, InternalBufferApi::class)
class ReplayCreditTests {
    private val clock =
        object : Clock {
            override fun now(): Nanos = Nanos(1)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    /** A machine that keeps one slice under a fresh [Credit] for every offer, as a protocol does for each of its streams. */
    private class OneCreditPerOffer : Machine {
        val credits = ArrayList<Credit>()

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val credit = Credit()
            credits += credit
            input.keep(WORD, credit).close()
            return Want.atLeast(1.bytes)
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) = Unit
    }

    /** An inlet over a buffer of [WORD] bytes that keeps what it is asked to keep as a segment of nothing. */
    private class WordInlet : Inlet {
        override val bytes: PlatformBuffer =
            BufferFactory
                .managed()
                .allocate(WORD.bytes)
                .also {
                    it.writeInt(0x4b4b4b4b)
                }.also { it.resetForRead() }

        override fun keep(length: Int): ByteSegments = throw UnsupportedOperationException()

        override fun keep(
            length: Int,
            credit: Credit,
        ): ByteSegments {
            bytes.position(bytes.position() + length)
            return com.ditchoom.buffer.pool
                .byteSegmentsOf(0L)
        }
    }

    private fun lane(recorder: Recorder<out Replayable>): KeepingLink =
        KeepingLink(Replaying.of(recorder, clock, BufferFactory.managed()) as Replaying.On, Where.Session("session#1"), LinkNumber(1))

    @Test
    fun manyStreamsAreNumberedInOrder_eachOnceNoMatterHowManyCame() {
        val recorder = Recorder(64.MiB, WhenFull.Stop)
        val lane = lane(recorder)
        val machine = OneCreditPerOffer()
        repeat(STREAMS) { lane.bytes(machine, WordInlet(), Mark.None, Nanos(it.toLong())) }
        // each credit is told the same release twice more; its number is the one it got when it was first kept
        for (credit in machine.credits) {
            credit.released(WORD.bytes, LaneWake { })
            // The lane takes it back: that is when the machine learns it, and what the recording says.
            assertEquals(WORD.bytes, credit.take())
        }
        val numbers = machine.credits.indices.map { lane.numbered(machine.credits[it]) }
        assertEquals((0 until STREAMS).toList(), numbers, "a credit asked again keeps its number")
        val released =
            recorder
                .recording()
                .of(Replay)
                .map { it.fact }
                .filterIsInstance<Released>()
        assertEquals((0 until STREAMS).toList(), released.map { it.credit })
    }

    private companion object {
        const val STREAMS = 20_000
        const val WORD = 4
    }
}
