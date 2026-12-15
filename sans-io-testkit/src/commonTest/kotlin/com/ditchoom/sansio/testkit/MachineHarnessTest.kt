@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio.testkit

import kotlin.test.assertTrue
import com.ditchoom.buffer.pool.SegmentsGone
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readString
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeString
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Probe
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals

/** The harness as a host: probes reach a `Probe`, linked bodies are taken whole or not at all, marks arrive at their bytes. */
class MachineHarnessTest {
    /** Sends "PING\n" when probed, links "BODY" after it, records the marks it is offered. */
    private class Pinger :
        Machine,
        Probe {
        var owed = 0
        var bodyOwed = 0
        val seen = StringBuilder()
        val puts = StringBuilder()

        override fun probe(now: Nanos) {
            owed++
        }

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            seen
                .append(b.readString(b.remaining()))
                .append('<')
                .append(mark)
                .append('>')
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            while (true) {
                if (bodyOwed == 0) {
                    val room = out.buffer()
                    if (owed == 0 || room.remaining() < 5) return Next.Idle
                    room.writeString("PING\n")
                    owed--
                    bodyOwed = 1
                }
                val put = out.link(byteSegmentsOfChunk("BODY".toReadBuffer()), Mark.EndOfMessage)
                puts.append(put)
                if (put == Put.Full) return Next.Idle
                bodyOwed = 0
            }
        }

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {}
    }

    @Test
    fun aProbeIsSentAndALinkedBodyIsTakenWholeOrNotAtAll() {
        val m = Pinger()
        val h = MachineHarness(m)
        h.room(7)
        h.probe()
        assertEquals("PING\n", h.written())
        assertEquals("Put.Full", m.puts.toString())
        h.room(64)
        assertEquals("BODY", h.written())
        assertEquals("Put.FullPut.Taken", m.puts.toString())
    }

    @Test
    fun aMarkIsOfferedAtTheEndOfItsBytesAndOnlyOnce() {
        val m = Pinger()
        val h = MachineHarness(m)
        h.feed("ab".toReadBuffer(), Mark.EndOfMessage)
        h.feed("cd".toReadBuffer(), Mark.None)
        h.finish()
        assertEquals("ab<Mark.EndOfMessage>cd<Mark.None><Mark.Finished>", m.seen.toString())
    }

    /** Keeps each message's bytes, closes them twice, then touches them once more. */
    private class Keeper : Machine {
        var afterClose: Throwable? = null

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val kept = input.keep(input.bytes.remaining())
            kept.close()
            kept.close()
            afterClose = runCatching { kept.size }.exceptionOrNull()
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next = Next.Idle

        override fun onEnd(
            end: Failure,
            now: Nanos,
        ) {}
    }

    @Test
    fun keptBytesClosedTwiceAreReleasedOnceAndAUseAfterCloseThrows() {
        val m = Keeper()
        val h = MachineHarness(m)
        h.feed("kept".toReadBuffer(), Mark.EndOfMessage)
        assertTrue(m.afterClose is SegmentsGone, "a use after close throws SegmentsGone, not ${m.afterClose}")
        h.assertNothingKept()
    }
}
