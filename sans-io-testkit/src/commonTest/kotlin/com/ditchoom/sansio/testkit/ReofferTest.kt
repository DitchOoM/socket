package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A machine waiting on user code with bytes it left unread (a request pipelined behind a pending Upgrade, the first
 * WebSocket frame in the same delivery as a 101) reads them once the wait ends, with no new byte arriving.
 */
class ReofferTest {
    @Test
    fun bytesLeftUnreadDuringAUserWaitAreReadOnceItEndsWithNoNewByte() {
        val m = Gate()
        val h = MachineHarness(m)
        h.room(Int.MAX_VALUE)
        h.feed("?ab")
        assertEquals("", m.seen.toString(), "nothing after the question is read while the answer is pending")
        m.decide()
        h.flush()
        assertEquals("ab", m.seen.toString(), "the decision's flush offers the bytes left unread again")
        h.feed("c")
        assertEquals("abc", m.seen.toString())
    }

    @Test
    fun thePeersFinishDuringAUserWaitFollowsTheBytesBeforeIt() {
        val m = Gate()
        val h = MachineHarness(m)
        h.room(Int.MAX_VALUE)
        h.feed("?ab".toReadBuffer(), Mark.Finished)
        m.decide()
        h.flush()
        assertEquals("ab|Finished|", m.seen.toString())
        assertEquals(true, h.isEnded, "the peer finished and so did we")
    }

    @Test
    fun aWaitThatEndsWithNothingUnreadReadsTheNextBytesAsUsual() {
        val m = Gate()
        val h = MachineHarness(m)
        h.room(Int.MAX_VALUE)
        h.feed("?")
        m.decide()
        h.flush()
        h.feed("xy")
        assertEquals("xy", m.seen.toString())
    }
}

/**
 * Reads bytes into [seen]. A `?` asks user code a question: nothing after it is read until [decide] (an operation's
 * `run`, on the lane), and since user code ends the wait it answers `Want.More`, never `Want.Hold`.
 */
internal class Gate : Machine {
    val seen = StringBuilder()
    private var phase = READING
    private var peerDone = 0

    /** User code answered. On the lane; [onFlush] runs next. */
    fun decide() {
        phase = DECIDED
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        if (mark == Mark.Finished) peerDone = 1
        val b = input.bytes
        while (phase != WAITING && b.hasRemaining()) {
            val c = b.readByte().toInt().toChar()
            if (c == '?') phase = WAITING else seen.append(c)
        }
        if (phase != WAITING && peerDone == 1) {
            seen.append("|Finished|")
            peerDone = 2
        }
        return Want.More
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (peerDone == 2) {
            out.cut(Mark.Finished)
            peerDone = 3
        }
        if (phase != DECIDED) return Next.Idle
        phase = READING
        // The wait ended with bytes left unread: offer them again now rather than with the next ones.
        return Next.Reoffer
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit

    private companion object {
        const val READING = 0
        const val WAITING = 1
        const val DECIDED = 2
    }
}
