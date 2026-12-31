package com.ditchoom.http.h1

import com.ditchoom.http.MessageContent
import com.ditchoom.http.Method
import com.ditchoom.http.h1.testkit.LoggedResponse
import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.h1.testkit.wire
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.testkit.EventLog
import com.ditchoom.sansio.testkit.MachineHarness
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Bytes after a switching head, in the same delivery and with nothing after them: the machine above reads them at the
 * switch, wherever the response is cut, and a machine above that waits on user code gets them again with
 * `Next.Reoffer` through the client.
 */
class ClientReofferTest {
    /** Reads bytes into [seen]; a `?` waits on user code until [decide], then answers `Next.Reoffer`. */
    private class Above : Machine {
        val seen = StringBuilder()
        private var phase = READING

        fun decide() {
            phase = DECIDED
        }

        override fun onBytes(
            input: Inlet,
            mark: Mark,
            now: Nanos,
        ): Want {
            val b = input.bytes
            while (phase != WAITING && b.hasRemaining()) {
                val c = b.readByte().toInt().toChar()
                if (c == '?') phase = WAITING else seen.append(c)
            }
            return Want.More
        }

        override fun onFlush(
            out: Outlet,
            now: Nanos,
        ): Next {
            if (phase != DECIDED) return Next.Idle
            phase = READING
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

    private val upgrade = requestHead(Method.Get, "/chat", "Host" to "h", "Connection" to "Upgrade", "Upgrade" to "websocket")
    private val head101 = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"

    /** [response] cut at [cut], nothing after it; answers the machine above and its harness. */
    private fun run(
        response: String,
        cut: Int,
    ): Pair<Above, MachineHarness> {
        val log = EventLog()
        val above = Above()
        val client = H1Client(H1Settings.Default, testMemory)
        client.upgrade(upgrade, MessageContent.None, LoggedResponse(log), above).let { check(it == Begun.Started) }
        val h = MachineHarness(LoggedClient(client, log))
        h.room(Int.MAX_VALUE)
        val bytes = wire(response)
        if (cut > 0) {
            val first = bytes.slice()
            first.setLimit(cut)
            h.feed(first)
        }
        val rest = bytes.slice()
        rest.position(cut)
        h.feed(rest)
        return above to h
    }

    @Test
    fun aFrameInTheSameDeliveryAsThe101IsReadAtTheSwitchWithNothingAfterIt() {
        val response = head101 + "frame"
        for (cut in 0 until response.length) {
            val (above, h) = run(response, cut)
            assertEquals("frame", above.seen.toString(), "split at $cut of ${response.length}")
            h.lose()
            h.assertNothingKept()
        }
    }

    @Test
    fun aMachineAboveWaitingOnUserCodeGetsItsUnreadBytesAgainThroughTheClient() {
        val response = head101 + "a?bc"
        for (cut in 0 until response.length) {
            val (above, h) = run(response, cut)
            assertEquals("a", above.seen.toString(), "split at $cut: nothing after the question before the answer")
            above.decide()
            h.flush()
            assertEquals("abc", above.seen.toString(), "split at $cut: the answer's flush re-offers what followed")
            h.lose()
            h.assertNothingKept()
        }
    }
}
