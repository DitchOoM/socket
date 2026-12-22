package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.outcome.Failure
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals

/** A recording's lane lets go of a credit the machine has let go of: a connection that made a million streams holds none of them. */
@OptIn(RecordsRealBytes::class, InternalBufferApi::class)
class ReplayCreditReleaseTest {
    private val clock =
        object : Clock {
            override fun now(): Nanos = Nanos(1)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private val seen = ArrayList<WeakReference<Credit>>()

    /** Keeps a slice under a fresh credit for every offer and forgets the credit at once, as a finished stream does. */
    private inner class ForgetsEachCredit : Machine {
        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val credit = Credit()
            seen += WeakReference(credit)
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

    @Test
    fun aCreditTheMachineLetGoOfIsCollectedWhileTheLaneLives() {
        val recorder = Recorder(64.MiB, WhenFull.Stop)
        val lane =
            KeepingLink(Replaying.of(recorder, clock, BufferFactory.managed()) as Replaying.On, Where.Session("session#1"), LinkNumber(1))
        val machine = ForgetsEachCredit()
        repeat(STREAMS) { lane.bytes(machine, WordInlet(), Mark.None, Nanos(it.toLong())) }
        repeat(5) {
            System.gc()
            Thread.sleep(0)
        }
        val alive = seen.count { it.get() != null }
        assertEquals(0, alive, "the lane holds $alive of $STREAMS credits its machine let go of")
        assertEquals(STREAMS, recorder.recording().of(Replay).count { it.fact is Arrived })
    }

    private companion object {
        const val STREAMS = 20_000
        const val WORD = 4
    }
}
